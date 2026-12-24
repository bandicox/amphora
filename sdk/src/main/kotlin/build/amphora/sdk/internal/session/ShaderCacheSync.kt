package build.amphora.sdk.internal.session

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import build.amphora.core.verifyEd25519
import build.amphora.sdk.engine.InstalledRuntime
import build.amphora.sdk.engine.RuntimeManifest
import build.amphora.sdk.internal.AmphoraJson
import build.amphora.sdk.internal.AmphoraLog
import build.amphora.sdk.internal.engine.VulkanDriverRouter
import build.amphora.sdk.internal.io.writeTextAtomically
import build.amphora.sdk.library.Game
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.time.Instant
import java.time.OffsetDateTime
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.Serializable

/**
 * Syncs GPU-agnostic Fossilize `.foz` pipeline archives with the shared cloud cache
 * (`amphora-cache` Worker + R2):
 * - Pre-launch: checks `<baseUrl>/v1/foz/<bucket>/<exeSha256>.meta.json`, verifies its Ed25519
 *   signature against an embedded trusted key (see [signedPayload]) and only then downloads
 *   `<exeSha256>.foz` into `<cacheDir>/fossilize/pool/cloud.foz`, whose bytes must match the signed
 *   `sha256`/`size`. [FossilizeReplayer] then compiles it locally for this device's Turnip GPU
 *   before Wine starts. Pools larger than [METERED_DOWNLOAD_CAP_BYTES] are skipped on metered networks.
 * - Post-session: on unmetered networks when `mode == "sync"`, uploads any newly recorded
 *   `<cacheDir>/fossilize/record/` `.foz` delta (pipelines absent from the pool) in the background.
 *
 * Every network call is strictly bounded and non-fatal: offline devices or server errors never
 * delay or block game launch or session exit.
 */
internal object ShaderCacheSync {
    private const val CLOUD_FOZ = "cloud.foz"
    private const val CLOUD_SHA = "cloud.sha256"
    private const val CLOUD_CHECKED = "cloud.checked"
    private const val CLOUD_KEY_ID = "cloud.keyid"
    private const val CLOUD_UPDATED_AT = "cloud.updated_at"
    private const val CLOUD_SCOPE = "cloud.scope"
    private const val UPLOADED_LOG = "record.uploaded"
    private const val CIRCUIT_FILE = "shader_cloud_circuit.txt"

    private const val MIN_FOZ_BYTES = 64L
    private const val MAX_META_BYTES = 64 * 1024
    private const val MAX_UPLOAD_BYTES = 95L * 1024L * 1024L
    private const val MAX_DOWNLOAD_BYTES = 256L * 1024L * 1024L
    internal const val METERED_DOWNLOAD_CAP_BYTES = 4L * 1024L * 1024L
    private const val HIT_CHECK_TTL_MS = 6L * 60L * 60L * 1000L // 6 hours
    private const val MISS_CHECK_TTL_MS = 10L * 60L * 1000L // 10 minutes
    internal const val PRUNE_SAFETY_MARGIN_MS = 15L * 60L * 1000L // 15 min: safely exceeds any merge job duration
    private const val DISABLED_503_BACKOFF_MS = 6L * 60L * 60L * 1000L // 6 hours on explicit 503 shutdown
    private val ERROR_BACKOFF_MS =
        longArrayOf(
            5L * 60L * 1000L, // 1st failure: 5 min
            30L * 60L * 1000L, // 2nd failure: 30 min
            2L * 60L * 60L * 1000L, // 3rd failure: 2 hours
            6L * 60L * 60L * 1000L, // 4th+ failure: 6 hours cap
        )
    private const val CONNECT_TIMEOUT_MS = 4_000
    private const val META_READ_TIMEOUT_MS = 8_000
    private const val TRANSFER_READ_TIMEOUT_MS = 120_000

    private val FOZ_MAGIC =
        byteArrayOf(
            0x81.toByte(),
            'F'.code.toByte(),
            'O'.code.toByte(),
            'S'.code.toByte(),
            'S'.code.toByte(),
            'I'.code.toByte(),
            'L'.code.toByte(),
            'I'.code.toByte(),
            'Z'.code.toByte(),
            'E'.code.toByte(),
            'D'.code.toByte(),
            'B'.code.toByte(),
        )

    /** [FOZ_MAGIC] plus the 4-byte format version. */
    private val FOZ_HEADER_BYTES = FOZ_MAGIC.size + 4
    private val MAJOR_VERSION_REGEX = Regex("""(?:^|[^0-9])(\d+)\.""")
    private val SHA256_REGEX = Regex("""^[0-9a-f]{64}$""")
    private val SIGNATURE_REGEX = Regex("""^[0-9a-f]{128}$""")
    private val WHITESPACE_REGEX = Regex("""\s+""")

    private data class PostResponse(val code: Int, val serverDateMs: Long?)

    /**
     * Strips non-printable-ASCII characters to match `amphora-cache`'s `sanitizeHeader()`
     * and prevent OkHttp's `HttpURLConnection.setRequestProperty` from throwing on CJK/UTF-8
     * `.exe` names or localized `Build.MODEL` strings.
     */
    internal fun sanitizeHeaderValue(value: String?, maxLen: Int = 96): String? {
        if (value.isNullOrEmpty()) return null
        val sb = StringBuilder(minOf(value.length, maxLen))
        for (ch in value) {
            if (ch in '\u0020'..'\u007e') {
                sb.append(ch)
                if (sb.length >= maxLen) break
            }
        }
        return sb.toString().trim().ifEmpty { null }
    }

    private const val SIGNATURE_DOMAIN = "amphora-foz-v1"

