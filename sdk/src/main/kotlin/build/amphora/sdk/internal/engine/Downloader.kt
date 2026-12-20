package build.amphora.sdk.internal.engine

import build.amphora.core.ByteFetcher
import build.amphora.core.CancelToken
import build.amphora.core.FetchRequest
import build.amphora.core.FileDownloadSpec
import build.amphora.core.TransferException
import build.amphora.core.TransferLimits
import build.amphora.core.TransferObserver
import build.amphora.core.TransferProgress
import build.amphora.core.TransferSource
import build.amphora.core.TransferStreamSink
import build.amphora.core.downloadFile
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/** The server answered, but not with the file. Not retried. */
internal class HttpStatusException(val status: Int) : IOException("HTTP $status")

/**
 * Shared OkHttp 5 client and cooperative cancel watcher used by both Stage T
 * [OkHttpByteFetcher] and Stage P/E1 [build.amphora.sdk.internal.plugin.OkHttpPluginHttpClient].
 *
 * Redirects and connection-failure retries are explicitly disabled at the OkHttp
 * layer so `amphora-core` and our manual redirect validator retain deterministic
 * control over domain allowlists, secret header stripping, and retry/failover budgets.
 */
internal object AmphoraOkHttp {
    const val DEFAULT_CONNECT_TIMEOUT_MS = 20_000
    const val DEFAULT_READ_TIMEOUT_MS = 30_000
    const val CANCEL_POLL_MS = 50L

    val sharedClient: OkHttpClient =
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(24, 5, TimeUnit.MINUTES))
            .dispatcher(
                okhttp3.Dispatcher().apply {
                    maxRequests = 64
                    maxRequestsPerHost = 24
                },
            )
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(DEFAULT_CONNECT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(DEFAULT_READ_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            .writeTimeout(DEFAULT_READ_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            .build()

    val cancelWatcher: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "amphora-http-cancel").apply { isDaemon = true }
        }
}

/**
 * Thin Android host byte-fetcher adapter over `amphora-core` Stage T (`downloadFile`).
 *
 * All HTTP 206 `Content-Range` validation, written-byte ceilings, retry/backoff,
 * source failover, and resumable `.part` file accounting live in `amphora-core`;
 * this class only executes individual OkHttp requests and bridges coroutine
 * cancellation to both `CancelToken` and active calls.
 */
internal class Downloader(
    private val userAgent: String,
    private val io: CoroutineContext,
    private val attempts: Int = 5,
    private val baseBackoffMs: Long = 500L,
) {
    /**
     * Downloads [url] to [dest] (which must not be read until this returns),
     * reporting cumulative bytes. Returns when [dest] has exactly [size] bytes.
     */
    suspend fun download(url: String, dest: File, size: Long, onProgress: (done: Long) -> Unit) {
        require(size >= 0L) { "expected non-negative size, got $size" }
        currentCoroutineContext().ensureActive()
        if (size == 0L) {
            withContext(io) {
                dest.parentFile?.mkdirs()
                dest.writeBytes(ByteArray(0))
            }
            onProgress(0L)
            return
        }

        val cancelToken = CancelToken()
        val fetcher = OkHttpByteFetcher(userAgent)
        val observer =
            object : TransferObserver {
                override fun onProgress(progress: TransferProgress) {
                    onProgress(progress.bytesDone.toLong())
                }

                override fun onSourceAuthExpired(sourceId: String): TransferSource? = null
            }
        val spec =
            FileDownloadSpec(
                sources =
                listOf(
                    TransferSource(
                        id = "primary",
                        baseUrl = "",
                        urlQuery = "",
                        headers = emptyList(),
                        weight = 1u,
                    ),
                ),
                urlPath = url,
                partPath = dest.path,
                expectedSize = size.toULong(),
                maxDownloadBytes = size.toULong(),
                limits =
                TransferLimits(
                    maxConcurrency = 1u,
                    maxAttempts = attempts.coerceAtLeast(1).toUInt(),
                    baseBackoffMs = baseBackoffMs.coerceAtLeast(0L).toULong(),
                    maxBackoffMs = 8_000uL,
                    maxBytesPerSec = 0uL,
                    minFreeBytes = 0uL,
                    availableBytes = null,
                ),
            )

        try {
            withContext(io) {
                CoreRuntimeBridge.withImmediateCancelHook(
                    onCancel = {
                        cancelToken.cancel()
                        fetcher.cancelAll()
                    },
                ) {
                    downloadFile(spec = spec, fetcher = fetcher, observer = observer, cancel = cancelToken)
                }
            }
        } catch (e: TransferException.Cancelled) {
            throw CancellationException("download cancelled", e)
        } catch (e: TransferException.HttpStatus) {
            throw HttpStatusException(e.status.toInt())
        } catch (e: TransferException.SizeOverflow) {
            throw IOException("server sent more than ${e.expected} bytes (${e.actual})", e)
        } catch (e: TransferException) {
            throw IOException(e.message ?: e.javaClass.simpleName, e)
        }
    }
}

