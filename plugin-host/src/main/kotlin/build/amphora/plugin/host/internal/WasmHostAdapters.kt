package build.amphora.plugin.host.internal

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import build.amphora.core.ByteFetcher
import build.amphora.core.CancelToken
import build.amphora.core.FetchRequest
import build.amphora.core.PluginHttpClient
import build.amphora.core.PluginHttpRequest
import build.amphora.core.PluginHttpResponse
import build.amphora.core.PluginKeyValue
import build.amphora.core.PluginRuntimeException
import build.amphora.core.PluginSecretVault
import build.amphora.core.PluginTransferWork
import build.amphora.core.PluginWorkRunner
import build.amphora.core.TransferException
import build.amphora.core.TransferStreamSink
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * Shared OkHttp 5 client and cooperative cancel watcher for sandboxed Wasm plugin
 * networking in `:plugin-host`. Redirects and connection-failure retries are disabled
 * so domain allowlists, HTTPS downgrade blocks, secret header stripping, and transfer
 * failover budgets stay deterministically enforced.
 */
internal object WasmOkHttp {
    const val DEFAULT_CONNECT_TIMEOUT_MS = 20_000
    const val DEFAULT_READ_TIMEOUT_MS = 30_000
    const val CANCEL_POLL_MS = 50L

    val sharedClient: OkHttpClient =
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(24, 5, TimeUnit.MINUTES))
            .dispatcher(
                Dispatcher().apply {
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
            Thread(runnable, "amphora-wasm-cancel").apply { isDaemon = true }
        }
}

/**
 * OkHttp 5 [PluginHttpClient] for sandboxed Wasm plugins with strict domain/redirect
 * enforcement, forbidden-header denylist, secret stripping across authority changes,
 * 32 MiB response ceiling, and cooperative cancellation.
 */