    /** Production `amphora-cache` signing keys by `keyId` (single source of truth in `amphora-core`). */
    internal val TRUSTED_PUBLIC_KEYS: Map<String, ByteArray>
        get() = build.amphora.sdk.internal.engine.CoreRuntimeBridge.defaultTrustedPublicKeysMap()

    @Serializable
    internal data class RemotePoolMeta(
        val gameId: String = "",
        val bucket: String = "",
        val sha256: String,
        val size: Long,
        val updatedAt: String = "",
        val exeName: String? = null,
        val signature: String? = null,
        val keyId: String? = null,
    )

    data class SyncOutcome(
        val status: String,
        val bucket: String = "",
        val downloaded: Boolean = false,
        val bytes: Long = 0L,
        val sha256: String = "",
        val durationMs: Long = 0L,
    )

    internal data class UploadRequest(
        val baseUrl: String,
        val bucket: String,
        val gameId: String,
        val exeSha256: String,
        val exeName: String,
        val runtimeName: String,
        val cacheDirPath: String,
        val logFilePath: String? = null,
    )

    internal data class PendingUpload(
        val status: String,
        val request: UploadRequest? = null,
        val fileCount: Int = 0,
        val totalBytes: Long = 0L,
        val oversized: Int = 0,
    )

    data class UploadOutcome(
        val status: String = "ok",
        val uploaded: Int = 0,
        val duplicates: Int = 0,
        val skipped: Int = 0,
        val durationMs: Long = 0L,
        val retryable: Boolean = false,
    )

    /**
     * Derives the translation-layer bucket from [manifest] (e.g. `dxvk3-vkd3d3` for Turnip,
     * `dxvk3-vkd3d3-wrapper` when routed through `libvulkan_wrapper.so`).
     * Isolates wrapper pools from Turnip pools because the two backends advertise different
     * emulated Vulkan feature sets and pipeline flags.
     */
    internal fun shaderBucket(manifest: RuntimeManifest): String =
        shaderBucket(manifest, isWrapper = false, isPanvk = false)

    internal fun shaderBucket(manifest: RuntimeManifest, isWrapper: Boolean, isPanvk: Boolean = false): String {
        val parts = ArrayList<String>(2)
        manifest.dxvk?.version?.let { v ->
            majorVersion(v)?.let { parts += "dxvk$it" }
        }
        manifest.vkd3d?.version?.let { v ->
            majorVersion(v)?.let { parts += "vkd3d$it" }
        }
        val base = if (parts.isEmpty()) "vk" else parts.joinToString("-")
        return when {
            isWrapper -> "$base-wrapper"
            isPanvk -> "$base-panvk"
            else -> base
        }
    }

    internal fun hasFozMagic(bytes: ByteArray, length: Int = bytes.size): Boolean {
        if (length < FOZ_HEADER_BYTES) return false
        for (i in FOZ_MAGIC.indices) {
            if (bytes[i] != FOZ_MAGIC[i]) return false
        }
        return true
    }

    /**
     * Canonical bytes signed by the `amphora-cache` publisher (must match it bit-for-bit):
     * `amphora-foz-v1\n{bucket}\n{gameId}\n{sha256_lower}\n{size}\n{updatedAt}` in UTF-8, no trailing newline.
     */
    internal fun signedPayload(
        bucket: String,
        gameId: String,
        sha256: String,
        size: Long,
        updatedAt: String,
    ): ByteArray = listOf(SIGNATURE_DOMAIN, bucket, gameId, sha256, size.toString(), updatedAt)
        .joinToString("\n")
        .toByteArray(Charsets.UTF_8)

    /** Returns `null` when [meta] carries a valid signature for [bucket]/[gameId] by a trusted key, else the reason. */
    internal fun verifyMeta(
        meta: RemotePoolMeta,
        bucket: String,
        gameId: String,
        trustedPublicKeys: Map<String, ByteArray>,
    ): String? {
        val signature = meta.signature ?: return "unsigned"
        val key = meta.keyId?.let { trustedPublicKeys[it] } ?: return "untrusted_key"
        if (!SIGNATURE_REGEX.matches(signature)) return "malformed_signature"
        val payload = signedPayload(bucket, gameId, meta.sha256.lowercase(), meta.size, meta.updatedAt)
        return if (verifyEd25519(key, payload, hexBytes(signature))) null else "bad_signature"
    }

    /** True unless the active network is known to be unmetered; `false` without a [Context] (JVM tests). */
    internal fun isMeteredNetwork(context: Context?): Boolean {
        if (context == null) return false
        return runCatching {
            context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered ?: true
        }.getOrDefault(true)
    }

