package build.amphora.sdk.internal.session

import build.amphora.sdk.engine.InstalledRuntime
import build.amphora.sdk.library.Game
import java.io.File
import java.net.HttpURLConnection
import java.util.Collections
import java.util.concurrent.atomic.AtomicReference

/** A [ShaderCacheCoordinator.Backend] without network or Fossilize; [events] records calls in order. */
internal class FakeShaderBackend(
    var sync: (onStart: () -> Unit, isCancelled: () -> Boolean) -> ShaderCacheSync.SyncOutcome =
        { _, _ -> ShaderCacheSync.SyncOutcome("off") },
    var replay: (onStart: () -> Unit) -> FossilizeReplayer.ReplayOutcome =
        { FossilizeReplayer.ReplayOutcome(ran = false, reason = "no fossilize") },
    var inspect: () -> ShaderCacheSync.PendingUpload = { ShaderCacheSync.PendingUpload("empty") },
    var schedule: (ShaderCacheSync.UploadRequest, Long) -> Boolean = { _, _ -> false },
    var upload: (ShaderCacheSync.UploadRequest, isCancelled: () -> Boolean) -> ShaderCacheSync.UploadOutcome =
        { _, _ -> ShaderCacheSync.UploadOutcome(status = "ok") },
) : ShaderCacheCoordinator.Backend {
    val events: MutableList<String> = Collections.synchronizedList(mutableListOf())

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
    ): ShaderCacheSync.SyncOutcome {
        events += "sync:${game.id}"
        return sync(onStart, isCancelled)
    }

    override fun replay(
        runtime: InstalledRuntime,
        cacheDir: File,
        sessionEnv: Map<String, String>,
        onStart: () -> Unit,
        isCancelled: () -> Boolean,
    ): FossilizeReplayer.ReplayOutcome {
        events += "replay"
        return replay(onStart)
    }

    override fun inspectUpload(
        baseUrl: String,
        mode: String,
        runtime: InstalledRuntime,
        game: Game,
        cacheDir: File,
        logFilePath: String,
        isWrapper: Boolean,
        isPanvk: Boolean,
    ): ShaderCacheSync.PendingUpload {
        events += "inspect:${game.id}"
        return inspect()
    }

    override fun scheduleUpload(request: ShaderCacheSync.UploadRequest, estimatedBytes: Long): Boolean {
        events += "schedule:${request.gameId}"
        return schedule(request, estimatedBytes)
    }

    override fun upload(
        request: ShaderCacheSync.UploadRequest,
        isCancelled: () -> Boolean,
        activeConnection: AtomicReference<HttpURLConnection?>,
    ): ShaderCacheSync.UploadOutcome {
        events += "upload:${request.gameId}"
        return upload(request, isCancelled).also { events += "upload-done:${request.gameId}" }
    }

    override fun cancelScheduledUpload(gameId: String) {
        events += "cancel-scheduled:$gameId"
    }
}