internal class WasmPluginHttpClient(
    private val defaultUserAgent: String = "Amphora-Android/0.3",
    private val baseClient: OkHttpClient = WasmOkHttp.sharedClient,
) : PluginHttpClient {
    private val activeCalls = ConcurrentHashMap.newKeySet<Call>()

    fun cancelAll() {
        for (call in activeCalls) {
            runCatching { call.cancel() }
        }
    }

    override fun send(request: PluginHttpRequest, cancel: CancelToken): PluginHttpResponse {
        if (cancel.isCancelled()) throw PluginRuntimeException.Cancelled()
        if (request.url.contains('\\')) {
            throw PluginRuntimeException.PermissionDenied("Disallowed plugin URL: ${request.url}")
        }
        var currentUrl =
            request.url.toHttpUrlOrNull()
                ?: throw PluginRuntimeException.PermissionDenied("Invalid plugin URL: ${request.url}")
        validateAllowedUrl(
            rawUrl = request.url,
            url = currentUrl,
            previousScheme = null,
            allowedDomains = request.allowedDomains,
            allowLoopbackTest = request.allowLoopbackTest,
        )

        var currentMethod = request.method
        var currentBody = request.body
        var headers = request.headers
        val secretHeaderNames = request.secretHeaderNames.map { it.lowercase(Locale.US) }.toSet()
        val hasSecretHeaders = secretHeaderNames.isNotEmpty()
        var redirects = 0
        val timeoutMs = request.timeoutMs.toInt().coerceIn(1_000, 60_000).toLong()
        val callClient =
            baseClient.newBuilder()
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .build()

        while (true) {
            if (cancel.isCancelled()) throw PluginRuntimeException.Cancelled()
            val contentType =
                headers.firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }?.value?.toMediaTypeOrNull()
            val requestBody =
                when {
                    currentBody.isNotEmpty() -> currentBody.toRequestBody(contentType)
                    currentMethod.equals("POST", ignoreCase = true) ||
                        currentMethod.equals("PUT", ignoreCase = true) ||
                        currentMethod.equals("PATCH", ignoreCase = true) -> ByteArray(0).toRequestBody(contentType)
                    else -> null
                }
            val reqBuilder =
                Request.Builder()
                    .url(currentUrl)
                    .method(currentMethod, requestBody)
            if (headers.none { it.key.equals("User-Agent", ignoreCase = true) }) {
                reqBuilder.header("User-Agent", defaultUserAgent)
            }
            for (header in headers) {
                if (header.key.lowercase(Locale.US) in FORBIDDEN_PLUGIN_HEADERS) continue
                reqBuilder.header(header.key, header.value)
            }
            reqBuilder.header("Accept-Encoding", "identity")

            val call = callClient.newCall(reqBuilder.build())
            activeCalls.add(call)
            val cancelWatch =
                WasmOkHttp.cancelWatcher.scheduleWithFixedDelay(
                    {
                        if (cancel.isCancelled()) {
                            runCatching { call.cancel() }
                        }
                    },
                    WasmOkHttp.CANCEL_POLL_MS,
                    WasmOkHttp.CANCEL_POLL_MS,
                    TimeUnit.MILLISECONDS,
                )
            var redirected = false
            try {
                if (cancel.isCancelled()) throw PluginRuntimeException.Cancelled()
                call.execute().use { response ->
                    val status = response.code
                    val location = response.header("Location")?.trim()
                    if (request.followRedirects && status in REDIRECT_STATUSES && !location.isNullOrEmpty()) {
                        if (redirects >= MAX_REDIRECTS) {
                            return PluginHttpResponse(
                                0u,
                                emptyList(),
                                ByteArray(0),
                                "Too many redirects (>$MAX_REDIRECTS)",
                            )
                        }
                        if (location.contains('\\')) {
                            throw PluginRuntimeException.PermissionDenied("Disallowed redirect Location: $location")
                        }
                        val nextUrl =
                            currentUrl.resolve(location)
                                ?: throw PluginRuntimeException.PermissionDenied("Invalid redirect Location: $location")
                        validateAllowedUrl(
                            rawUrl = location,
                            url = nextUrl,
                            previousScheme = currentUrl.scheme,
                            allowedDomains = request.allowedDomains,
                            allowLoopbackTest = request.allowLoopbackTest,
                        )
                        val sameAuth = sameAuthority(currentUrl, nextUrl)
                        val nextHost = nextUrl.host.lowercase(Locale.US)
                        val targetAllowsSecrets =
                            (request.allowLoopbackTest && isLoopbackHost(nextHost)) ||
                                request.secretDomains.any { it.equals(nextHost, ignoreCase = true) }
                        if (!sameAuth || !targetAllowsSecrets) {
                            headers =
                                headers.filterNot {
                                    isSensitiveHeader(it.key) || secretHeaderNames.contains(it.key.lowercase(Locale.US))
                                }
                        }
                        val convertToGet =
                            (
                                status == 303 &&
                                    !currentMethod.equals("GET", ignoreCase = true) &&
                                    !currentMethod.equals("HEAD", ignoreCase = true)
                                ) ||
                                (status in METHOD_TO_GET_STATUSES && currentMethod.equals("POST", ignoreCase = true))
                        if (convertToGet) {
                            currentMethod = "GET"
                            currentBody = ByteArray(0)
                            headers =
                                headers.filterNot {
                                    it.key.equals("Content-Length", ignoreCase = true) ||
                                        it.key.equals("Content-Type", ignoreCase = true)
                                }
                        }
                        currentUrl = nextUrl
                        redirects += 1
                        redirected = true
                    }

                    if (!redirected) {
                        val respHeaders = collectSafeResponseHeaders(response, location)
                        val bodyBytes = response.body.byteStream().use { input -> readBounded(input, cancel) }
                        return PluginHttpResponse(
                            status = status.coerceAtLeast(0).toUInt(),
                            headers = respHeaders,
                            body = bodyBytes,
                            error = null,
                        )
                    }
                }
            } catch (e: PluginRuntimeException) {
                throw e
            } catch (e: IOException) {
                if (cancel.isCancelled()) throw PluginRuntimeException.Cancelled()
                val msg = if (hasSecretHeaders) e.javaClass.simpleName else (e.message ?: e.javaClass.simpleName)
                return PluginHttpResponse(0u, emptyList(), ByteArray(0), msg)
            } catch (e: RuntimeException) {
                if (cancel.isCancelled()) throw PluginRuntimeException.Cancelled()
                val msg = if (hasSecretHeaders) e.javaClass.simpleName else (e.message ?: e.javaClass.simpleName)
                return PluginHttpResponse(0u, emptyList(), ByteArray(0), msg)
            } finally {
                cancelWatch.cancel(false)
                activeCalls.remove(call)
            }
        }
    }

    private fun readBounded(input: java.io.InputStream, cancel: CancelToken): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var total = 0
        while (true) {
            if (cancel.isCancelled()) throw PluginRuntimeException.Cancelled()
            val n = input.read(buf)
            if (n < 0) break
            if (n > 0) {
                total += n
                if (total > MAX_RESPONSE_BYTES) {
                    throw PluginRuntimeException.ProtocolException("HTTP response exceeded $MAX_RESPONSE_BYTES bytes")
                }
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }

    private companion object {
        const val MAX_REDIRECTS = 5
        const val MAX_RESPONSE_BYTES = 32 * 1024 * 1024
        val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)
        val METHOD_TO_GET_STATUSES = setOf(301, 302, 303)
        val SAFE_RESPONSE_HEADERS =
            setOf(
                "location",
                "content-type",
                "content-length",
                "retry-after",
                "etag",
                "last-modified",
                "cache-control",
                "link",
            )
        val FORBIDDEN_PLUGIN_HEADERS =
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
            )

        fun collectSafeResponseHeaders(response: Response, location: String?): List<PluginKeyValue> {
            val out = ArrayList<PluginKeyValue>()
            val seenLocation = !location.isNullOrEmpty()
            if (!location.isNullOrEmpty()) {
                out += PluginKeyValue("Location", location)
            }
            val respHeaders = response.headers
            for (i in 0 until respHeaders.size) {
                val name = respHeaders.name(i)
                val value = respHeaders.value(i)
                val lower = name.lowercase(Locale.US)
                if (lower == "set-cookie" || lower == "set-cookie2") continue
                if (lower == "location" && seenLocation) continue
                if (value.isNotEmpty() && (lower in SAFE_RESPONSE_HEADERS || lower.startsWith("x-ratelimit-"))) {
                    out += PluginKeyValue(name, value)
                }
            }
            return out
        }

        fun validateAllowedUrl(
            rawUrl: String,
            url: HttpUrl,
            previousScheme: String?,
            allowedDomains: List<String>,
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
                throw PluginRuntimeException.PermissionDenied("Disallowed plugin URL: $url")
            }
            if (previousScheme.equals("https", ignoreCase = true) && scheme != "https") {
                throw PluginRuntimeException.PermissionDenied("Blocked HTTPS downgrade redirect to $url")
            }
            val isLoopback = isLoopbackHost(host)
            val allowed =
                when (scheme) {
                    "https" ->
                        (allowLoopbackTest && isLoopback) ||
                            allowedDomains.any { domainMatchesPattern(host, it) }
                    "http" -> allowLoopbackTest && isLoopback
                    else -> false
                }
            if (!allowed) {
                throw PluginRuntimeException.PermissionDenied("Domain '$host' is not in plugin allowedDomains")
            }
        }
    }
}