    /**
     * Downloads a newer signed cloud `.foz` into `<cacheDir>/fossilize/pool/cloud.foz` if available.
     * [trustedPublicKeys] defaults to [TRUSTED_PUBLIC_KEYS]; [isCancelled] is polled while streaming
     * (as is the thread interrupt flag) and aborts without tripping the circuit breaker.
     */
    fun syncBeforeLaunch(
        baseUrl: String?,
        mode: String,
        runtime: InstalledRuntime,
        game: Game,
        cacheDir: File,
        sessionEnv: Map<String, String>,
        nowMs: Long = System.currentTimeMillis(),
        onStart: () -> Unit = {},
        trustedPublicKeys: Map<String, ByteArray> = TRUSTED_PUBLIC_KEYS,
        isMetered: () -> Boolean = { false },
        isCancelled: () -> Boolean = { false },
        activeConnection: AtomicReference<HttpURLConnection?>? = null,
    ): SyncOutcome {
        val t0 = System.currentTimeMillis()
        val cleanBase = baseUrl?.trim()?.trimEnd('/').orEmpty()
        purgeUnverifiedCloudPool(FossilizeReplayer.poolDir(cacheDir), trustedPublicKeys)
        deduplicateRecordedFoz(cacheDir)
        if (mode == "off") {
            AmphoraLog.i("shader-cache-sync: skipped (remote disabled by cache.shaderCloud=off)")
            return SyncOutcome("off")
        }
        if (cleanBase.isEmpty()) return SyncOutcome("no_url")
        if (runtime.manifest.fossilize == null || runtime.manifest.mesa == null) return SyncOutcome("no_fossilize")
        if (sessionEnv["MESA_SHADER_CACHE_DISABLE"] == "true") return SyncOutcome("cache_disabled")
        val gameKey = game.exeSha256.lowercase()
        if (!SHA256_REGEX.matches(gameKey)) return SyncOutcome("invalid_game_hash")

        val circuitFile = circuitStateFile(cacheDir)
        if (isCircuitOpen(circuitFile, nowMs)) {
            AmphoraLog.i("shader-cache-sync: skipped (circuit_open)")
            return SyncOutcome("circuit_open")
        }

        val poolDir = FossilizeReplayer.poolDir(cacheDir).apply { mkdirs() }
        val cloudFile = File(poolDir, CLOUD_FOZ)
        val shaFile = File(poolDir, CLOUD_SHA)
        val checkedFile = File(poolDir, CLOUD_CHECKED)
        val keyIdFile = File(poolDir, CLOUD_KEY_ID)
        val updatedAtFile = File(poolDir, CLOUD_UPDATED_AT)
        val scopeFile = File(poolDir, CLOUD_SCOPE)
        val cancelled = { isCancelled() || Thread.currentThread().isInterrupted }

        val halPath = sessionEnv["WINE_ANDROID_VULKAN_HAL"]
        val isWrapper = VulkanDriverRouter.isWrapperHal(halPath)
        val isPanvk = VulkanDriverRouter.isPanvkHal(halPath)
        val bucket = shaderBucket(runtime.manifest, isWrapper, isPanvk)
        val scope = "$bucket:$gameKey"
        val storedScope = readTrimmed(scopeFile)
        if (storedScope != null && storedScope != scope) {
            AmphoraLog.i("shader-cache-sync: scope changed ($storedScope -> $scope); purging stale pool & records")
            listOf(CLOUD_FOZ, CLOUD_SHA, CLOUD_CHECKED, CLOUD_KEY_ID, CLOUD_UPDATED_AT, CLOUD_SCOPE).forEach {
                runCatching { File(poolDir, it).delete() }
            }
            val recordDir = FossilizeReplayer.recordDir(cacheDir)
            recordDir.listFiles()?.forEach { f ->
                if (f.isFile && (f.name.endsWith(".foz") || f.name == UPLOADED_LOG)) runCatching { f.delete() }
            }
        }
        val lastChecked = readLong(checkedFile)
        if (lastChecked != null) {
            val ttl =
                if (cloudFile.isFile && cloudFile.length() >= MIN_FOZ_BYTES) HIT_CHECK_TTL_MS else MISS_CHECK_TTL_MS
            if (nowMs - lastChecked in 0 until ttl) {
                val st = if (cloudFile.isFile) "ttl_hit" else "ttl_miss"
                val localSha = readTrimmed(shaFile).orEmpty()
                if (cloudFile.isFile && localSha.isNotEmpty()) {
                    pruneSupersededRecords(cacheDir, localSha, readTrimmed(updatedAtFile)?.let(::parseInstant))
                }
                AmphoraLog.i("shader-cache-sync: $bucket/${gameKey.take(12)} status=$st")
                return SyncOutcome(st, bucket = bucket, sha256 = localSha)
            }
        }

        return runCatching {
            val metaUrl = "$cleanBase/v1/foz/$bucket/$gameKey.meta.json"
            val (code, body) = httpGetText(metaUrl, META_READ_TIMEOUT_MS, cancelled, activeConnection)
            val elapsed = { System.currentTimeMillis() - t0 }
            if (code == 404) {
                resetCircuit(circuitFile)
                writeTextQuietly(scopeFile, scope)
                writeTextQuietly(checkedFile, nowMs.toString())
                AmphoraLog.i("shader-cache-sync: $bucket/${gameKey.take(12)} status=miss ${elapsed()}ms")
                return@runCatching SyncOutcome("miss", bucket = bucket, durationMs = elapsed())
            }
            if (code == 503) {
                tripCircuit(circuitFile, nowMs, explicitShutdown = true)
                AmphoraLog.i("shader-cache-sync: remote disabled (HTTP 503), circuit open 6h ${elapsed()}ms")
                return@runCatching SyncOutcome("remote_disabled", bucket = bucket, durationMs = elapsed())
            }
            if (code != 200 || body.isNullOrBlank()) {
                if (code >= 500 || code <= 0) tripCircuit(circuitFile, nowMs, explicitShutdown = false)
                AmphoraLog.w("shader-cache-sync: $bucket/${gameKey.take(12)} meta HTTP $code ${elapsed()}ms")
                return@runCatching SyncOutcome("http_$code", bucket = bucket, durationMs = elapsed())
            }
            resetCircuit(circuitFile)

            val meta = AmphoraJson.decodeFromString(RemotePoolMeta.serializer(), body)
            val expectedSha = meta.sha256.lowercase()
            if (!SHA256_REGEX.matches(expectedSha) || meta.size < MIN_FOZ_BYTES || meta.size > MAX_DOWNLOAD_BYTES) {
                AmphoraLog.w("shader-cache-sync: $bucket/${gameKey.take(12)} invalid meta size=${meta.size}")
                return@runCatching SyncOutcome("invalid_meta", bucket = bucket, durationMs = elapsed())
            }
            verifyMeta(meta, bucket, gameKey, trustedPublicKeys)?.let { reason ->
                val shortKey = gameKey.take(12)
                AmphoraLog.w(
                    "shader-cache-sync: $bucket/$shortKey rejected meta ($reason keyId=${meta.keyId ?: "-"}), " +
                        "not downloading ${elapsed()}ms",
                )
                return@runCatching SyncOutcome("rejected_$reason", bucket = bucket, durationMs = elapsed())
            }

            val localSha = readTrimmed(shaFile)
            val remoteUpdatedAt = parseInstant(meta.updatedAt)
            if (localSha == expectedSha && cloudFile.isFile && cloudFile.length() == meta.size) {
                if (remoteUpdatedAt != null && readTrimmed(updatedAtFile) == null) {
                    writeTextQuietly(updatedAtFile, meta.updatedAt)
                }
                writeTextQuietly(scopeFile, scope)
                writeTextQuietly(checkedFile, nowMs.toString())
                pruneSupersededRecords(
                    cacheDir,
                    expectedSha,
                    remoteUpdatedAt ?: readTrimmed(updatedAtFile)?.let(::parseInstant),
                )
                val shortKey = gameKey.take(12)
                AmphoraLog.i(
                    "shader-cache-sync: $bucket/$shortKey status=up_to_date sha=${expectedSha.take(12)} ${elapsed()}ms",
                )
                return@runCatching SyncOutcome(
                    "up_to_date",
                    bucket = bucket,
                    bytes = meta.size,
                    sha256 = expectedSha,
                    durationMs = elapsed(),
                )
            }

            // A signed meta proves the publisher signed it, not that it is the
            // newest they ever signed: never let an older pool replace a newer
            // installed one (signature or not, pipelines only accumulate).
            // A blank or unparseable remote stamp cannot prove it is not older: fail closed.
            val localUpdatedAt = readTrimmed(updatedAtFile)?.let { parseInstant(it) }
            if (cloudFile.isFile && localUpdatedAt != null &&
                (remoteUpdatedAt == null || remoteUpdatedAt.isBefore(localUpdatedAt))
            ) {
                AmphoraLog.w(
                    "shader-cache-sync: $bucket/${gameKey.take(12)} rejected rollback " +
                        "(remote '${meta.updatedAt}' < installed $localUpdatedAt) ${elapsed()}ms",
                )
                return@runCatching SyncOutcome("rollback_rejected", bucket = bucket, durationMs = elapsed())
            }

            if (meta.size > METERED_DOWNLOAD_CAP_BYTES && isMetered()) {
                val capMb = METERED_DOWNLOAD_CAP_BYTES / (1024 * 1024)
                AmphoraLog.i(
                    "shader-cache-sync: $bucket/${gameKey.take(12)} status=metered size=${meta.size}B " +
                        "(> $capMb MiB on metered network), deferring to unmetered ${elapsed()}ms",
                )
                return@runCatching SyncOutcome("metered", bucket = bucket, bytes = meta.size, durationMs = elapsed())
            }
            if (cancelled()) return@runCatching SyncOutcome("cancelled", bucket = bucket, durationMs = elapsed())

            onStart()
            val fozUrl = "$cleanBase/v1/foz/$bucket/$gameKey.foz"
            val tmp = File(poolDir, "$CLOUD_FOZ.tmp")
            val downloaded = httpDownloadFoz(fozUrl, tmp, expectedSha, meta.size, cancelled, activeConnection)
            if (downloaded <= 0L) {
                AmphoraLog.w("shader-cache-sync: $bucket/${gameKey.take(12)} download failed ${elapsed()}ms")
                return@runCatching SyncOutcome("download_failed", bucket = bucket, durationMs = elapsed())
            }

            // Same-directory rename atomically replaces the installed pool; never copy over a live one.
            if (!tmp.renameTo(cloudFile)) {
                tmp.delete()
                AmphoraLog.w("shader-cache-sync: $bucket/${gameKey.take(12)} cannot install ${cloudFile.path}")
                return@runCatching SyncOutcome("install_failed", bucket = bucket, durationMs = elapsed())
            }
            writeTextQuietly(shaFile, expectedSha)
            writeTextQuietly(keyIdFile, meta.keyId.orEmpty())
            if (remoteUpdatedAt != null) writeTextQuietly(updatedAtFile, meta.updatedAt)
            writeTextQuietly(scopeFile, scope)
            writeTextQuietly(checkedFile, nowMs.toString())
            pruneSupersededRecords(cacheDir, expectedSha, remoteUpdatedAt)
            val ms = elapsed()
            val shortKey = gameKey.take(12)
            AmphoraLog.i(
                "shader-cache-sync: downloaded $bucket/$shortKey ${downloaded}B sha=${expectedSha.take(12)} ${ms}ms",
            )
            SyncOutcome(
                "downloaded",
                bucket = bucket,
                downloaded = true,
                bytes = downloaded,
                sha256 = expectedSha,
                durationMs = ms,
            )
        }.getOrElse { e ->
            val ms = System.currentTimeMillis() - t0
            if (cancelled()) {
                AmphoraLog.i("shader-cache-sync: pre-launch sync cancelled (${e.message}) ${ms}ms")
                return SyncOutcome("cancelled", bucket = bucket, durationMs = ms)
            }
            tripCircuit(circuitFile, nowMs, explicitShutdown = false)
            AmphoraLog.w("shader-cache-sync: pre-launch sync skipped (${e.message}) ${ms}ms")
            SyncOutcome("error", bucket = bucket, durationMs = ms)
        }
    }

