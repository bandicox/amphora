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
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** The server answered, but not with the file. Not retried. */
internal class HttpStatusException(val status: Int) : IOException("HTTP $status")

/**
 * Thin Android host byte-fetcher adapter over `amphora-core` Stage T (`downloadFile`).
 *
 * All HTTP 206 `Content-Range` validation, written-byte ceilings, retry/backoff,
 * source failover, and resumable `.part` file accounting live in `amphora-core`;
 * this class only executes individual `HttpURLConnection` requests and bridges
 * coroutine cancellation to both `CancelToken` and the active socket.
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
        val fetcher = HttpUrlConnectionByteFetcher(userAgent)
        val observer =
            object : TransferObserver {
                override fun onProgress(progress: TransferProgress) {
                    onProgress(progress.bytesDone.toLong())
                }

                override fun onSourceAuthExpired(sourceId: String): TransferSource? = null
            }
        val spec =
            FileDownloadSpec(
                sources = listOf(TransferSource(id = "primary", baseUrl = "", headers = emptyList(), weight = 1u)),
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
 * Pure Android `HttpURLConnection` implementation of `amphora-core`'s [ByteFetcher].
 * Performs zero protocol validation, retry, or file I/O: every status, header,
 * and byte buffer is handed straight to `TransferStreamSink`.
 */
internal class HttpUrlConnectionByteFetcher(
    private val userAgent: String,
    private val connectTimeoutMs: Int = 20_000,
    private val readTimeoutMs: Int = 30_000,
) : ByteFetcher {
    private val activeConns = ConcurrentHashMap.newKeySet<HttpURLConnection>()

    fun cancelAll() {
        for (conn in activeConns) {
            runCatching { conn.disconnect() }
        }
    }

    override fun fetch(request: FetchRequest, sink: TransferStreamSink, cancel: CancelToken) {
        if (cancel.isCancelled()) throw TransferException.Cancelled()
        var currentUrl =
            try {
                URL(request.url)
            } catch (e: Exception) {
                throw TransferException.InvalidSpec("Invalid URL: ${request.url}")
            }
        validateTransferUrl(
            url = currentUrl,
            previousScheme = null,
            allowedDomains = request.allowedDomains,
            allowLoopbackTest = request.allowLoopbackTest,
        )
        var headers = request.headers
        var redirects = 0

        while (true) {
            if (cancel.isCancelled()) throw TransferException.Cancelled()
            val conn =
                try {
                    currentUrl.openConnection() as HttpURLConnection
                } catch (e: Exception) {
                    if (cancel.isCancelled()) throw TransferException.Cancelled()
                    throw TransferException.Io(e.message ?: e.javaClass.simpleName)
                }
            activeConns.add(conn)
            var redirected = false
            try {
                if (cancel.isCancelled()) throw TransferException.Cancelled()
                conn.requestMethod = "GET"
                conn.connectTimeout = connectTimeoutMs
                conn.readTimeout = readTimeoutMs
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("User-Agent", userAgent)
                conn.setRequestProperty("Accept-Encoding", "identity")
                for (header in headers) {
                    conn.setRequestProperty(header.name, header.value)
                }
                request.range?.let { range ->
                    val end = range.endInclusive?.toString().orEmpty()
                    conn.setRequestProperty("Range", "bytes=${range.start}-$end")
                }

                if (cancel.isCancelled()) throw TransferException.Cancelled()
                val status = conn.responseCode
                if (status in REDIRECT_STATUSES) {
                    val location = conn.getHeaderField("Location")?.trim()
                    if (!location.isNullOrEmpty()) {
                        if (redirects >= MAX_REDIRECTS) {
                            throw TransferException.Io("Too many redirects (>$MAX_REDIRECTS)")
                        }
                        val nextUrl =
                            try {
                                URL(currentUrl, location)
                            } catch (e: Exception) {
                                throw TransferException.InvalidSpec("Invalid redirect Location: $location")
                            }
                        validateTransferUrl(
                            url = nextUrl,
                            previousScheme = currentUrl.protocol,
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
                    val contentLength = conn.contentLengthLong.takeIf { it >= 0L }?.toULong()
                    val contentRange = conn.getHeaderField("Content-Range")
                    sink.onResponse(status.toUShort(), contentLength, contentRange)

                    conn.inputStream.use { input ->
                        val buffer = ByteArray(256 * 1024)
                        while (true) {
                            if (cancel.isCancelled()) throw TransferException.Cancelled()
                            val n = input.read(buffer)
                            if (n < 0) break
                            if (n > 0) {
                                val slice = if (n == buffer.size) buffer.copyOf() else buffer.copyOf(n)
                                sink.write(slice)
                            }
                        }
                    }
                    return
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
                activeConns.remove(conn)
                runCatching { conn.disconnect() }
            }
        }
    }

    private companion object {
        const val MAX_REDIRECTS = 5
        val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)

        fun validateTransferUrl(
            url: URL,
            previousScheme: String?,
            allowedDomains: List<String>?,
            allowLoopbackTest: Boolean,
        ) {
            val raw = url.toString()
            val scheme = url.protocol.lowercase(Locale.US)
            val host = url.host.lowercase(Locale.US)
            if (raw.contains('\\') || !url.userInfo.isNullOrEmpty() || host.isEmpty() || host.endsWith(".")) {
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

        fun sameAuthority(a: URL, b: URL): Boolean = a.protocol.equals(b.protocol, ignoreCase = true) &&
            a.host.equals(b.host, ignoreCase = true) &&
            effectivePort(a) == effectivePort(b)

        fun effectivePort(url: URL): Int = if (url.port >= 0) {
            url.port
        } else if (url.protocol.equals("https", ignoreCase = true)) {
            443
        } else {
            80
        }

        fun isSensitiveHeader(name: String): Boolean = name.equals("Authorization", ignoreCase = true) ||
            name.equals("Proxy-Authorization", ignoreCase = true) ||
            name.equals("Cookie", ignoreCase = true)
    }
}