/**
 * OkHttp 5 [ByteFetcher] with HTTP/2 pooling, strict redirect domain validation,
 * forbidden-header filtering, and 256 KiB JNA write coalescing.
 */
internal class WasmByteFetcher(
    private val userAgent: String = "Amphora-Android/0.3",
    private val baseClient: OkHttpClient = WasmOkHttp.sharedClient,
) : ByteFetcher {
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
                if (header.name.lowercase(Locale.US) in FORBIDDEN_TRANSFER_HEADERS) continue
                reqBuilder.header(header.name, header.value)
            }
            reqBuilder.header("Accept-Encoding", "identity")
            request.range?.let { range ->
                val end = range.endInclusive?.toString().orEmpty()
                reqBuilder.header("Range", "bytes=${range.start}-$end")
            }

            val call = baseClient.newCall(reqBuilder.build())
            activeCalls.add(call)
            val cancelWatch =
                WasmOkHttp.cancelWatcher.scheduleWithFixedDelay(
                    {
                        if (cancel.isCancelled()) {
                            runCatching { call.cancel() }
                        }
                    },
                    WasmOkHttp.CANCEL_POLL_MS,
                    WasmOkHttp.CANCEL_POLL_MS,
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

    private companion object {
        const val COALESCE_BUFFER_BYTES = 256 * 1024
        const val MAX_REDIRECTS = 5
        val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)
        val FORBIDDEN_TRANSFER_HEADERS =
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
            val isLoopback = isLoopbackHost(host)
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
    }
}

/**
 * Android Keystore-backed encrypted [PluginSecretVault] storing AES-256-GCM ciphertext per
 * `(scope, slot)` under `<wasmRoot>/vault/`.
 */
