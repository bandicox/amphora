package build.amphora.sdk.internal.engine

import build.amphora.core.verifyEd25519 as coreVerifyEd25519
import build.amphora.sdk.internal.AmphoraLog
import build.amphora.sdk.internal.io.toHex
import build.amphora.sdk.internal.io.writeAtomically
import build.amphora.sdk.internal.io.writeTextAtomically
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Shared client and verified disk cache for Ed25519-signed JSON channels published on
 * `amphora-cache` (used by `GameFixSync`; HTTP helper also shared with `CoreRuntimeBridge`).
 *
 * Enforces bounded HTTP responses, TTL/backoff `.checked` markers, 503 6-hour shutdown backoff,
 * Ed25519 signature verification over canonical metadata, SHA-256 + byte-length verification of
 * the payload body, and atomic commit (`body` first, `meta` second).
 */
internal object SignedChannelStore {
    internal const val MAX_META_BYTES: Int = 16 * 1024
    internal const val CONNECT_TIMEOUT_MS: Int = 4_000
    internal const val READ_TIMEOUT_MS: Int = 8_000
    internal const val SUCCESS_TTL_MS: Long = 6L * 60L * 60L * 1000L // 6 hours
    internal const val ERROR_BACKOFF_MS: Long = 30L * 60L * 1000L // 30 minutes
    internal const val DISABLED_503_BACKOFF_MS: Long = 6L * 60L * 60L * 1000L // 6 hours

    internal val SHA256_REGEX: Regex = Regex("""^[0-9a-f]{64}$""")
    internal val SIGNATURE_REGEX: Regex = Regex("""^[0-9a-f]{128}$""")

    internal data class HttpResponse(val code: Int, val bytes: ByteArray)

    internal class ChannelSpec<M, R>(
        val logTag: String,
        val remotePrefix: String,
        val metaFileName: String,
        val bodyFileName: String,
        val checkedFileName: String,
        val bodyErrorPrefix: String,
        val maxBodyBytes: Int,
        val decodeMeta: (String) -> M,
        val verifyMeta: (M, Map<String, ByteArray>) -> String?,
        val metaSha256: (M) -> String,
        val metaSize: (M) -> Long,
        val parseAndValidateBody: (ByteArray) -> Pair<R?, String?>,
        val logUpdated: (M, R) -> String,
    )

    internal fun verifyEd25519(
        signatureHex: String?,
        keyId: String?,
        payload: ByteArray,
        trustedPublicKeys: Map<String, ByteArray>,
    ): String? {
        val signature = signatureHex ?: return "unsigned"
        val key = keyId?.let { trustedPublicKeys[it] } ?: return "untrusted_key"
        if (!SIGNATURE_REGEX.matches(signature)) return "malformed_signature"
        return if (coreVerifyEd25519(key, payload, hexBytes(signature))) null else "bad_signature"
    }

    internal fun <M, R> loadCached(dir: File, spec: ChannelSpec<M, R>, trustedPublicKeys: Map<String, ByteArray>): R? {
        val metaFile = File(dir, spec.metaFileName)
        val bodyFile = File(dir, spec.bodyFileName)
        if (!metaFile.isFile || !bodyFile.isFile) return null
        return runCatching {
            val meta = spec.decodeMeta(metaFile.readText())
            val reject = spec.verifyMeta(meta, trustedPublicKeys)
            if (reject != null) {
                AmphoraLog.w("${spec.logTag}: purging cached ${spec.bodyFileName} ($reject)")
                purgeCached(dir, spec)
                return null
            }
            val bytes = bodyFile.readBytes()
            if (bytes.size.toLong() != spec.metaSize(meta) || sha256Hex(bytes) != spec.metaSha256(meta).lowercase()) {
                AmphoraLog.w("${spec.logTag}: purging cached ${spec.bodyFileName} (digest_mismatch)")
                purgeCached(dir, spec)
                return null
            }
            val (parsed, invalid) = spec.parseAndValidateBody(bytes)
            if (invalid != null || parsed == null) {
                AmphoraLog.w("${spec.logTag}: purging cached ${spec.bodyFileName} (${invalid ?: "invalid"})")
                purgeCached(dir, spec)
                return null
            }
            parsed
        }.getOrElse { err ->
            AmphoraLog.w("${spec.logTag}: failed to load cached ${spec.bodyFileName}; purging", err)
            purgeCached(dir, spec)
            null
        }
    }