/**
 * OkHttp 5 implementation of `amphora-core`'s [ByteFetcher] with HTTP/2 pooling,
 * strict redirect domain validation, `Retry-After` forwarding, and 256 KiB JNA
 * write coalescing (Stage E1 T-2) so fragmented TCP/TLS reads do not cross JNA
 * 128+ times per 1 MiB chunk.
 */
internal class OkHttpByteFetcher(
    private val userAgent: String,
    connectTimeoutMs: Int = AmphoraOkHttp.DEFAULT_CONNECT_TIMEOUT_MS,
    readTimeoutMs: Int = AmphoraOkHttp.DEFAULT_READ_TIMEOUT_MS,
    baseClient: OkHttpClient = AmphoraOkHttp.sharedClient,
) : ByteFetcher {
    private val client: OkHttpClient =
        if (connectTimeoutMs == AmphoraOkHttp.DEFAULT_CONNECT_TIMEOUT_MS &&
            readTimeoutMs == AmphoraOkHttp.DEFAULT_READ_TIMEOUT_MS
        ) {
            baseClient
        } else {
            baseClient.newBuilder()
                .connectTimeout(connectTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
                .readTimeout(readTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
                .build()
        }

    private val activeCalls = ConcurrentHashMap.newKeySet<Call>()

    /** Number of `TransferStreamSink.write` JNA crossings performed by this fetcher. */
    internal val jnaWriteCount = AtomicLong(0L)

    fun cancelAll() {
        for (call in activeCalls) {
            runCatching { call.cancel() }
        }
    }

    override fun fetch(request: FetchRequest, sink: TransferStreamSink, cancel: CancelToken) {
        if (cancel.isCancelled()) throw TransferException.Cancelled()
        if (request.url.contains('\\')) {
            throw TransferException.InvalidSpec("Disallowed transfer URL: ${request.url}")
        }
        var currentUrl =
            request.url.toHttpUrlOrNull()
                ?: throw TransferException.InvalidSpec("Invalid URL: ${request.url}")
        validateTransferUrl(
            rawUrl = request.url,
            url = currentUrl,
            previousScheme = null,
            allowedDomains = request.allowedDomains,
            allowLoopbackTest = request.allowLoopbackTest,
        )
        var headers = request.headers
        var redirects = 0

        while (true) {
            if (cancel.isCancelled()) throw TransferException.Cancelled()
            val reqBuilder =
                Request.Builder()
                    .url(currentUrl)
                    .get()
                    .header("User-Agent", userAgent)
            for (header in headers) {
                val lower = header.name.lowercase(Locale.US)
                if (lower in FORBIDDEN_TRANSFER_HEADERS) continue
                reqBuilder.header(header.name, header.value)
            }
            reqBuilder.header("Accept-Encoding", "identity")
            request.range?.let { range ->
                val end = range.endInclusive?.toString().orEmpty()
                reqBuilder.header("Range", "bytes=${range.start}-$end")
            }

            val call = client.newCall(reqBuilder.build())
            activeCalls.add(call)
            val cancelWatch =
                AmphoraOkHttp.cancelWatcher.scheduleWithFixedDelay(
                    {
                        if (cancel.isCancelled()) {
                            runCatching { call.cancel() }
                        }
                    },
                    AmphoraOkHttp.CANCEL_POLL_MS,
                    AmphoraOkHttp.CANCEL_POLL_MS,
                    TimeUnit.MILLISECONDS,
                )
            var redirected = false
            try {
                if (cancel.isCancelled()) throw TransferException.Cancelled()
                call.execute().use { response ->
                    val status = response.code
                    if (status in REDIRECT_STATUSES) {
                        val location = response.header("Location")?.trim()
                        if (!location.isNullOrEmpty()) {
                            if (redirects >= MAX_REDIRECTS) {
                                throw TransferException.Io("Too many redirects (>$MAX_REDIRECTS)")
                            }
                            if (location.contains('\\')) {
                                throw TransferException.InvalidSpec("Disallowed redirect Location: $location")
                            }
                            val nextUrl =
                                currentUrl.resolve(location)
                                    ?: throw TransferException.InvalidSpec("Invalid redirect Location: $location")
                            validateTransferUrl(
                                rawUrl = location,
                                url = nextUrl,
                                previousScheme = currentUrl.scheme,
                                allowedDomains = request.allowedDomains,
                                allowLoopbackTest = request.allowLoopbackTest,
                            )
                            if (!sameAuthority(currentUrl, nextUrl)) {
                                headers = headers.filterNot { isSensitiveHeader(it.name) }
                            }
                            currentUrl = nextUrl
                            redirects += 1
                            redirected = true
                        }
                    }

                    if (!redirected) {
                        val contentLength =
                            response.body.contentLength().takeIf { it >= 0L }?.toULong()
                                ?: response.header("Content-Length")?.trim()?.toULongOrNull()
                        val contentRange = response.header("Content-Range")
                        val retryAfterSecs = response.header("Retry-After")?.trim()?.toUIntOrNull()
                        sink.onResponse(status.toUShort(), contentLength, contentRange, retryAfterSecs)

                        // Coalesce fragmented socket/TLS reads into 256 KiB buffers before crossing JNA (T-2).
                        // Flush buffered prefix bytes if the server truncates mid-buffer so Range resume keeps progress.
                        val buffer = ByteArray(COALESCE_BUFFER_BYTES)
                        var filled = 0
                        try {
                            response.body.byteStream().use { input ->
                                while (true) {
                                    if (cancel.isCancelled()) throw TransferException.Cancelled()
                                    val n = input.read(buffer, filled, buffer.size - filled)
                                    if (n < 0) break
                                    if (n > 0) {
                                        filled += n
                                        if (filled == buffer.size) {
                                            jnaWriteCount.incrementAndGet()
                                            sink.write(buffer.copyOf())
                                            filled = 0
                                        }
                                    }
                                }
                            }
                            if (filled > 0) {
                                if (cancel.isCancelled()) throw TransferException.Cancelled()
                                jnaWriteCount.incrementAndGet()
                                sink.write(buffer.copyOf(filled))
                                filled = 0
                            }
                        } catch (ioe: IOException) {
                            if (filled > 0 && !cancel.isCancelled() && !call.isCanceled()) {
                                jnaWriteCount.incrementAndGet()
                                sink.write(buffer.copyOf(filled))
                            }
                            throw ioe
                        }
                        return
                    }
                }
            } catch (e: TransferException) {
                throw e
            } catch (e: IOException) {
                if (cancel.isCancelled()) throw TransferException.Cancelled()
                throw TransferException.Io(e.message ?: e.javaClass.simpleName)
            } catch (e: RuntimeException) {
                if (cancel.isCancelled()) throw TransferException.Cancelled()
                throw TransferException.Io(e.message ?: e.javaClass.simpleName)
            } finally {
                cancelWatch.cancel(false)
                activeCalls.remove(call)
            }
        }
    }

    internal companion object {
        const val COALESCE_BUFFER_BYTES = 256 * 1024
        const val MAX_REDIRECTS = 5
        val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)
        private val FORBIDDEN_TRANSFER_HEADERS =
            setOf(
                "host",
                "connection",
                "keep-alive",
                "transfer-encoding",
                "te",
                "trailer",
                "upgrade",
                "content-length",
                "proxy-authorization",
                "proxy-connection",
                "proxy-authenticate",
                "accept-encoding",
                "range",
            )

        fun validateTransferUrl(
            rawUrl: String,
            url: HttpUrl,
            previousScheme: String?,
            allowedDomains: List<String>?,
            allowLoopbackTest: Boolean,
        ) {
            val scheme = url.scheme.lowercase(Locale.US)
            val host = url.host.lowercase(Locale.US)
            if (rawUrl.contains('\\') ||
                url.toString().contains('\\') ||
                url.username.isNotEmpty() ||
                url.password.isNotEmpty() ||
                host.isEmpty() ||
                host.endsWith(".")
            ) {
                throw TransferException.InvalidSpec("Disallowed transfer URL: $url")
            }
            if (previousScheme.equals("https", ignoreCase = true) && scheme != "https") {
                throw TransferException.InvalidSpec("Blocked HTTPS downgrade redirect to $url")
            }
            val isLoopback = host == "127.0.0.1" || host == "localhost" || host == "[::1]" || host == "::1"
            val allowed =
                if (allowedDomains != null) {
                    when (scheme) {
                        "https" ->
                            (allowLoopbackTest && isLoopback) ||
                                allowedDomains.any { domainMatchesPattern(host, it) }
                        "http" -> allowLoopbackTest && isLoopback
                        else -> false
                    }
                } else {
                    when (scheme) {
                        "https" -> true
                        "http" -> isLoopback
                        else -> false
                    }
                }
            if (!allowed) {
                val msg =
                    if (allowedDomains != null) {
                        "Blocked transfer URL outside allowed domains: $url"
                    } else {
                        "Transfer URL must use HTTPS or loopback HTTP: $url"
                    }
                throw TransferException.InvalidSpec(msg)
            }
        }

        fun domainMatchesPattern(host: String, pattern: String): Boolean {
            val h = host.lowercase(Locale.US)
            val p = pattern.lowercase(Locale.US)
            return if (p.startsWith("*.")) {
                val suffix = p.substring(2)
                h.length > suffix.length + 1 && h.endsWith(".$suffix")
            } else {
                h == p
            }
        }

        fun sameAuthority(a: HttpUrl, b: HttpUrl): Boolean = a.scheme.equals(b.scheme, ignoreCase = true) &&
            a.host.equals(b.host, ignoreCase = true) &&
            a.port == b.port

        fun isSensitiveHeader(name: String): Boolean = name.equals("Authorization", ignoreCase = true) ||
            name.equals("Proxy-Authorization", ignoreCase = true) ||
            name.equals("Cookie", ignoreCase = true)
    }
}
