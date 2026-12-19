package build.amphora.plugin.fixture

import android.os.DeadObjectException
import android.os.ParcelFileDescriptor
import build.amphora.plugin.FileBroker
import build.amphora.plugin.InstallAction
import build.amphora.plugin.InstallCallback
import build.amphora.plugin.InstallProgress
import build.amphora.plugin.InstallRequest
import build.amphora.plugin.InstallResult
import build.amphora.plugin.InstallState
import build.amphora.plugin.LaunchTargetSpec
import build.amphora.plugin.PluginError
import build.amphora.plugin.PluginException
import build.amphora.plugin.pluginError
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URL
import java.util.concurrent.CancellationException
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.ZipInputStream
import kotlin.concurrent.withLock

/**
 * Install tasks keyed by `(callerUid, installId)`, so a host never sees another host's task.
 * Every task, including its terminal state, stays until `FORGET` so `attachInstall` can replay it.
 *
 * Convergence is size-based: `installedToken == buildToken` without `verify` finishes at once;
 * any other token or `verify` stats each file and rewrites only the missing or wrongly sized ones.
 */
internal class FixtureInstaller(
    private val executor: Executor,
    /** Localized `userMessage` for a [PluginError] code. */
    private val message: (code: Int) -> String,
    private val output: (FileBroker, String) -> OutputStream = { sink, path ->
        ParcelFileDescriptor.AutoCloseOutputStream(sink.open(path, WRITE_TRUNCATE))
    },
    private val download: (String) -> InputStream = { URL(it).openStream() },
) {
    private val tasks = HashMap<Pair<Int, String>, Task>()
    private val opIds = HashMap<Pair<Int, String>, String>()
    private val nextId = AtomicInteger()

    fun start(uid: Int, game: FixtureGame, req: InstallRequest, sink: FileBroker, cb: InstallCallback): String {
        val opId = req.opId?.takeIf { it.isNotEmpty() }
        var created: Task? = null
        val task =
            synchronized(tasks) {
                val existing = opId?.let { opIds[uid to it] }?.let { tasks[uid to it] }
                if (existing != null) {
                    existing
                } else {
                    Task("${game.id}-${nextId.incrementAndGet()}", game, req, sink, cb).also {
                        tasks[uid to it.id] = it
                        if (opId != null) opIds[uid to opId] = it.id
                        created = it
                    }
                }
            }
        if (created != null) {
            executor.execute(created!!::run)
        } else {
            task.attach(sink, cb)
        }
        return task.id
    }

    fun attach(uid: Int, installId: String, sink: FileBroker, cb: InstallCallback) =
        task(uid, installId).attach(sink, cb)

    fun control(uid: Int, installId: String, action: Int) {
        val task = task(uid, installId)
        task.control(action)
        if (action == InstallAction.FORGET) {
            synchronized(tasks) {
                tasks.remove(uid to installId)
                task.req.opId?.takeIf { it.isNotEmpty() }?.let { opIds.remove(uid to it) }
            }
        }
    }

    private fun task(uid: Int, installId: String): Task = synchronized(tasks) { tasks[uid to installId] }
        ?: throw PluginException(pluginError(PluginError.CODE_NOT_FOUND, message(PluginError.CODE_NOT_FOUND)))

    private inner class Task(
        val id: String,
        val game: FixtureGame,
        val req: InstallRequest,
        @Volatile private var sink: FileBroker,
        private var cb: InstallCallback,
    ) {
        private val lock = ReentrantLock()
        private val changed = lock.newCondition()
        private var paused = false
        private var cancelled = false
        private var hostGone = false
        private var state = state(InstallState.STATUS_QUEUED)
        private val progress = InstallProgress().apply {
            installId = id
            bytesTotal = game.sizeBytes
            filesTotal = game.files.size
        }
        private val startedAt = System.nanoTime()

        fun run() {
            val check = req.installedToken != null || req.verify
            val outcome = try {
                if (req.installedToken != game.buildToken || req.verify) {
                    report(state(if (check) InstallState.STATUS_VERIFYING else InstallState.STATUS_RUNNING))
                    if (game.zipUrl != null) installZip(game.zipUrl, check) else installFiles(check)
                }
                state(InstallState.STATUS_DONE).apply { result = result() }
            } catch (_: CancellationException) {
                state(InstallState.STATUS_CANCELLED)
            } catch (e: Exception) {
                val code = if (e is PluginException) e.error.code else PluginError.CODE_IO
                state(InstallState.STATUS_FAILED).apply { error = pluginError(code, message(code), e.toString(), true) }
            }
            report(outcome)
        }

        fun attach(sink: FileBroker, cb: InstallCallback): Unit = lock.withLock {
            this.sink = sink
            this.cb = cb
            hostGone = false
            changed.signalAll()
            if (progress.bytesDone > 0 || progress.filesDone > 0) cb.onProgress(snapshot())
            cb.onState(state)
        }

        fun control(action: Int) = lock.withLock {
            when (action) {
                InstallAction.PAUSE -> paused = true
                InstallAction.RESUME -> paused = false
                else -> cancelled = true
            }
            changed.signalAll()
        }

        private fun installFiles(check: Boolean) = game.files.forEach { (path, bytes) ->
            val size = bytes.size.toLong()
            if (check && sink.stat(path)?.sizeBytes == size) skip(size) else write(path) { ByteArrayInputStream(bytes) }
        }

        /** Streams the zip entry by entry; an entry cannot be re-read, so only `sink.open` may hit a dead host. */
        private fun installZip(url: String, check: Boolean) = ZipInputStream(download(url)).use { zip ->
            generateSequence { zip.nextEntry }.filterNot { it.isDirectory }.forEach { entry ->
                val size = entry.size
                if (check && size >= 0 &&
                    sink.stat(entry.name)?.sizeBytes == size
                ) {
                    skip(size)
                } else {
                    write(entry.name) { zip }
                }
            }
        }

        /** Streams [source] to [path] in chunks, honouring pause and cancel; restarts the file after a host death. */
        private fun write(path: String, source: () -> InputStream) {
            val buf = ByteArray(game.chunkBytes)
            val base = progress.bytesDone
            while (true) {
                try {
                    output(sink, path).use { out ->
                        val input = source()
                        while (true) {
                            checkpoint()
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            advance(n.toLong(), 0)
                            if (game.chunkDelayMs > 0) Thread.sleep(game.chunkDelayMs)
                        }
                    }
                    return advance(0, 1)
                } catch (_: DeadObjectException) {
                    awaitHost()
                    lock.withLock { progress.bytesDone = base }
                }
            }
        }

        private fun skip(bytes: Long) = advance(bytes, 1)

        private fun advance(bytes: Long, files: Int) = lock.withLock {
            progress.bytesDone += bytes
            progress.filesDone += files
            val seconds = (System.nanoTime() - startedAt) / 1e9
            progress.speedBps = if (seconds > 0) (progress.bytesDone / seconds).toLong() else 0
            progress.etaSeconds = if (progress.speedBps > 0 && progress.bytesTotal > 0) {
                ((progress.bytesTotal - progress.bytesDone).coerceAtLeast(0) / progress.speedBps).toInt()
            } else {
                -1
            }
            cb.onProgress(snapshot())
            Unit
        }

        private fun snapshot() = InstallProgress().also { copy -> copyProgress(progress, copy) }

        private fun checkpoint() = lock.withLock {
            if (paused && !cancelled) {
                val resumeTo = state.status
                report(state(InstallState.STATUS_PAUSED))
                while (paused && !cancelled) changed.await()
                if (!cancelled) report(state(resumeTo))
            }
            if (cancelled) throw CancellationException()
        }

        /** The host died: wait for `attachInstall` to bring a new broker (or for cancel). */
        private fun awaitHost() = lock.withLock {
            val resumeTo = state.status
            hostGone = true
            report(state(InstallState.STATUS_WAITING_HOST))
            while (hostGone && !cancelled) changed.await()
            if (cancelled) throw CancellationException()
            report(state(resumeTo))
        }

        private fun report(s: InstallState) = lock.withLock {
            state = s
            cb.onState(s)
        }

        private fun state(status: Int) = InstallState().apply {
            installId = id
            this.status = status
        }

        private fun result() = InstallResult().apply {
            installId = id
            sourceGameId = game.id
            variantId = req.variantId
            buildToken = game.buildToken
            steamAppId = game.steamAppId
            sizeBytes = game.sizeBytes
            launchTargets = listOf(
                LaunchTargetSpec().apply {
                    exeRelPath = game.exe
                    workingDirRel = game.exe.substringBeforeLast('/', "").ifEmpty { null }
                    args = emptyArray()
                    label = game.title
                    primary = true
                },
            )
        }
    }

    private companion object {
        const val WRITE_TRUNCATE = ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or
            ParcelFileDescriptor.MODE_TRUNCATE

        fun copyProgress(from: InstallProgress, to: InstallProgress) {
            to.installId = from.installId
            to.bytesDone = from.bytesDone
            to.bytesTotal = from.bytesTotal
            to.filesDone = from.filesDone
            to.filesTotal = from.filesTotal
            to.speedBps = from.speedBps
            to.etaSeconds = from.etaSeconds
        }
    }
}