    internal fun <M, R> sync(
        baseUrl: String?,
        dir: File,
        spec: ChannelSpec<M, R>,
        nowMs: Long,
        trustedPublicKeys: Map<String, ByteArray>,
        force: Boolean = false,
    ): Pair<String, R?> {
        val cleanBase = baseUrl?.trim()?.trimEnd('/').orEmpty()
        if (cleanBase.isEmpty()) return "no_url" to null

        if (!force) {
            val nextAllowed = readNextCheckAt(dir, spec.checkedFileName)
            if (nextAllowed > nowMs) return "ttl_skip" to null
        }

        return runCatching<Pair<String, R?>> {
            var attempt = 0
            while (true) {
                val metaResp = httpGet("$cleanBase/${spec.remotePrefix}/${spec.metaFileName}", MAX_META_BYTES)
                when (metaResp.code) {
                    404 -> {
                        writeNextCheckAt(dir, spec.checkedFileName, nowMs + SUCCESS_TTL_MS)
                        return@runCatching "not_found" to null
                    }
                    503 -> {
                        writeNextCheckAt(dir, spec.checkedFileName, nowMs + DISABLED_503_BACKOFF_MS)
                        return@runCatching "disabled" to null
                    }
                    !in 200..299 -> {
                        writeNextCheckAt(dir, spec.checkedFileName, nowMs + ERROR_BACKOFF_MS)
                        return@runCatching "http_${metaResp.code}" to null
                    }
                }
                val metaText = metaResp.bytes.toString(Charsets.UTF_8)
                val meta = spec.decodeMeta(metaText)
                val reject = spec.verifyMeta(meta, trustedPublicKeys)
                if (reject != null) {
                    AmphoraLog.w("${spec.logTag}: rejected remote meta ($reject)")
                    writeNextCheckAt(dir, spec.checkedFileName, nowMs + ERROR_BACKOFF_MS)
                    return@runCatching "rejected_$reject" to null
                }

                val expectedSha = spec.metaSha256(meta).lowercase()
                val cachedMeta =
                    runCatching {
                        val f = File(dir, spec.metaFileName)
                        if (f.isFile && File(dir, spec.bodyFileName).isFile) {
                            spec.decodeMeta(f.readText())
                        } else {
                            null
                        }
                    }.getOrNull()
                if (cachedMeta != null && spec.metaSha256(cachedMeta).equals(expectedSha, ignoreCase = true)) {
                    writeNextCheckAt(dir, spec.checkedFileName, nowMs + SUCCESS_TTL_MS)
                    return@runCatching "up_to_date" to null
                }

                val bodyResp =
                    httpGet("$cleanBase/${spec.remotePrefix}/${spec.bodyFileName}?sha=$expectedSha", spec.maxBodyBytes)
                if (bodyResp.code == 409 && attempt == 0) {
                    attempt++
                    continue
                }
                if (bodyResp.code !in 200..299) {
                    writeNextCheckAt(dir, spec.checkedFileName, nowMs + ERROR_BACKOFF_MS)
                    return@runCatching "${spec.bodyErrorPrefix}_http_${bodyResp.code}" to null
                }
                val bytes = bodyResp.bytes
                if (bytes.size.toLong() != spec.metaSize(meta) || sha256Hex(bytes) != expectedSha) {
                    if (attempt == 0) {
                        attempt++
                        continue
                    }
                    AmphoraLog.w("${spec.logTag}: rejected remote ${spec.bodyErrorPrefix} (digest_mismatch)")
                    writeNextCheckAt(dir, spec.checkedFileName, nowMs + ERROR_BACKOFF_MS)
                    return@runCatching "rejected_digest_mismatch" to null
                }
                val (parsed, invalid) = spec.parseAndValidateBody(bytes)
                if (invalid != null || parsed == null) {
                    AmphoraLog.w("${spec.logTag}: rejected remote ${spec.bodyErrorPrefix} (${invalid ?: "invalid"})")
                    writeNextCheckAt(dir, spec.checkedFileName, nowMs + ERROR_BACKOFF_MS)
                    return@runCatching "rejected_${invalid ?: "invalid"}" to null
                }

                dir.mkdirs()
                writeAtomically(File(dir, spec.bodyFileName), bytes)
                writeTextAtomically(File(dir, spec.metaFileName), metaText)
                writeNextCheckAt(dir, spec.checkedFileName, nowMs + SUCCESS_TTL_MS)
                AmphoraLog.i("${spec.logTag}: ${spec.logUpdated(meta, parsed)}")
                return@runCatching "updated" to parsed
            }
            error("unreachable")
        }.getOrElse { err ->
            AmphoraLog.w("${spec.logTag}: sync failed", err)
            runCatching { writeNextCheckAt(dir, spec.checkedFileName, nowMs + ERROR_BACKOFF_MS) }
            "error" to null
        }
    }

    internal fun httpGet(url: String, maxBytes: Int): HttpResponse {
        val conn =
            (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Amphora-SDK/1")
                setRequestProperty("Accept", "application/json")
            }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            if (stream == null) return HttpResponse(code, ByteArray(0))
            val out = ByteArrayOutputStream()
            stream.use { input ->
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > maxBytes) error("response exceeds $maxBytes bytes")
                    out.write(buf, 0, n)
                }
            }
            return HttpResponse(code, out.toByteArray())
        } finally {
            conn.disconnect()
        }
    }

    internal fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

    internal fun hexBytes(hex: String): ByteArray = ByteArray(hex.length / 2) { i ->
        hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }

    private fun <M, R> purgeCached(dir: File, spec: ChannelSpec<M, R>) {
        File(dir, spec.metaFileName).delete()
        File(dir, spec.bodyFileName).delete()
    }

    private fun readNextCheckAt(dir: File, fileName: String): Long = runCatching {
        File(dir, fileName).takeIf { it.isFile }?.readText()?.trim()?.toLong() ?: 0L
    }.getOrDefault(0L)

    private fun writeNextCheckAt(dir: File, fileName: String, nextMs: Long) {
        dir.mkdirs()
        writeTextAtomically(File(dir, fileName), nextMs.toString())
    }
}