internal class WasmAndroidKeystoreVault(
    private val vaultRoot: File,
    private val keyAlias: String = DEFAULT_KEY_ALIAS,
) : PluginSecretVault {
    @Synchronized
    override fun getSecret(scope: String, slot: String): String? {
        val file = secretFile(scope, slot)
        if (!file.isFile) return null
        return try {
            val raw = file.readBytes()
            if (raw.size <= IV_LEN_BYTES) return null
            val iv = raw.copyOfRange(0, IV_LEN_BYTES)
            val cipherText = raw.copyOfRange(IV_LEN_BYTES, raw.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD("$scope:$slot".toByteArray(Charsets.UTF_8))
            String(cipher.doFinal(cipherText), Charsets.UTF_8)
        } catch (_: GeneralSecurityException) {
            file.delete()
            null
        } catch (e: Exception) {
            throw PluginRuntimeException.Io("Failed to decrypt secret slot '$slot': ${e.message}")
        }
    }

    @Synchronized
    override fun setSecret(scope: String, slot: String, value: String) {
        val file = secretFile(scope, slot)
        try {
            file.parentFile?.mkdirs()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            cipher.updateAAD("$scope:$slot".toByteArray(Charsets.UTF_8))
            val iv = cipher.iv
            val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
            val payload = ByteBuffer.allocate(iv.size + encrypted.size).put(iv).put(encrypted).array()
            val tmp = File(file.parentFile, ".${file.name}.tmp")
            tmp.writeBytes(payload)
            if (!tmp.renameTo(file)) {
                file.writeBytes(payload)
                tmp.delete()
            }
        } catch (e: Exception) {
            throw PluginRuntimeException.Io("Failed to encrypt secret slot '$slot': ${e.message}")
        }
    }

    @Synchronized
    override fun deleteSecret(scope: String, slot: String) {
        secretFile(scope, slot).delete()
    }

    private fun secretFile(scope: String, slot: String): File {
        val scopeHash = sha256Hex(scope.toByteArray(Charsets.UTF_8)).substring(0, 24)
        val slotHash = sha256Hex(slot.toByteArray(Charsets.UTF_8)).substring(0, 24)
        return File(File(vaultRoot, scopeHash), "$slotHash.gcm")
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(keyAlias, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec =
            KeyGenParameterSpec.Builder(
                keyAlias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        gen.init(spec)
        return gen.generateKey()
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val DEFAULT_KEY_ALIAS = "amphora_wasm_plugin_vault_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_LEN_BYTES = 12
        const val GCM_TAG_BITS = 128

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}

/** Hermetic in-memory [PluginSecretVault] for JVM unit tests. */
internal class WasmInMemorySecretVault : PluginSecretVault {
    private val secrets = ConcurrentHashMap<Pair<String, String>, String>()

    fun peek(scope: String, slot: String): String? = secrets[scope to slot]

    override fun getSecret(scope: String, slot: String): String? = secrets[scope to slot]

    override fun setSecret(scope: String, slot: String, value: String) {
        secrets[scope to slot] = value
    }

    override fun deleteSecret(scope: String, slot: String) {
        secrets.remove(scope to slot)
    }
}

/** Host-owned JVM thread runner for concurrent `RunTransferJob` piece workers. */
internal class WasmJvmWorkRunner : PluginWorkRunner {
    override fun runParallel(workerCount: UInt, work: PluginTransferWork) {
        val count = workerCount.toInt().coerceIn(1, 24)
        if (count <= 1) {
            work.runWorker()
            return
        }
        val latch = CountDownLatch(count - 1)
        for (idx in 1 until count) {
            val worker =
                Thread(
                    {
                        try {
                            work.runWorker()
                        } finally {
                            latch.countDown()
                        }
                    },
                    "amphora-wasm-xfer-$idx",
                )
            worker.isDaemon = true
            worker.start()
        }
        try {
            work.runWorker()
        } finally {
            var interrupted = false
            while (true) {
                try {
                    latch.await()
                    break
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt()
            }
        }
    }
}

private fun isLoopbackHost(host: String): Boolean =
    host == "127.0.0.1" || host == "localhost" || host == "::1" || host == "[::1]"

private fun domainMatchesPattern(host: String, pattern: String): Boolean {
    val h = host.lowercase(Locale.US)
    val p = pattern.lowercase(Locale.US)
    return if (p.startsWith("*.")) {
        val suffix = p.substring(2)
        h.length > suffix.length + 1 && h.endsWith(".$suffix")
    } else {
        h == p
    }
}

private fun sameAuthority(a: HttpUrl, b: HttpUrl): Boolean = a.scheme.equals(b.scheme, ignoreCase = true) &&
    a.host.equals(b.host, ignoreCase = true) &&
    a.port == b.port

private fun isSensitiveHeader(name: String): Boolean = name.equals("Authorization", ignoreCase = true) ||
    name.equals("Proxy-Authorization", ignoreCase = true) ||
    name.equals("Cookie", ignoreCase = true)
