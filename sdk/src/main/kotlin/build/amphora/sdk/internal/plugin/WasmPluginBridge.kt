package build.amphora.sdk.internal.plugin

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import build.amphora.core.CancelToken
import build.amphora.core.PluginHttpClient
import build.amphora.core.PluginHttpRequest
import build.amphora.core.PluginHttpResponse
import build.amphora.core.PluginKeyValue
import build.amphora.core.PluginRuntimeException
import build.amphora.core.PluginSecretVault
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Thin Android `HttpURLConnection` adapter implementing `amphora-core`'s [PluginHttpClient]
 * for Stage P sandboxed Wasm plugins.
 *
 * Enforces the signed manifest's `allowedDomains` (plus `allowLoopbackTest` in tests) on the
 * initial URL and every 30x redirect hop, blocks `https -> http` downgrades and `@` userinfo,
 * strips `Authorization`/`Proxy-Authorization`/`Cookie` across authority changes, caps response
 * bodies at 4 MiB, and supports immediate socket cancellation via [cancelAll].
 */
internal class HttpUrlConnectionPluginHttpClient(private val defaultUserAgent: String = "Amphora-Android/0.3") :
    PluginHttpClient {
    private val activeConns = ConcurrentHashMap.newKeySet<HttpURLConnection>()

    fun cancelAll() {
        for (conn in activeConns) {
            runCatching { conn.disconnect() }
        }
    }

    override fun send(request: PluginHttpRequest, cancel: CancelToken): PluginHttpResponse {
        if (cancel.isCancelled()) throw PluginRuntimeException.Cancelled()
        var currentUrl =
            try {
                URL(request.url)
            } catch (e: Exception) {
                throw PluginRuntimeException.PermissionDenied("Invalid plugin URL: ${request.url}")
            }
        validateAllowedUrl(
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
        val timeoutMs = request.timeoutMs.toInt().coerceIn(1_000, 30_000)

        while (true) {
            if (cancel.isCancelled()) throw PluginRuntimeException.Cancelled()
            val conn =
                try {
                    currentUrl.openConnection() as HttpURLConnection
                } catch (e: Exception) {
                    if (cancel.isCancelled()) throw PluginRuntimeException.Cancelled()
                    val msg = if (hasSecretHeaders) e.javaClass.simpleName else (e.message ?: e.javaClass.simpleName)
                    return PluginHttpResponse(0u, emptyList(), ByteArray(0), msg)
                }
            activeConns.add(conn)
            val cancelWatch =
                CANCEL_WATCHER.scheduleWithFixedDelay(
                    {
                        if (cancel.isCancelled()) {
                            runCatching { conn.disconnect() }
                        }
                    },
                    CANCEL_POLL_MS,
                    CANCEL_POLL_MS,
                    TimeUnit.MILLISECONDS,
                )
            var redirected = false
            try {
                if (cancel.isCancelled()) throw PluginRuntimeException.Cancelled()
                conn.requestMethod = currentMethod
                conn.connectTimeout = timeoutMs
                conn.readTimeout = timeoutMs
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("Accept-Encoding", "identity")
                val hasUa = headers.any { it.key.equals("User-Agent", ignoreCase = true) }
                if (!hasUa) {
                    conn.setRequestProperty("User-Agent", defaultUserAgent)
                }
                for (header in headers) {
                    conn.setRequestProperty(header.key, header.value)
                }
                if (currentBody.isNotEmpty()) {
                    conn.doOutput = true
                    conn.outputStream.use { it.write(currentBody) }
                }

                if (cancel.isCancelled()) throw PluginRuntimeException.Cancelled()
                val status = conn.responseCode
                val location = conn.getHeaderField("Location")?.trim()
                if (request.followRedirects && status in REDIRECT_STATUSES && !location.isNullOrEmpty()) {
                    if (redirects >= MAX_REDIRECTS) {
                        return PluginHttpResponse(0u, emptyList(), ByteArray(0), "Too many redirects (>$MAX_REDIRECTS)")
                    }
                    val nextUrl =
                        try {
                            URL(currentUrl, location)
                        } catch (e: Exception) {
                            throw PluginRuntimeException.PermissionDenied("Invalid redirect Location: $location")
                        }
                    validateAllowedUrl(
                        url = nextUrl,
                        previousScheme = currentUrl.protocol,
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
                    if (status in METHOD_TO_GET_STATUSES && currentMethod.equals("POST", ignoreCase = true)) {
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
                    val respHeaders = collectSafeResponseHeaders(conn, location)
                    val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                    val bodyBytes =
                        if (stream == null) {
                            ByteArray(0)
                        } else {
                            stream.use { input -> readBounded(input, cancel) }
                        }
                    return PluginHttpResponse(
                        status = status.coerceAtLeast(0).toUInt(),
                        headers = respHeaders,
                        body = bodyBytes,
                        error = null,
                    )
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
                activeConns.remove(conn)
                runCatching { conn.disconnect() }
            }
        }
    }

    private fun readBounded(input: java.io.InputStream, cancel: CancelToken): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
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

    internal companion object {
        const val MAX_REDIRECTS = 5
        const val MAX_RESPONSE_BYTES = 4 * 1024 * 1024
        const val CANCEL_POLL_MS = 50L
        val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)
        val METHOD_TO_GET_STATUSES = setOf(301, 302, 303)
        private val SAFE_RESPONSE_HEADERS =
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
        private val CANCEL_WATCHER =
            Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "amphora-plugin-http-cancel").apply { isDaemon = true }
            }

        private fun collectSafeResponseHeaders(conn: HttpURLConnection, location: String?): List<PluginKeyValue> {
            val out = ArrayList<PluginKeyValue>()
            val seenLocation = !location.isNullOrEmpty()
            if (seenLocation) {
                out += PluginKeyValue("Location", location!!)
            }
            for ((name, values) in conn.headerFields.orEmpty()) {
                if (name == null || values.isNullOrEmpty()) continue
                val lower = name.lowercase(Locale.US)
                if (lower == "set-cookie" || lower == "set-cookie2") continue
                if (lower == "location" && seenLocation) continue
                if (lower in SAFE_RESPONSE_HEADERS || lower.startsWith("x-ratelimit-")) {
                    for (v in values) {
                        if (!v.isNullOrEmpty()) {
                            out += PluginKeyValue(name, v)
                        }
                    }
                }
            }
            return out
        }

        fun isLoopbackHost(host: String): Boolean =
            host == "127.0.0.1" || host == "localhost" || host == "::1" || host == "[::1]"

        fun validateAllowedUrl(
            url: URL,
            previousScheme: String?,
            allowedDomains: List<String>,
            allowLoopbackTest: Boolean,
        ) {
            val raw = url.toString()
            val scheme = url.protocol.lowercase(Locale.US)
            val host = url.host.lowercase(Locale.US)
            if (raw.contains('\\') || !url.userInfo.isNullOrEmpty() || host.isEmpty() || host.endsWith(".")) {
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

/**
 * Android Keystore-backed encrypted [PluginSecretVault] storing AES-256-GCM ciphertext per
 * `(scope, slot)` under `<dataDir>/wasm-plugins/vault/`. Secrets are never stored in plaintext
 * and each `(pluginId, publisherPubKey)` gets an isolated directory hash (Fable §3.8).
 */
internal class AndroidKeystorePluginVault(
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
            // Keystore key invalidated or backup restored onto a new device: delete unreadable
            // ciphertext and treat slot as missing so the user can cleanly re-authenticate.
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
internal class InMemoryPluginSecretVault : PluginSecretVault {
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