    /**
     * Drops a `cloud.foz` whose `cloud.keyid` marker is missing, empty or names a key that is no
     * longer in [trustedPublicKeys], so a pool not verified by a currently trusted key is never replayed.
     */
    private fun purgeUnverifiedCloudPool(poolDir: File, trustedPublicKeys: Map<String, ByteArray>) {
        val cloudFile = File(poolDir, CLOUD_FOZ)
        if (!cloudFile.exists() || readTrimmed(File(poolDir, CLOUD_KEY_ID)) in trustedPublicKeys) return
        AmphoraLog.w("shader-cache-sync: removing unverified ${cloudFile.path}")
        listOf(CLOUD_FOZ, CLOUD_SHA, CLOUD_CHECKED, CLOUD_KEY_ID, CLOUD_UPDATED_AT, CLOUD_SCOPE).forEach {
            runCatching { File(poolDir, it).delete() }
        }
    }

    /**
     * Checks whether [cacheDir] has at least one new valid `.foz` delta worth scheduling for
     * background upload, without making any network calls.
     */
    internal fun inspectPendingUpload(
        baseUrl: String?,
        mode: String,
        runtime: InstalledRuntime,
        game: Game,
        cacheDir: File,
        logFilePath: String? = null,
        nowMs: Long = System.currentTimeMillis(),
        isWrapper: Boolean = false,
        isPanvk: Boolean = false,
    ): PendingUpload {
        val cleanBase = baseUrl?.trim()?.trimEnd('/').orEmpty()
        if (mode != "sync") return PendingUpload("disabled_$mode")
        if (cleanBase.isEmpty()) return PendingUpload("no_url")
        if (runtime.manifest.fossilize == null) return PendingUpload("no_fossilize")
        val gameKey = game.exeSha256.lowercase()
        if (!SHA256_REGEX.matches(gameKey)) return PendingUpload("invalid_game_hash")
        val circuitFile = circuitStateFile(cacheDir)
        if (isCircuitOpen(circuitFile, nowMs)) return PendingUpload("circuit_open")

        val allFoz = listRecordedFoz(cacheDir)
        val oversized = allFoz.count { it.length() > MAX_UPLOAD_BYTES }
        val candidates = allFoz.filter { it.length() <= MAX_UPLOAD_BYTES }
        if (candidates.isEmpty()) {
            return PendingUpload(if (oversized > 0) "oversized" else "empty", oversized = oversized)
        }

        val alreadyUploaded = loadUploadedHashes(cacheDir)
        var pendingFiles = 0
        var pendingBytes = 0L
        for (file in candidates) {
            if (!fileHasFozMagic(file)) continue
            val sha = runCatching { sha256File(file) }.getOrNull() ?: continue
            if (sha in alreadyUploaded) continue
            pendingFiles++
            pendingBytes += file.length()
        }
        if (pendingFiles == 0) {
            return PendingUpload(if (oversized > 0) "oversized" else "up_to_date", oversized = oversized)
        }
        val request =
            UploadRequest(
                baseUrl = cleanBase,
                bucket = shaderBucket(runtime.manifest, isWrapper, isPanvk),
                gameId = game.id,
                exeSha256 = gameKey,
                exeName = File(game.exePath).name,
                runtimeName = runtime.manifest.name,
                cacheDirPath = cacheDir.path,
                logFilePath = logFilePath,
            )
        return PendingUpload(
            status = "ready",
            request = request,
            fileCount = pendingFiles,
            totalBytes = pendingBytes,
            oversized = oversized,
        )
    }

