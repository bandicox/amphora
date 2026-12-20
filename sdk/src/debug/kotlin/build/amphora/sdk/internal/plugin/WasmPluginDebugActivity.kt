package build.amphora.sdk.internal.plugin

import android.app.Activity
import android.os.Bundle
import android.util.Log
import build.amphora.core.CancelToken
import build.amphora.core.PluginSessionConfig
import build.amphora.core.TransferLimits
import build.amphora.core.TransferObserver
import build.amphora.core.TransferProgress
import build.amphora.core.TransferSource
import build.amphora.core.WasmInstallRequest
import build.amphora.core.WasmPluginRuntime
import build.amphora.core.replayPluginTranscript
import build.amphora.sdk.internal.engine.OkHttpByteFetcher
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Debug-only headless entry point for exercising `WasmPluginRuntime`, `OkHttpByteFetcher`,
 * `OkHttpPluginHttpClient`, and `AndroidKeystorePluginVault` on a real Android device via `adb`
 * (including `am force-stop` crash-recovery loops) without wiring any production App UI.
 *
 * Lives under `sdk/src/debug/` so it is never compiled into release APKs or `:sdk`'s release ABI.
 */
internal class WasmPluginDebugActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mode = intent.getStringExtra(EXTRA_MODE)?.trim().orEmpty().ifEmpty { "selftest" }
        val dataDir =
            intent.getStringExtra(EXTRA_DATA_DIR)?.takeIf { it.isNotBlank() }?.let(::File)
                ?: File(filesDir, "wasm-plugin-debug")
        val resultFile =
            intent.getStringExtra(EXTRA_RESULT_PATH)?.takeIf { it.isNotBlank() }?.let(::File)
                ?: File(dataDir, "last-result.json")
        val allowLoopback = intent.getBooleanExtra(EXTRA_ALLOW_LOOPBACK, false)
        val extras = intent.extras

        EXECUTOR.execute {
            val outcome =
                runCatching {
                    dataDir.mkdirs()
                    val runtime = WasmPluginRuntime(dataDir.path, allowLoopbackTest = allowLoopback)
                    val vault = AndroidKeystorePluginVault(File(dataDir, "vault"))
                    when (mode) {
                        "selftest" -> runSelfTest(runtime, vault)
                        "install_package" -> runInstallPackage(runtime, extras)
                        "list_installed" -> {
                            val list = runtime.listInstalled()
                            DebugResult(
                                ok = true,
                                mode = mode,
                                detail = list.joinToString(",") { "${it.pluginId}@${it.version}" },
                                count = list.size,
                            )
                        }
                        "pending_ops" -> {
                            val ops = runtime.pendingOps()
                            DebugResult(
                                ok = true,
                                mode = mode,
                                detail = ops.joinToString(",") { "${it.opId}:${it.state}" },
                                count = ops.size,
                            )
                        }
                        "list_games" -> runCatalogQuery(runtime, vault, mode, extras)
                        "search_games" -> runCatalogQuery(runtime, vault, mode, extras)
                        "feed_games" -> runCatalogQuery(runtime, vault, mode, extras)
                        "get_game" -> runGetGame(runtime, vault, extras)
                        "install_game" -> runInstallGame(runtime, vault, dataDir, extras)
                        "replay" -> runReplay(extras)
                        else -> DebugResult(ok = false, mode = mode, error = "unknown mode '$mode'")
                    }
                }.getOrElse { err ->
                    Log.e(TAG, "mode=$mode failed", err)
                    DebugResult(ok = false, mode = mode, error = "${err.javaClass.simpleName}: ${err.message}")
                }

            runCatching {
                resultFile.parentFile?.mkdirs()
                val tmp = File(resultFile.parentFile, ".${resultFile.name}.tmp")
                tmp.writeText(JSON.encodeToString(outcome))
                if (!tmp.renameTo(resultFile)) {
                    resultFile.writeText(JSON.encodeToString(outcome))
                    tmp.delete()
                }
            }
            Log.i(TAG, "DONE mode=${outcome.mode} ok=${outcome.ok} detail=${outcome.detail} error=${outcome.error}")
            runOnUiThread { finish() }
        }
    }

    private fun runSelfTest(runtime: WasmPluginRuntime, vault: AndroidKeystorePluginVault): DebugResult {
        val probeScope = "debug.selftest:0000"
        val probeSlot = "probe"
        val probeVal = "ok-${System.currentTimeMillis()}"
        vault.setSecret(probeScope, probeSlot, probeVal)
        val readBack = vault.getSecret(probeScope, probeSlot)
        vault.deleteSecret(probeScope, probeSlot)
        check(readBack == probeVal) { "AndroidKeystorePluginVault roundtrip mismatch" }
        val installedCount = runtime.listInstalled().size
        return DebugResult(
            ok = true,
            mode = "selftest",
            detail = "keystore_ok=true installed=$installedCount",
            count = installedCount,
        )
    }

    private fun runInstallPackage(runtime: WasmPluginRuntime, extras: Bundle?): DebugResult {
        val args = requireNotNull(extras) { "missing intent extras" }
        val manifestPath = requireNotNull(args.getString(EXTRA_MANIFEST_PATH)) { "missing manifest_path" }
        val signaturePath = requireNotNull(args.getString(EXTRA_SIGNATURE_PATH)) { "missing signature_path" }
        val wasmPath = requireNotNull(args.getString(EXTRA_WASM_PATH)) { "missing wasm_path" }
        val trustedKey = args.getString(EXTRA_TRUSTED_KEY)?.trim().orEmpty()
        val summary =
            runtime.installPackage(
                manifestJson = File(manifestPath).readText(),
                signatureHex = File(signaturePath).readText().trim(),
                wasmBytes = File(wasmPath).readBytes(),
                trustedPublicKeysHex = if (trustedKey.isEmpty()) emptyList() else listOf(trustedKey),
            )
        return DebugResult(
            ok = true,
            mode = "install_package",
            detail = "${summary.pluginId}@${summary.version}",
            count = 1,
        )
    }

    private fun runCatalogQuery(
        runtime: WasmPluginRuntime,
        vault: AndroidKeystorePluginVault,
        mode: String,
        extras: Bundle?,
    ): DebugResult {
        val args = requireNotNull(extras) { "missing intent extras" }
        val pluginId = requireNotNull(args.getString(EXTRA_PLUGIN_ID)) { "missing plugin_id" }
        val locale = args.getString(EXTRA_LOCALE)?.takeIf { it.isNotBlank() } ?: "en-US"
        val apiBaseOverride = args.getString(EXTRA_API_BASE_OVERRIDE)?.takeIf { it.isNotBlank() }
        val pageSize = args.getInt(EXTRA_PAGE_SIZE, 20).coerceIn(1, 50).toUInt()
        val pageToken = args.getString(EXTRA_PAGE_TOKEN)?.takeIf { it.isNotBlank() }
        val http = OkHttpPluginHttpClient()
        val fetcher = OkHttpByteFetcher("AmphoraDebugRunner/0.3")
        val session =
            runtime.openSession(
                config =
                PluginSessionConfig(
                    pluginId = pluginId,
                    locale = locale,
                    apiBaseOverride = apiBaseOverride,
                    recordTranscript = false,
                ),
                http = http,
                vault = vault,
                fetcher = fetcher,
                workRunner = JvmPluginWorkRunner(),
            )
        val t0 = System.nanoTime()
        val page =
            when (mode) {
                "list_games" -> session.listGames(pageToken, pageSize, CancelToken())
                "search_games" -> {
                    val query = requireNotNull(args.getString(EXTRA_QUERY)) { "missing query" }
                    session.searchGames(query, pageToken, pageSize, CancelToken())
                }
                "feed_games" -> {
                    val feedId = requireNotNull(args.getString(EXTRA_FEED_ID)) { "missing feed_id" }
                    session.listFeedGames(feedId, pageToken, pageSize, CancelToken())
                }
                else -> error("unexpected catalog mode $mode")
            }
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        val stats = session.stats()
        val sample = page.games.take(5).joinToString(",") { "${it.sourceGameId}:${it.title}" }
        return DebugResult(
            ok = true,
            mode = mode,
            detail = "elapsed_ms=$elapsedMs calls=${stats.calls} fuel=${stats.totalFuelUsed} " +
                "next=${page.nextPageToken ?: "-"} sample=[$sample]",
            count = page.games.size,
        )
    }

    private fun runGetGame(
        runtime: WasmPluginRuntime,
        vault: AndroidKeystorePluginVault,
        extras: Bundle?,
    ): DebugResult {
        val args = requireNotNull(extras) { "missing intent extras" }
        val pluginId = requireNotNull(args.getString(EXTRA_PLUGIN_ID)) { "missing plugin_id" }
        val gameId = requireNotNull(args.getString(EXTRA_GAME_ID)) { "missing game_id" }
        val locale = args.getString(EXTRA_LOCALE)?.takeIf { it.isNotBlank() } ?: "en-US"
        val apiBaseOverride = args.getString(EXTRA_API_BASE_OVERRIDE)?.takeIf { it.isNotBlank() }
        val http = OkHttpPluginHttpClient()
        val fetcher = OkHttpByteFetcher("AmphoraDebugRunner/0.3")
        val session =
            runtime.openSession(
                config =
                PluginSessionConfig(
                    pluginId = pluginId,
                    locale = locale,
                    apiBaseOverride = apiBaseOverride,
                    recordTranscript = false,
                ),
                http = http,
                vault = vault,
                fetcher = fetcher,
                workRunner = JvmPluginWorkRunner(),
            )
        val t0 = System.nanoTime()
        val game = session.getGame(gameId, CancelToken())
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        val stats = session.stats()
        return if (game == null) {
            DebugResult(
                ok = true,
                mode = "get_game",
                detail = "found=false elapsed_ms=$elapsedMs calls=${stats.calls} fuel=${stats.totalFuelUsed}",
                count = 0,
            )
        } else {
            DebugResult(
                ok = true,
                mode = "get_game",
                detail = "found=true id=${game.sourceGameId} title=${game.title} size=${game.sizeBytes} " +
                    "variants=${game.variants.size} unsupported=${game.unsupportedReason ?: "-"} " +
                    "elapsed_ms=$elapsedMs calls=${stats.calls} fuel=${stats.totalFuelUsed}",
                count = game.variants.size,
            )
        }
    }

    private fun runInstallGame(
        runtime: WasmPluginRuntime,
        vault: AndroidKeystorePluginVault,
        dataDir: File,
        extras: Bundle?,
    ): DebugResult {
        val args = requireNotNull(extras) { "missing intent extras" }
        val pluginId = requireNotNull(args.getString(EXTRA_PLUGIN_ID)) { "missing plugin_id" }
        val gameId = requireNotNull(args.getString(EXTRA_GAME_ID)) { "missing game_id" }
        val variantId = args.getString(EXTRA_VARIANT_ID).orEmpty()
        val opId = args.getString(EXTRA_OP_ID)?.takeIf { it.isNotBlank() }
        val locale = args.getString(EXTRA_LOCALE)?.takeIf { it.isNotBlank() } ?: "en-US"
        val gameDir =
            args.getString(EXTRA_GAME_DIR)?.takeIf { it.isNotBlank() }
                ?: File(dataDir, "games/$gameId").path
        val partDir =
            args.getString(EXTRA_PART_DIR)?.takeIf { it.isNotBlank() }
                ?: File(dataDir, "parts").path
        val apiBaseOverride = args.getString(EXTRA_API_BASE_OVERRIDE)?.takeIf { it.isNotBlank() }
        val concurrency = args.getInt(EXTRA_CONCURRENCY, 10).coerceIn(1, 24).toUInt()
        val maxAttempts = args.getInt(EXTRA_MAX_ATTEMPTS, 8).coerceIn(1, 16).toUInt()
        val recordTranscriptPath = args.getString(EXTRA_RECORD_TRANSCRIPT_PATH)?.takeIf { it.isNotBlank() }

        val http = OkHttpPluginHttpClient()
        val fetcher = OkHttpByteFetcher("AmphoraDebugRunner/0.3")
        val session =
            runtime.openSession(
                config =
                PluginSessionConfig(
                    pluginId = pluginId,
                    locale = locale,
                    apiBaseOverride = apiBaseOverride,
                    recordTranscript = recordTranscriptPath != null,
                ),
                http = http,
                vault = vault,
                fetcher = fetcher,
                workRunner = JvmPluginWorkRunner(),
            )
        val t0 = System.nanoTime()
        val lastLogNs = AtomicLong(t0)
        val observer =
            object : TransferObserver {
                override fun onProgress(progress: TransferProgress) {
                    val now = System.nanoTime()
                    val prev = lastLogNs.get()
                    if (now - prev >= 1_000_000_000L && lastLogNs.compareAndSet(prev, now)) {
                        val elapsedSec = ((now - t0) / 1e9).coerceAtLeast(0.001)
                        val mib = progress.bytesDone.toDouble() / (1024.0 * 1024.0)
                        Log.i(
                            TAG,
                            "PROGRESS phase=${progress.phase} " +
                                "done=${progress.bytesDone}/${progress.bytesTotal} " +
                                "files=${progress.filesDone}/${progress.filesTotal} " +
                                "avg_mib_s=${"%.2f".format(mib / elapsedSec)} " +
                                "jna_writes=${fetcher.jnaWriteCount.get()}",
                        )
                    }
                }

                override fun onSourceAuthExpired(sourceId: String): TransferSource? = null
            }
        val outcome =
            try {
                session.installGame(
                    req =
                    WasmInstallRequest(
                        opId = opId,
                        sourceGameId = gameId,
                        variantId = variantId,
                        gameDir = gameDir,
                        partDir = partDir,
                        installedToken = null,
                        verify = false,
                        allowMetered = true,
                        limits =
                        TransferLimits(
                            maxConcurrency = concurrency,
                            maxAttempts = maxAttempts,
                            baseBackoffMs = 400uL,
                            maxBackoffMs = 8_000uL,
                            maxBytesPerSec = 0uL,
                            minFreeBytes = 0uL,
                            availableBytes = null,
                        ),
                    ),
                    observer = observer,
                    cancel = CancelToken(),
                )
            } finally {
                if (recordTranscriptPath != null) {
                    runCatching {
                        val outFile = File(recordTranscriptPath)
                        outFile.parentFile?.mkdirs()
                        outFile.writeText(session.exportTranscriptJson())
                    }
                }
            }
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        val stats = session.stats()
        return DebugResult(
            ok = true,
            mode = "install_game",
            detail = "op=${outcome.opId} build=${outcome.buildToken} bytes=${outcome.sizeBytes} " +
                "elapsed_ms=$elapsedMs calls=${stats.calls} fuel=${stats.totalFuelUsed} " +
                "jna_writes=${fetcher.jnaWriteCount.get()}",
            count = outcome.launchTargets.size,
        )
    }

    private fun runReplay(extras: Bundle?): DebugResult {
        val args = requireNotNull(extras) { "missing intent extras" }
        val wasmPath = requireNotNull(args.getString(EXTRA_WASM_PATH)) { "missing wasm_path" }
        val transcriptPath = requireNotNull(args.getString(EXTRA_TRANSCRIPT_PATH)) { "missing transcript_path" }
        val report =
            replayPluginTranscript(
                wasmBytes = File(wasmPath).readBytes(),
                transcriptJson = File(transcriptPath).readText(),
                maxMemoryBytes = 0u,
                maxFuelPerCall = 0uL,
            )
        return DebugResult(
            ok = true,
            mode = "replay",
            detail = "turns=${report.turns} fuel=${report.totalFuelUsed} elapsed_ms=${report.elapsedMs}",
            count = report.turns.toInt(),
        )
    }

    @Serializable
    private data class DebugResult(
        val ok: Boolean,
        val mode: String,
        val detail: String = "",
        val count: Int = 0,
        val error: String? = null,
    )

    private companion object {
        const val TAG = "AmphoraPluginDebug"
        const val EXTRA_MODE = "mode"
        const val EXTRA_DATA_DIR = "data_dir"
        const val EXTRA_RESULT_PATH = "result_path"
        const val EXTRA_ALLOW_LOOPBACK = "allow_loopback"
        const val EXTRA_MANIFEST_PATH = "manifest_path"
        const val EXTRA_SIGNATURE_PATH = "signature_path"
        const val EXTRA_WASM_PATH = "wasm_path"
        const val EXTRA_TRANSCRIPT_PATH = "transcript_path"
        const val EXTRA_RECORD_TRANSCRIPT_PATH = "record_transcript_path"
        const val EXTRA_TRUSTED_KEY = "trusted_key"
        const val EXTRA_PLUGIN_ID = "plugin_id"
        const val EXTRA_GAME_ID = "game_id"
        const val EXTRA_VARIANT_ID = "variant_id"
        const val EXTRA_OP_ID = "op_id"
        const val EXTRA_GAME_DIR = "game_dir"
        const val EXTRA_PART_DIR = "part_dir"
        const val EXTRA_API_BASE_OVERRIDE = "api_base_override"
        const val EXTRA_CONCURRENCY = "concurrency"
        const val EXTRA_MAX_ATTEMPTS = "max_attempts"
        const val EXTRA_LOCALE = "locale"
        const val EXTRA_QUERY = "query"
        const val EXTRA_FEED_ID = "feed_id"
        const val EXTRA_PAGE_TOKEN = "page_token"
        const val EXTRA_PAGE_SIZE = "page_size"

        val JSON = Json { prettyPrint = true }
        val EXECUTOR =
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "amphora-plugin-debug").apply { isDaemon = true }
            }
    }
}
