package build.amphora.sdk.internal.session

import android.content.Context
import build.amphora.sdk.R
import build.amphora.sdk.container.PrefixStore
import build.amphora.sdk.engine.InstalledRuntime
import build.amphora.sdk.internal.AmphoraPaths
import build.amphora.sdk.internal.container.PrepareStep
import build.amphora.sdk.internal.container.WineRegistry
import build.amphora.sdk.internal.engine.hasNativePrefixDll
import build.amphora.sdk.internal.sdkString
import build.amphora.sdk.internal.settings.GameFixActions
import build.amphora.sdk.library.Game
import build.amphora.sdk.logs.LogStore
import build.amphora.sdk.session.LaunchExtras
import build.amphora.sdk.session.LaunchStep
import build.amphora.sdk.session.LaunchTarget
import java.io.File
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * The pre-launch pipeline, from [LaunchTarget] to the final [SessionSpec] the
 * session process is started with: resolves the installed runtime and plans the
 * session, gets the prefix ready (the first launch on a runtime builds the
 * template here), stops uploads of the game's recordings, syncs the cloud shader
 * pool and replays Fossilize recordings into the Mesa cache ([ShaderCacheCoordinator]), and writes the session files and log header.
 *
 * [onStep] reports the same user-visible [LaunchStep]s the host shows while a
 * launch is being prepared. Shader sync and replay never fail the launch: their
 * outcomes are only logged to the session log, in a fixed format that on-device
 * tooling parses.
 */
internal class SessionPreparer(
    private val context: Context?,
    private val paths: AmphoraPaths,
    private val planner: SessionPlanner,
    private val prefixes: PrefixStore,
    private val logs: LogStore,
    private val io: CoroutineContext,
    private val installedRuntime: () -> InstalledRuntime?,
    private val shaders: ShaderCacheCoordinator,
) {
    /**
     * Gets the runtime, the prefix and the session's files ready and returns
     * the plan with its final spec. Throws [IOException] when the runtime was
     * removed after [SessionController.launch]'s early check.
     */
    suspend fun prepare(
        target: LaunchTarget,
        extras: LaunchExtras = LaunchExtras.Empty,
        onStep: (LaunchStep) -> Unit = {},
    ): Plan {
        val prepStartNs = System.nanoTime()
        val installed =
            installedRuntime()
                ?: throw IOException(context.sdkString(R.string.amphora_err_runtime_removed, "Runtime was removed"))
        SessionPerformance.setLoadingHint(context, loading = true)
        val plan = planner.plan(target, installed, extras = extras)
        val selectedRuntime = plan.runtime ?: installed
        val spec = plan.spec
        val game = (target as? LaunchTarget.Play)?.game
        val prefixGame = game ?: (target as? LaunchTarget.Tool)?.game
        val prefixId = prefixGame?.prefixId ?: Game.DEFAULT_PREFIX
        logs.prune(LogStore.KEEP - 1)
        val prefixStartNs = System.nanoTime()
        prefixes.prepare(
            id = prefixId,
            runtime = selectedRuntime,
            drives = plan.drives,
            windowsVersion = plan.config.windowsVersion,
            useWineMono = selectedRuntime.dir == installed.dir,
        ) {
            onStep(
                when (it) {
                    PrepareStep.Template -> LaunchStep.Template
                    PrepareStep.Prefix -> LaunchStep.Prefix
                    PrepareStep.Mono -> LaunchStep.Mono
                },
            )
        }
        val prefixMs = ((System.nanoTime() - prefixStartNs) / 1_000_000L).coerceAtLeast(0L)
        val (finalSpec, finalWarnings) =
            withContext(io) {
                paths.home.mkdirs()
                paths.tmp.mkdirs()
                paths.sessions.mkdirs()
                planner.prepareCacheDir(plan, prefixId)
                val shaderPrep =
                    game?.let {
                        shaders.beforeLaunch(plan, selectedRuntime, it) { onStep(LaunchStep.Shaders) }
                    }
                ensureActive()
                val prepMs = ((System.nanoTime() - prepStartNs) / 1_000_000L).coerceAtLeast(0L)
                val prepTimings =
                    PrepTimings(
                        prepMs = prepMs,
                        prefixMs = prefixMs,
                        shaderSyncMs = shaderPrep?.sync?.durationMs ?: 0L,
                        fossilizeMs = shaderPrep?.replay?.durationMs ?: 0L,
                    )
                val baseSpec = (shaderPrep?.spec ?: spec).copy(prepTimings = prepTimings)
                val finalSpec = ensurePostPrepareDllOverrides(baseSpec)
                val regWarnings = WineRegistry.applyLaunchEntries(File(finalSpec.prefixDir), plan.registryEntries)
                val (iniApplied, iniWarnings) =
                    if (game != null && plan.iniPatches.isNotEmpty()) {
                        GameFixActions.applyIniPatches(game.exeDirectory, File(finalSpec.prefixDir), plan.iniPatches)
                    } else {
                        0 to emptyList()
                    }
                val allWarnings = plan.warnings + regWarnings + iniWarnings
                SessionNetwork.writeSnapshot(context, SessionNetwork.resolvFile(File(finalSpec.prefixDir)))
                planner.cleanStaleDxvkConfig(plan)
                val log = SessionLog(File(finalSpec.logFile))
                log.start()
                log.header(finalSpec, plan.config, allWarnings, plan.redactedEnvKeys)
                if (plan.appliedFixNotes.isNotEmpty() || iniApplied > 0) {
                    val parts = buildList {
                        addAll(plan.appliedFixNotes)
                        if (iniApplied > 0) add("iniPatches=$iniApplied")
                    }
                    log.line("fix-actions: ${parts.joinToString(", ")}")
                }
                if (game != null) {
                    log.line(SessionDiagnostics.measureCacheSummary(plan.cacheDir, game.exeDirectory).toLogLine())
                }
                shaderPrep?.sync?.let { s ->
                    log.line(
                        "shader-cache sync: mode=${plan.config.shaderCloud} bucket=${s.bucket.ifEmpty { "-" }} " +
                            "status=${s.status} bytes=${s.bytes} sha=${s.sha256.take(12).ifEmpty { "-" }} " +
                            "${s.durationMs}ms",
                    )
                }
                shaderPrep?.replay?.let { r ->
                    if (r.ran) {
                        log.line(
                            "fossilize-replay: files=${r.replayedFiles} exit=${r.exitCode} " +
                                "progress=${r.completed}/${r.total} ${r.durationMs}ms",
                        )
                    } else {
                        log.line("fossilize-replay: skipped (${r.reason})")
                    }
                }
                finalSpec to allWarnings
            }
        return plan.copy(spec = finalSpec, warnings = finalWarnings)
    }

    /** Re-checks prefix-installed native DLL overrides after [PrefixStore.prepare] may have rebuilt the prefix. */
    private fun ensurePostPrepareDllOverrides(spec: SessionSpec): SessionSpec {
        val prefixDir = File(spec.prefixDir)
        if (!hasNativePrefixDll(prefixDir, "d3dcompiler_47.dll")) return spec
        val existing = spec.env["WINEDLLOVERRIDES"].orEmpty()
        if (existing.split(';').any { it.substringBefore('=').equals("d3dcompiler_47", ignoreCase = true) }) {
            return spec
        }
        val merged = if (existing.isEmpty()) "d3dcompiler_47=n,b" else "$existing;d3dcompiler_47=n,b"
        return spec.copy(env = spec.env + ("WINEDLLOVERRIDES" to merged))
    }
}