    /** Uploads newly recorded delta `.foz` archives after a session ends cleanly. */
    fun uploadDelta(
        baseUrl: String?,
        mode: String,
        runtime: InstalledRuntime,
        game: Game,
        cacheDir: File,
        context: Context? = null,
        requireUnmetered: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
        isWrapper: Boolean = false,
        isPanvk: Boolean = false,
    ): UploadOutcome {
        val cleanBase = baseUrl?.trim()?.trimEnd('/').orEmpty()
        if (mode != "sync") {
            AmphoraLog.i("shader-cache-upload: skipped (mode=$mode)")
            return UploadOutcome(status = "disabled_$mode", skipped = 1)
        }
        if (cleanBase.isEmpty()) return UploadOutcome(status = "no_url", skipped = 1)
        if (runtime.manifest.fossilize == null) return UploadOutcome(status = "no_fossilize", skipped = 1)
        val gameKey = game.exeSha256.lowercase()
        if (!SHA256_REGEX.matches(gameKey)) return UploadOutcome(status = "invalid_game_hash", skipped = 1)
        val request =
            UploadRequest(
                baseUrl = cleanBase,
                bucket = shaderBucket(runtime.manifest, isWrapper, isPanvk),
                gameId = game.id,
                exeSha256 = gameKey,
                exeName = File(game.exePath).name,
                runtimeName = runtime.manifest.name,
                cacheDirPath = cacheDir.path,
            )
        return uploadDelta(
            request = request,
            context = context,
            requireUnmetered = requireUnmetered,
            nowMs = nowMs,
        )
    }

