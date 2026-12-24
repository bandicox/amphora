package build.amphora.sdk.internal.session

import android.content.Context
import build.amphora.sdk.engine.InstalledRuntime
import build.amphora.sdk.internal.AmphoraLog
import build.amphora.sdk.internal.AmphoraPaths
import build.amphora.sdk.library.Game
import build.amphora.sdk.library.GameLibrary
import java.io.File
import java.net.HttpURLConnection
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Owns a game's shader cache around its sessions. Before a launch it stops any
 * upload of the game's recordings (Wine is about to write to them again), syncs
 * the signed cloud pool and replays it; after a session it uploads the new
 * recordings in the background, through [ShaderUploadJobService] when it can
 * and inline otherwise.
 *
 * Inline uploads are tracked per game so [cancelUploads] can stop and join
 * them: a relaunch never overlaps an upload, and removing a game never races
 * one that would recreate its cache directory. They never fail anything:
 * errors are logged and dropped.
 */
internal class ShaderCacheCoordinator(
    private val paths: AmphoraPaths,
    private val library: GameLibrary,
    private val scope: CoroutineScope,
    private val io: CoroutineContext,
    private val baseUrl: String?,
    private val installedRuntime: () -> InstalledRuntime?,
    private val selectedRuntimeForGame: (String) -> InstalledRuntime? = { null },
    private val shaderCloudMode: suspend (Game) -> String,
    private val backend: Backend,
) {
    /** The blocking shader-cache operations: network, Fossilize and JobScheduler. */
    interface Backend {
        fun sync(
            baseUrl: String?,
            mode: String,
            runtime: InstalledRuntime,
            game: Game,
            cacheDir: File,
            sessionEnv: Map<String, String>,
            onStart: () -> Unit,
            isCancelled: () -> Boolean,
            activeConnection: AtomicReference<HttpURLConnection?>? = null,
        ): ShaderCacheSync.SyncOutcome

        fun replay(
            runtime: InstalledRuntime,
            cacheDir: File,
            sessionEnv: Map<String, String>,
            onStart: () -> Unit,
            isCancelled: () -> Boolean = { false },
        ): FossilizeReplayer.ReplayOutcome

        fun inspectUpload(
            baseUrl: String,
            mode: String,
            runtime: InstalledRuntime,
            game: Game,
            cacheDir: File,
            logFilePath: String,
            isWrapper: Boolean = false,
            isPanvk: Boolean = false,
        ): ShaderCacheSync.PendingUpload

        fun scheduleUpload(request: ShaderCacheSync.UploadRequest, estimatedBytes: Long): Boolean

        fun upload(
            request: ShaderCacheSync.UploadRequest,
            isCancelled: () -> Boolean,
            activeConnection: AtomicReference<HttpURLConnection?>,
        ): ShaderCacheSync.UploadOutcome

        fun cancelScheduledUpload(gameId: String)
    }

    /** [ShaderCacheSync], [FossilizeReplayer] and [ShaderUploadJobService]. */
    class DefaultBackend(private val context: Context?) : Backend {
        override fun sync(
            baseUrl: String?,
            mode: String,
            runtime: InstalledRuntime,
            game: Game,
            cacheDir: File,
            sessionEnv: Map<String, String>,
            onStart: () -> Unit,
            isCancelled: () -> Boolean,
            activeConnection: AtomicReference<HttpURLConnection?>?,
        ) = ShaderCacheSync.syncBeforeLaunch(
            baseUrl = baseUrl,
            mode = mode,
            runtime = runtime,
            game = game,
            cacheDir = cacheDir,
            sessionEnv = sessionEnv,
            onStart = onStart,
            isMetered = { ShaderCacheSync.isMeteredNetwork(context) },
            isCancelled = isCancelled,
            activeConnection = activeConnection,
        )

        override fun replay(
            runtime: InstalledRuntime,
            cacheDir: File,
            sessionEnv: Map<String, String>,
            onStart: () -> Unit,
            isCancelled: () -> Boolean,
        ) = FossilizeReplayer.prepareIfNeeded(
            runtime = runtime,
            cacheDir = cacheDir,
            sessionEnv = sessionEnv,
            onStart = onStart,
            isCancelled = isCancelled,
        )

        override fun inspectUpload(
            baseUrl: String,
            mode: String,
            runtime: InstalledRuntime,
            game: Game,
            cacheDir: File,
            logFilePath: String,
            isWrapper: Boolean,
            isPanvk: Boolean,
        ) = ShaderCacheSync.inspectPendingUpload(
            baseUrl = baseUrl,
            mode = mode,
            runtime = runtime,
            game = game,
            cacheDir = cacheDir,
            logFilePath = logFilePath,
            isWrapper = isWrapper,
            isPanvk = isPanvk,
        )

        override fun scheduleUpload(request: ShaderCacheSync.UploadRequest, estimatedBytes: Long) =
            context != null && ShaderUploadJobService.schedule(context, request, estimatedBytes)

        override fun upload(
            request: ShaderCacheSync.UploadRequest,
            isCancelled: () -> Boolean,
            activeConnection: AtomicReference<HttpURLConnection?>,
        ) = ShaderCacheSync.uploadDelta(
            request = request,
            context = context,
            isCancelled = isCancelled,
            activeConnection = activeConnection,
        )

        override fun cancelScheduledUpload(gameId: String) {
            context?.let { ShaderUploadJobService.cancel(it, gameId) }
        }
    }

    /** The launch spec with the read-only pool exported, and the outcomes for the session log. */
    class Prepared(
        val spec: SessionSpec,
        val sync: ShaderCacheSync.SyncOutcome,
        val replay: FossilizeReplayer.ReplayOutcome,
    )

    private class Upload(val job: Job, val connection: AtomicReference<HttpURLConnection?>)

    private val uploads = ConcurrentHashMap<String, Upload>()

    /**
     * Stops the game's uploads, then syncs and replays its pool for [plan].
     * Blocking; throws [CancellationException] instead of replaying when the
     * launch was cancelled during the sync.
     */
    suspend fun beforeLaunch(plan: Plan, runtime: InstalledRuntime, game: Game, onStart: () -> Unit): Prepared {
        cancelUploads(game.id)
        val context = currentCoroutineContext()
        val activeConn = AtomicReference<HttpURLConnection?>(null)
        val abort =
            context[Job]?.invokeOnCompletion { cause ->
                if (cause != null) {
                    activeConn.getAndSet(null)?.let(::disconnectAsync)
                }
            }
        val sync =
            try {
                backend.sync(
                    baseUrl = baseUrl,
                    mode = plan.config.shaderCloud,
                    runtime = runtime,
                    game = game,
                    cacheDir = plan.cacheDir,
                    sessionEnv = plan.spec.env,
                    onStart = onStart,
                    isCancelled = { !context.isActive },
                    activeConnection = activeConn,
                )
            } finally {
                abort?.dispose()
            }
        context.ensureActive()
        val readOnly = FossilizeReplayer.readOnlyPoolPaths(plan.cacheDir)
        val spec =
            if (!plan.spec.env.containsKey("FOSSILIZE_DUMP_PATH")) {
                plan.spec
            } else if (readOnly.isNotEmpty()) {
                plan.spec.copy(env = plan.spec.env + ("FOSSILIZE_DUMP_PATH_READ_ONLY" to readOnly.joinToString(":")))
            } else {
                plan.spec.copy(env = plan.spec.env - "FOSSILIZE_DUMP_PATH_READ_ONLY")
            }
        val replay = backend.replay(runtime, plan.cacheDir, spec.env, onStart) { !context.isActive }
        context.ensureActive()
        return Prepared(spec, sync, replay)
    }

    /**
     * Starts uploading what the game's ended session recorded, if a cloud is
     * configured; returns at once. Summary lines go to [log] while [logFile]
     * still exists.
     */
    fun uploadAfterSession(
        gameId: String,
        logFile: File,
        isWrapper: Boolean = false,
        isPanvk: Boolean = false,
        log: (String) -> Unit,
    ) {
        val base = baseUrl?.takeIf { it.isNotBlank() } ?: return
        val runtime = selectedRuntimeForGame(gameId) ?: installedRuntime() ?: return
        val connection = AtomicReference<HttpURLConnection?>(null)
        val job =
            scope.launch(io, start = CoroutineStart.LAZY) {
                try {
                    // The upload may outlive the log file: pruning must not be undone by a late line.
                    upload(
                        gameId,
                        base,
                        runtime,
                        logFile.path,
                        isWrapper,
                        isPanvk,
                        connection,
                    ) {
                        if (logFile.isFile) log(it)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    AmphoraLog.w("shader-cache upload for $gameId failed", t)
                }
            }
        val upload = Upload(job, connection)
        uploads.put(gameId, upload)?.let { previous ->
            previous.job.cancel()
            previous.connection.getAndSet(null)?.let(::disconnectAsync)
        }
        job.invokeOnCompletion { uploads.remove(gameId, upload) }
        job.start()
    }

    private fun disconnectAsync(conn: HttpURLConnection) {
        val dispatcher = (io[ContinuationInterceptor] as? CoroutineDispatcher) ?: Dispatchers.IO
        dispatcher.dispatch(EmptyCoroutineContext) {
            runCatching { conn.disconnect() }
        }
    }

    /**
     * Cancels the game's upload, waits for it to stop, then drops its
     * scheduled job: once this returns nothing of this coordinator's touches
     * the game's recordings.
     */
    suspend fun cancelUploads(gameId: String) {
        uploads[gameId]?.let { upload ->
            upload.job.cancel()
            withContext(io) { upload.connection.getAndSet(null)?.let { runCatching { it.disconnect() } } }
            upload.job.join()
        }
        backend.cancelScheduledUpload(gameId)
    }

    private suspend fun upload(
        gameId: String,
        baseUrl: String,
        runtime: InstalledRuntime,
        logFilePath: String,
        isWrapper: Boolean,
        isPanvk: Boolean,
        connection: AtomicReference<HttpURLConnection?>,
        logLine: (String) -> Unit,
    ) {
        val game = libraryGame(gameId) ?: return
        val mode = shaderCloudMode(game)
        val pending =
            backend.inspectUpload(
                baseUrl,
                mode,
                runtime,
                game,
                paths.gameCache(gameId),
                logFilePath,
                isWrapper,
                isPanvk,
            )
        val request = pending.request
        if (request == null) {
            logLine("shader-cache upload: mode=$mode status=${pending.status} skipped=${pending.oversized}")
            return
        }
        val job = currentCoroutineContext().job
        job.ensureActive()
        if (libraryGame(gameId) == null) return
        if (backend.scheduleUpload(request, pending.totalBytes)) {
            logLine("shader-cache upload: scheduled ${pending.fileCount} file(s) (${pending.totalBytes}B)")
            return
        }
        val upload = backend.upload(request, { !job.isActive }, connection)
        logLine(
            "shader-cache upload: mode=$mode status=${upload.status} " +
                "uploaded=${upload.uploaded} dup=${upload.duplicates} skipped=${upload.skipped} " +
                "${upload.durationMs}ms",
        )
    }

    private fun libraryGame(gameId: String): Game? {
        val game = library.games.value?.firstOrNull { it.id == gameId }
        if (game == null) AmphoraLog.d("shader-cache upload skipped: game $gameId is no longer in the library")
        return game
    }
}
