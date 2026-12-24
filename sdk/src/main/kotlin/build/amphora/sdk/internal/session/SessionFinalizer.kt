package build.amphora.sdk.internal.session

import build.amphora.sdk.internal.engine.VulkanDriverRouter
import build.amphora.sdk.library.GameLibrary
import build.amphora.sdk.session.EndedSession
import build.amphora.sdk.session.SessionProblem
import java.io.File

/**
 * Finalizes a session whose process is gone: appends the end marker and the
 * session's last pacing line to its log, sweeps leftover Wine processes after a
 * drain grace period, detects a deterministic [SessionProblem], credits play
 * time (unless the run was auxiliary), records how long the boot took for
 * launch estimates ([LaunchHistory]), and starts the post-session shader-cache
 * upload ([ShaderCacheCoordinator.uploadAfterSession]). Returns the [EndedSession] for the
 * caller to publish; deleting the session record and removing the recents task
 * stay with the controller.
 */
internal class SessionFinalizer(
    private val library: GameLibrary,
    private val finalizeDrainMs: Long,
    private val sweepProcesses: suspend (Long, ((String) -> Unit)?) -> Unit,
    private val detectProblem: (Int, File, ((String) -> Unit)?) -> SessionProblem?,
    private val shaders: ShaderCacheCoordinator,
    private val history: LaunchHistory? = null,
) {
    suspend fun finalize(record: SessionRecord): EndedSession {
        val spec = record.spec
        val logFile = File(spec.logFile)
        val seconds = ((record.lastSeen - record.startedAt) / 1000).coerceAtLeast(0)
        val sessionLog = SessionLog(logFile)
        sessionLog.line("session ended after ${seconds}s (pid ${record.pid} gone)")
        record.pacing?.let(sessionLog::line)
        record.diagnostics.forEach(sessionLog::line)
        sessionLog.line("presents total=${record.presents}")
        // Allow normal wineserver registry flush to finish, then sweep any hung children or zombie ghosts.
        sweepProcesses(finalizeDrainMs, sessionLog::line)
        val selectedPanvk =
            spec.env["WINE_ANDROID_VULKAN_HAL"]?.takeIf { VulkanDriverRouter.isPanvkHal(it) }
        if (selectedPanvk != null) {
            val loadObserved =
                runCatching {
                    logFile.useLines { lines ->
                        lines.any { it.contains("vulkan-driver-load: backend=panvk status=loaded") }
                    }
                }.getOrDefault(false)
            if (!loadObserved) {
                sessionLog.line(
                    "vulkan-driver-load: backend=panvk status=not-observed " +
                        "(no live-process map confirmed the selected HAL before session end)",
                )
            }
        }
        val problem = detectProblem(record.pid, logFile, sessionLog::line)
        val ended =
            EndedSession(
                id = spec.id,
                title = spec.title,
                gameId = spec.gameId,
                startedAt = record.startedAt,
                endedAt = record.lastSeen,
                reachedDesktop = record.desktop != null,
                logFile = logFile,
                problem = problem,
                executableOverride = spec.executableOverride,
                auxiliary = spec.auxiliary,
            )
        // Installers and config tools boot unlike the game: only play runs teach the estimate.
        if (spec.gameId != null && !spec.auxiliary && record.bootMs > 0L) {
            history?.record(LaunchHistory.Phase.Boot, record.bootMs, spec.gameId)
        }
        if (spec.gameId != null && ended.reachedDesktop) {
            // Config tools and installers are not play: no play time, no last-played bump.
            if (!spec.auxiliary) library.recordPlay(spec.gameId, ended.startedAt, ended.seconds)
            shaders.uploadAfterSession(
                gameId = spec.gameId,
                logFile = logFile,
                isWrapper = VulkanDriverRouter.isWrapperHal(spec.env["WINE_ANDROID_VULKAN_HAL"]),
                isPanvk = VulkanDriverRouter.isPanvkHal(spec.env["WINE_ANDROID_VULKAN_HAL"]),
                log = sessionLog::line,
            )
        }
        return ended
    }
}