    /**
     * Uploads newly recorded `.foz` deltas described by [request]. Designed to run either
     * directly or inside [ShaderUploadJobService] without needing live in-memory SDK state.
     */
    internal fun uploadDelta(
        request: UploadRequest,
        context: Context? = null,
        requireUnmetered: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
        isCancelled: () -> Boolean = { false },
        activeConnection: AtomicReference<HttpURLConnection?>? = null,
    ): UploadOutcome {
        val t0 = System.currentTimeMillis()
        val cleanBase = request.baseUrl.trim().trimEnd('/')
        if (cleanBase.isEmpty() || request.bucket.isBlank()) {
            return UploadOutcome(status = "invalid_request", skipped = 1)
        }
        val gameKey = request.exeSha256.lowercase()
        if (!SHA256_REGEX.matches(gameKey)) return UploadOutcome(status = "invalid_game_hash", skipped = 1)
        val cacheDir = File(request.cacheDirPath)
        val circuitFile = circuitStateFile(cacheDir)
        if (isCircuitOpen(circuitFile, nowMs)) {
            AmphoraLog.i("shader-cache-upload: skipped (circuit_open)")
            return UploadOutcome(status = "circuit_open", skipped = 1)
        }
        if (requireUnmetered && context != null && isMeteredNetwork(context)) {
            AmphoraLog.i("shader-cache-upload: skipped (metered network)")
            return UploadOutcome(status = "metered", skipped = 1, retryable = true)
        }

        deduplicateRecordedFoz(cacheDir)
        val allFoz = listRecordedFoz(cacheDir)
        val oversized = allFoz.count { it.length() > MAX_UPLOAD_BYTES }
        val candidates = allFoz.filter { it.length() <= MAX_UPLOAD_BYTES }
        if (candidates.isEmpty()) {
            if (oversized > 0) {
                val maxMb = MAX_UPLOAD_BYTES / (1024 * 1024)
                AmphoraLog.w(
                    "shader-cache-upload: skipped $oversized oversized .foz (> $maxMb MiB) for ${gameKey.take(12)}",
                )
                return UploadOutcome(status = "oversized", skipped = oversized)
            }
            AmphoraLog.i("shader-cache-upload: no new pipelines for ${gameKey.take(12)}")
            return UploadOutcome(status = "empty")
        }

        val uploadedFile = File(FossilizeReplayer.rootDir(cacheDir), UPLOADED_LOG)
        val alreadyUploaded = loadUploadedHashes(cacheDir)

        val bucket = request.bucket
        val submitUrl = "$cleanBase/v1/foz/$bucket/$gameKey/submit"
        var uploaded = 0
        var duplicates = 0
        var skipped = oversized
        var cancelled = false
        var retryable = false

        for (file in candidates) {
            if (isCancelled()) {
                cancelled = true
                retryable = true
                break
            }
            if (!fileHasFozMagic(file)) {
                skipped++
                continue
            }
            val sha = runCatching { sha256File(file) }.getOrNull()
            if (sha == null || sha in alreadyUploaded) {
                skipped++
                continue
            }

            val uploadHeaders =
                mapOf(
                    "X-Content-Sha256" to sha,
                    "X-Amphora-Exe" to sanitizeHeaderValue(request.exeName).orEmpty(),
                    "X-Amphora-Runtime" to sanitizeHeaderValue(request.runtimeName).orEmpty(),
                    "X-Amphora-Device" to sanitizeHeaderValue(Build.MODEL).orEmpty(),
                )
            val response =
                runCatching {
                    httpPostFile(
                        url = submitUrl,
                        file = file,
                        headers = uploadHeaders,
                        isCancelled = isCancelled,
                        activeConnection = activeConnection,
                    )
                }.getOrElse { e ->
                    if (isCancelled()) {
                        cancelled = true
                        retryable = true
                        AmphoraLog.i("shader-cache-sync: upload cancelled (${e.message})")
                        PostResponse(-2, null)
                    } else if (e is IllegalArgumentException) {
                        AmphoraLog.w("shader-cache-sync: upload skipped due to invalid request header (${e.message})")
                        PostResponse(-3, null)
                    } else {
                        AmphoraLog.w("shader-cache-sync: upload failed (${e.message})")
                        PostResponse(-1, null)
                    }
                }
            val code = response.code

            if (cancelled) break

            when (code) {
                202 -> {
                    resetCircuit(circuitFile)
                    uploaded++
                    alreadyUploaded += sha
                    appendLineQuietly(uploadedFile, formatUploadedEntry(sha, response.serverDateMs))
                    AmphoraLog.i("shader-cache-sync: uploaded delta $bucket/${gameKey.take(12)} (${file.length()}B)")
                }
                200 -> {
                    resetCircuit(circuitFile)
                    duplicates++
                    alreadyUploaded += sha
                    appendLineQuietly(uploadedFile, formatUploadedEntry(sha, response.serverDateMs))
                }
                503 -> {
                    tripCircuit(circuitFile, nowMs, explicitShutdown = true)
                    skipped++
                    break
                }
                -3 -> {
                    // Client-side argument error must never trip the global shader-cloud circuit breaker.
                    skipped++
                }
                else -> {
                    if (code >= 500 || code < 0) {
                        tripCircuit(circuitFile, nowMs, explicitShutdown = false)
                        retryable = true
                        skipped++
                        break
                    }
                    skipped++
                }
            }
        }
        val ms = System.currentTimeMillis() - t0
        val shortKey = gameKey.take(12)
        val status =
            when {
                cancelled -> "cancelled"
                retryable -> "retry"
                else -> "done"
            }
        AmphoraLog.i(
            "shader-cache-upload: $bucket/$shortKey status=$status " +
                "uploaded=$uploaded dup=$duplicates skipped=$skipped ${ms}ms",
        )
        return UploadOutcome(
            status = status,
            uploaded = uploaded,
            duplicates = duplicates,
            skipped = skipped,
            durationMs = ms,
            retryable = retryable,
        )
    }

    /**
     * Deletes byte-identical duplicate valid `.foz` files under `record/`, keeping the first copy.
     * Safe in all modes (including offline/`download`) since duplicates carry zero extra pipelines.
     */
    internal fun deduplicateRecordedFoz(cacheDir: File): Int {
        val seen = HashSet<String>()
        var deleted = 0
        for (file in listRecordedFoz(cacheDir)) {
            if (!fileHasFozMagic(file)) continue
            val sha = runCatching { sha256File(file) }.getOrNull() ?: continue
            if (!seen.add(sha) && runCatching { file.delete() }.getOrDefault(false)) {
                deleted++
            }
        }
        if (deleted > 0) {
            AmphoraLog.i("shader-cache-sync: removed $deleted duplicate recorded .foz in ${cacheDir.name}")
        }
        return deleted
    }

    /**
     * Removes local `.foz` files under `record/` that are provably superseded by a verified `pool/cloud.foz`:
     * either byte-identical to [cloudSha], or previously accepted by the server at least
     * [PRUNE_SAFETY_MARGIN_MS] before the signed pool's [cloudUpdatedAt]. Un-uploaded recordings and
     * legacy timestamp-less entries are never pruned.
     */
    internal fun pruneSupersededRecords(cacheDir: File, cloudSha: String, cloudUpdatedAt: Instant?): Int {
        val normalizedCloudSha = cloudSha.lowercase()
        val uploaded = loadUploadedRecords(cacheDir)
        val cloudUpdatedMs = cloudUpdatedAt?.toEpochMilli()
        var pruned = 0
        for (file in listRecordedFoz(cacheDir)) {
            val sha = runCatching { sha256File(file) }.getOrNull() ?: continue
            val sameAsPool = sha == normalizedCloudSha
            val uploadedAtMs = uploaded[sha]
            val mergedIntoPool =
                uploadedAtMs != null &&
                    cloudUpdatedMs != null &&
                    cloudUpdatedMs >= uploadedAtMs + PRUNE_SAFETY_MARGIN_MS
            if ((sameAsPool || mergedIntoPool) && runCatching { file.delete() }.getOrDefault(false)) {
                pruned++
            }
        }
        if (pruned > 0) {
            AmphoraLog.i(
                "shader-cache-sync: pruned $pruned superseded recorded .foz (pool sha=${normalizedCloudSha.take(12)})",
            )
        }
        return pruned
    }

    private fun listRecordedFoz(cacheDir: File): List<File> = FossilizeReplayer.recordDir(cacheDir)
        .listFiles()
        .orEmpty()
        .filter { it.isFile && it.name.endsWith(".foz") && it.length() >= MIN_FOZ_BYTES }
        .sortedBy { it.name }

    private fun formatUploadedEntry(sha: String, serverDateMs: Long?): String =
        if (serverDateMs != null && serverDateMs > 0L) "$sha $serverDateMs" else sha

    private fun loadUploadedRecords(cacheDir: File): MutableMap<String, Long?> {
        val uploadedFile = File(FossilizeReplayer.rootDir(cacheDir), UPLOADED_LOG)
        val records = linkedMapOf<String, Long?>()
        if (!uploadedFile.isFile) return records
        runCatching {
            for (raw in uploadedFile.readLines()) {
                val line = raw.trim()
                if (line.isEmpty()) continue
                val parts = line.split(WHITESPACE_REGEX)
                val sha = parts[0].lowercase()
                if (!SHA256_REGEX.matches(sha)) continue
                val ts = parts.getOrNull(1)?.toLongOrNull()?.takeIf { it > 0L }
                val prev = records[sha]
                records[sha] =
                    when {
                        prev == null -> ts
                        ts == null -> prev
                        else -> maxOf(prev, ts)
                    }
            }
        }
        return records
    }

    private fun loadUploadedHashes(cacheDir: File): MutableSet<String> {
        val hashes = loadUploadedRecords(cacheDir).keys.toMutableSet()
        readTrimmed(File(FossilizeReplayer.poolDir(cacheDir), CLOUD_SHA))?.let { hashes += it }
        return hashes
    }

    private fun fileHasFozMagic(file: File): Boolean {
        val head = ByteArray(FOZ_HEADER_BYTES)
        val headRead = runCatching { file.inputStream().use { it.read(head) } }.getOrDefault(0)
        return hasFozMagic(head, headRead)
    }

    private fun majorVersion(version: String): String? = MAJOR_VERSION_REGEX.find(version)?.groupValues?.get(1)

    /** Shared across all games (`<cacheRoot>/shader_cloud_circuit.txt`) so one outage silences all launches. */
    private fun circuitStateFile(cacheDir: File): File {
        val parent = cacheDir.parentFile
        val root = if (parent != null && parent.name == "games" &&
            parent.parentFile != null
        ) {
            parent.parentFile!!
        } else {
            cacheDir
        }
        return File(root, CIRCUIT_FILE)
    }

    private fun isCircuitOpen(file: File, nowMs: Long): Boolean {
        val parts = readTrimmed(file)?.split(':') ?: return false
        val openUntil = parts.getOrNull(1)?.toLongOrNull() ?: return false
        return nowMs < openUntil
    }

    private fun tripCircuit(file: File, nowMs: Long, explicitShutdown: Boolean) {
        val prevFailures = readTrimmed(file)?.substringBefore(':')?.toIntOrNull() ?: 0
        val failures = prevFailures + 1
        val backoff =
            if (explicitShutdown) {
                DISABLED_503_BACKOFF_MS
            } else {
                ERROR_BACKOFF_MS[(failures - 1).coerceIn(0, ERROR_BACKOFF_MS.lastIndex)]
            }
        writeTextQuietly(file, "$failures:${nowMs + backoff}")
    }

    private fun resetCircuit(file: File) {
        if (file.isFile) runCatching { file.delete() }
    }

    private fun httpGetText(
        url: String,
        readTimeoutMs: Int,
        isCancelled: () -> Boolean,
        activeConnection: AtomicReference<HttpURLConnection?>? = null,
    ): Pair<Int, String?> {
        val conn =
            (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = readTimeoutMs
                setRequestProperty("User-Agent", "Amphora-SDK/1")
            }
        activeConnection?.set(conn)
        return try {
            if (isCancelled()) throw InterruptedIOException("request cancelled")
            val code = conn.responseCode
            if (isCancelled()) throw InterruptedIOException("request cancelled")
            val body =
                if (code in 200..299) {
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(8 * 1024)
                    var total = 0
                    conn.inputStream.use { input ->
                        while (true) {
                            if (isCancelled()) throw InterruptedIOException("request cancelled")
                            val n = input.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > MAX_META_BYTES) {
                                throw InterruptedIOException("meta response exceeds $MAX_META_BYTES bytes")
                            }
                            out.write(buf, 0, n)
                        }
                    }
                    out.toString(Charsets.UTF_8.name())
                } else {
                    null
                }
            code to body
        } finally {
            activeConnection?.compareAndSet(conn, null)
            conn.disconnect()
        }
    }

    private fun httpDownloadFoz(
        url: String,
        target: File,
        expectedSha256: String,
        expectedSize: Long,
        isCancelled: () -> Boolean,
        activeConnection: AtomicReference<HttpURLConnection?>? = null,
    ): Long {
        val conn =
            (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = TRANSFER_READ_TIMEOUT_MS
                setRequestProperty("User-Agent", "Amphora-SDK/1")
            }
        activeConnection?.set(conn)
        var ok = false
        return try {
            if (isCancelled()) throw InterruptedIOException("download cancelled")
            if (conn.responseCode != 200) return -1L
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(32 * 1024)
            var total = 0L
            conn.inputStream.use { input ->
                target.outputStream().buffered().use { out ->
                    // A TCP/TLS read may return fewer bytes than the header: accumulate it before the magic check.
                    var head = 0
                    while (head < FOZ_HEADER_BYTES) {
                        if (isCancelled()) throw InterruptedIOException("download cancelled")
                        val n = input.read(buf, head, FOZ_HEADER_BYTES - head)
                        if (n <= 0) break
                        head += n
                    }
                    if (!hasFozMagic(buf, head)) return -1L
                    var n = head
                    while (true) {
                        total += n
                        if (total > expectedSize || total > MAX_DOWNLOAD_BYTES) return -1L
                        md.update(buf, 0, n)
                        out.write(buf, 0, n)
                        if (isCancelled()) throw InterruptedIOException("download cancelled")
                        n = input.read(buf)
                        if (n <= 0) break
                    }
                }
            }
            if (isCancelled()) throw InterruptedIOException("download cancelled")
            if (total != expectedSize) return -1L
            val actualSha = md.digest().joinToString("") { "%02x".format(it) }
            if (actualSha != expectedSha256) return -1L
            ok = true
            total
        } finally {
            activeConnection?.compareAndSet(conn, null)
            if (!ok) target.delete()
            conn.disconnect()
        }
    }

    private fun httpPostFile(
        url: String,
        file: File,
        headers: Map<String, String>,
        isCancelled: () -> Boolean = { false },
        activeConnection: AtomicReference<HttpURLConnection?>? = null,
    ): PostResponse {
        val expectedLength = file.length()
        val conn =
            (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = TRANSFER_READ_TIMEOUT_MS
                setFixedLengthStreamingMode(expectedLength)
                setRequestProperty("Content-Type", "application/octet-stream")
                setRequestProperty("User-Agent", "Amphora-SDK/1")
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
        activeConnection?.set(conn)
        return try {
            if (isCancelled()) throw InterruptedIOException("upload cancelled")
            val buf = ByteArray(32 * 1024)
            var remaining = expectedLength
            file.inputStream().use { input ->
                conn.outputStream.use { out ->
                    while (remaining > 0L) {
                        if (isCancelled()) throw InterruptedIOException("upload cancelled")
                        val toRead = minOf(buf.size.toLong(), remaining).toInt()
                        val n = input.read(buf, 0, toRead)
                        if (n <= 0) throw InterruptedIOException("file truncated during upload")
                        out.write(buf, 0, n)
                        remaining -= n
                    }
                }
            }
            if (isCancelled()) throw InterruptedIOException("upload cancelled")
            val code = conn.responseCode
            val serverDateMs = conn.date.takeIf { it > 0L }
            PostResponse(code, serverDateMs)
        } finally {
            activeConnection?.compareAndSet(conn, null)
            conn.disconnect()
        }
    }

    private fun sha256File(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(32 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun hexBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun readTrimmed(file: File): String? =
        if (file.isFile) runCatching { file.readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() } else null

    /** An ISO-8601 timestamp with an offset (`2026-12-05T08:00:00.000Z`, `...+00:00`), or null when it does not parse. */
    private fun parseInstant(text: String): Instant? =
        runCatching { OffsetDateTime.parse(text).toInstant() }.getOrNull()

    private fun readLong(file: File): Long? = readTrimmed(file)?.toLongOrNull()

    private fun writeTextQuietly(file: File, text: String) {
        runCatching { writeTextAtomically(file, text) }
            .onFailure { AmphoraLog.w("shader-cache-sync: cannot write ${file.path}", it) }
    }

    /** Appends only while the directory exists, so a game removed mid-upload is not recreated. */
    private fun appendLineQuietly(file: File, line: String) {
        if (file.parentFile?.isDirectory != true) return
        runCatching { file.appendText("$line\n") }
    }
}
