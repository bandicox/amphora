package build.amphora.sdk.engine

import android.content.Context
import android.os.StatFs
import build.amphora.core.ArchiveDigest
import build.amphora.core.ArchiveException
import build.amphora.core.CancelToken
import build.amphora.core.ExtractLimits
import build.amphora.core.ExtractObserver
import build.amphora.core.ExtractProgress
import build.amphora.core.extractAddonArchive
import build.amphora.sdk.R
import build.amphora.sdk.internal.AmphoraJson
import build.amphora.sdk.internal.AmphoraLog
import build.amphora.sdk.internal.AmphoraPaths
import build.amphora.sdk.internal.engine.Downloader
import build.amphora.sdk.internal.engine.HttpStatusException
import build.amphora.sdk.internal.io.deleteTree
import build.amphora.sdk.internal.io.moveToTrashAndDelete
import build.amphora.sdk.internal.io.readTextOrNull
import build.amphora.sdk.internal.io.writeTextAtomically
import build.amphora.sdk.internal.sdkString
import java.io.File
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException

/** Where an on-demand add-on is. */
public sealed interface AddonState {
    /** The recipe pins no such add-on. */
    public data object Unavailable : AddonState

    /** Looking at what is on disk. */
    public data object Checking : AddonState

    /** [downloaded] is what an interrupted download already has on disk; the next install resumes it. */
    public data class NotInstalled(val artifact: AddonArtifact, val downloaded: Long = 0) : AddonState

    /** Downloading the archive, resuming what is already on disk. */
    public data class Downloading(val artifact: AddonArtifact, val done: Long, val total: Long) : AddonState {
        val progress: Float get() = if (total > 0) (done.toDouble() / total).toFloat().coerceIn(0f, 1f) else 0f
    }

    /** Verifying the checksum and extracting. */
    public data class Installing(val artifact: AddonArtifact) : AddonState

    /** [bytes] is what it takes once extracted. */
    public data class Installed(val version: String, val bytes: Long) : AddonState

    /** The last install or removal failed; [error] says why. */
    public data class Failed(val artifact: AddonArtifact, val error: RuntimeError) : AddonState {
        val message: String get() = error.message
    }
}

/** How an [MonoManager.install] ended. Cancelling the caller throws instead. */
public sealed interface AddonResult {
    /** The add-on is installed and linked into every prefix. */
    public data class Installed(val version: String, val bytes: Long) : AddonResult

    /** The recipe pins no such add-on. */
    public data object Unavailable : AddonResult

    /** The install failed; [error] says why. */
    public data class Failed(val error: RuntimeError) : AddonResult {
        val message: String get() = error.message
    }
}

/**
 * Wine Mono, on demand. The recipe pins WineHQ's upstream archive (the
 * version the runtime's Wine expects); it stays out of the runtime archive and
 * is downloaded, checksum-verified and extracted only when asked for, into
 * `files/amphora/addons/mono/<version>/` (the archive's `wine-mono-<version>/`
 * stripped). Like a runtime, the directory only ever appears complete, and is
 * read-only once installed.
 *
 * Prefixes link to it from `C:\windows\mono\mono-2.0`, the first place Wine's
 * mscoree looks; no prefix holds a copy, and removing it removes the links.
 */
public class MonoManager internal constructor(
    artifact: AddonArtifact?,
    private val paths: AmphoraPaths,
    scope: CoroutineScope,
    private val io: CoroutineContext,
    private val downloader: Downloader,
    private val sessionBusy: suspend () -> Boolean = { false },
    private val freeSpace: (File) -> Long = { StatFs(it.path).availableBytes },
    private val context: Context? = null,
    private val artifactProvider: (() -> AddonArtifact?)? = null,
    /** After an install or removal: brings existing prefixes' links up to date. */
    private val onChanged: suspend () -> Unit = {},
) {
    private val initialArtifact: AddonArtifact? = artifact

    /** What the active recipe pins; null when it offers no Wine Mono. */
    public val artifact: AddonArtifact?
        get() = if (artifactProvider != null) artifactProvider.invoke() else initialArtifact

    private val _state =
        MutableStateFlow<AddonState>(if (artifact == null) AddonState.Unavailable else AddonState.Checking)

    /** Where the add-on is; [AddonState.Checking] until the first disk read settles. */
    public val state: StateFlow<AddonState> = _state.asStateFlow()

    /** One install or removal at a time; a second install waits and then finds it installed. */
    private val lock = Mutex()

    init {
        artifact?.let { initial ->
            scope.launch { lock.withLock { _state.value = withContext(io) { inspect(initial) } } }
        }
    }

    /** Re-inspects disk state after an active recipe switch. */
    internal suspend fun refresh() {
        lock.withLock {
            val current = artifact
            _state.value = if (current == null) AddonState.Unavailable else withContext(io) { inspect(current) }
        }
    }

    /**
     * Downloads (resuming a partial download), verifies and installs Wine Mono.
     * Idempotent: returns at once when it is already installed.
     */
    public suspend fun install(): AddonResult {
        val artifact = artifact ?: return AddonResult.Unavailable
        return lock.withLock {
            val result = withContext(io) { installed(artifact)?.let { done(artifact) } ?: runInstall(artifact) }
            _state.value =
                when (result) {
                    is AddonResult.Installed -> AddonState.Installed(result.version, result.bytes)
                    is AddonResult.Failed -> AddonState.Failed(artifact, result.error)
                    AddonResult.Unavailable -> AddonState.Unavailable
                }
            if (result is AddonResult.Installed) onChanged()
            result
        }
    }

    /** Deletes Wine Mono and any partial download, and unlinks it from every prefix. */
    public suspend fun remove() {
        lock.withLock {
            check(!sessionBusy()) {
                context.sdkString(
                    R.string.amphora_err_mono_busy_remove,
                    "Cannot remove Wine Mono while a session is running",
                )
            }
            val current = artifact
            withContext(io) {
                moveToTrashAndDelete(paths.monoAddons, paths.trash)
                runCatching { deleteTree(monoDownloadDir()) }
                // Clean legacy root-level Mono partials left by older builds without touching other addons.
                paths.addonDownloads.listFiles()?.filter { it.isFile && it.name.startsWith("wine-mono-") }
                    ?.forEach { it.delete() }
            }
            _state.value = current?.let { AddonState.NotInstalled(it) } ?: AddonState.Unavailable
            onChanged()
            AmphoraLog.i("wine-mono ${current?.version ?: "(unpinned)"} removed")
        }
    }

    /** The installed Wine Mono (what `C:\windows\mono\mono-2.0` links to), or null. Reads the disk. */
    internal fun installedDir(): File? = artifact?.let(::installed)

    private fun installed(artifact: AddonArtifact): File? {
        val dir = paths.mono(artifact.version)
        val text = File(dir, MARKER).readTextOrNull() ?: return null
        val recorded =
            try {
                AmphoraJson.decodeFromString(AddonArtifact.serializer(), text)
            } catch (_: SerializationException) {
                return null
            } catch (_: IllegalArgumentException) {
                return null
            }
        return dir.takeIf { recorded == artifact }
    }

    private fun inspect(artifact: AddonArtifact): AddonState = if (installed(artifact) != null) {
        AddonState.Installed(artifact.version, artifact.bytes)
    } else {
        AddonState.NotInstalled(artifact, partial(artifact).length())
    }

    private fun done(artifact: AddonArtifact) = AddonResult.Installed(artifact.version, artifact.bytes)

    private fun monoDownloadDir(): File = File(paths.addonDownloads, "mono")

    private fun pruneEmptyDownloadDir() {
        val dir = monoDownloadDir()
        if (dir.isDirectory && dir.list()?.isEmpty() == true) dir.delete()
    }

    private fun partial(artifact: AddonArtifact): File =
        File(monoDownloadDir(), artifact.url.substringAfterLast('/') + ".part")

    private suspend fun runInstall(artifact: AddonArtifact): AddonResult {
        val part = partial(artifact)
        val staging = File(paths.monoAddons, "$STAGING${artifact.version}")
        var downloading = false
        return try {
            cleanStale(artifact)
            val needed = artifact.bytes + (artifact.size - part.length()) + HEADROOM
            val available = freeSpace(paths.root.apply { mkdirs() })
            if (available < needed) return AddonResult.Failed(RuntimeError.Storage(needed, available))

            downloading = true
            var published = 0L
            _state.value = AddonState.Downloading(artifact, part.length(), artifact.size)
            downloader.download(artifact.url, part, artifact.size) { bytes ->
                val now = System.nanoTime()
                if (now - published >= PUBLISH_NANOS || bytes >= artifact.size) {
                    published = now
                    _state.value = AddonState.Downloading(artifact, bytes, artifact.size)
                }
            }
            downloading = false

            _state.value = AddonState.Installing(artifact)
            deleteTree(staging)
            staging.parentFile?.mkdirs()
            val cancelToken = CancelToken()
            val totals =
                build.amphora.sdk.internal.engine.CoreRuntimeBridge.withImmediateCancelHook(
                    onCancel = { cancelToken.cancel() },
                ) {
                    extractAddonArchive(
                        archive = part.path,
                        dest = staging.path,
                        digest = ArchiveDigest(artifact.sha256, artifact.size.toULong()),
                        limits = ExtractLimits(artifact.files.toULong(), artifact.bytes.toULong()),
                        stripPrefix = artifact.root,
                        observer = object : ExtractObserver {
                            override fun onProgress(progress: ExtractProgress) {}
                        },
                        cancel = cancelToken,
                    )
                }
            if (totals.files != artifact.files.toULong() || totals.bytes != artifact.bytes.toULong()) {
                runCatching { deleteTree(staging) }
                part.delete()
                pruneEmptyDownloadDir()
                return AddonResult.Failed(
                    RuntimeError.Corrupt(
                        "archive holds ${totals.files} files / ${totals.bytes} bytes, recipe says ${artifact.files} / ${artifact.bytes}",
                    ),
                )
            }
            writeTextAtomically(File(staging, MARKER), AmphoraJson.encodeToString(AddonArtifact.serializer(), artifact))
            val target = paths.mono(artifact.version)
            deleteTree(target)
            if (!staging.renameTo(target)) throw IOException("cannot move Wine Mono into place")
            // Read-only like the runtime: prefixes link into it.
            target.walkBottomUp().filter { it.isDirectory }.forEach { it.setWritable(false, false) }
            part.delete()
            pruneEmptyDownloadDir()
            AmphoraLog.i("wine-mono ${artifact.version} installed into $target")
            done(artifact)
        } catch (e: CancellationException) {
            runCatching { deleteTree(staging) }
            _state.value = inspect(artifact)
            throw e
        } catch (e: ArchiveException.Cancelled) {
            runCatching { deleteTree(staging) }
            _state.value = inspect(artifact)
            throw CancellationException("cancelled", e)
        } catch (e: ArchiveException.DigestMismatch) {
            runCatching { deleteTree(staging) }
            part.delete()
            pruneEmptyDownloadDir()
            AddonResult.Failed(RuntimeError.Integrity(e.expected, e.actual))
        } catch (e: ArchiveException.SizeMismatch) {
            runCatching { deleteTree(staging) }
            part.delete()
            pruneEmptyDownloadDir()
            AddonResult.Failed(RuntimeError.Integrity(artifact.sha256, "size=${e.actual}"))
        } catch (e: ArchiveException.Rejected) {
            runCatching { deleteTree(staging) }
            part.delete()
            pruneEmptyDownloadDir()
            AddonResult.Failed(
                RuntimeError.Corrupt(
                    e.message.ifBlank {
                        context.sdkString(
                            R.string.amphora_err_mono_archive,
                            "Wine Mono archive contents do not match recipe",
                        )
                    },
                ),
            )
        } catch (e: ArchiveException.OverLimit) {
            runCatching { deleteTree(staging) }
            part.delete()
            pruneEmptyDownloadDir()
            AddonResult.Failed(
                RuntimeError.Corrupt(
                    context.sdkString(
                        R.string.amphora_err_mono_archive,
                        "Wine Mono archive contents do not match recipe",
                    ),
                ),
            )
        } catch (e: ArchiveException.Io) {
            runCatching { deleteTree(staging) }
            AmphoraLog.w("wine-mono install failed", e)
            AddonResult.Failed(RuntimeError.Io(e.reason))
        } catch (e: IOException) {
            runCatching { deleteTree(staging) }
            AmphoraLog.w("wine-mono install failed", e)
            AddonResult.Failed(failure(e, downloading))
        } catch (e: Exception) {
            runCatching { deleteTree(staging) }
            AmphoraLog.w("wine-mono install failed unexpectedly", e)
            AddonResult.Failed(RuntimeError.Io(e.message ?: e.javaClass.simpleName))
        }
    }

    private fun failure(e: IOException, downloading: Boolean): RuntimeError = when (e) {
        is HttpStatusException ->
            RuntimeError.Network(
                context.sdkString(R.string.amphora_err_http_status, "Server returned HTTP ${e.status}", e.status),
            )
        else ->
            if (downloading) {
                RuntimeError.Network(e.message ?: e.javaClass.simpleName)
            } else {
                RuntimeError.Io(e.message ?: e.javaClass.simpleName)
            }
    }

    /** Other versions, interrupted installs and their downloads. */
    private fun cleanStale(artifact: AddonArtifact) {
        paths.monoAddons.listFiles()?.filter { it.name != artifact.version }?.forEach { dir ->
            runCatching { deleteTree(dir) }.onFailure { AmphoraLog.w("cannot remove $dir", it) }
        }
        val keep = partial(artifact).name
        monoDownloadDir().listFiles()?.filter { it.name != keep }?.forEach { it.delete() }
        paths.addonDownloads.listFiles()?.filter { it.isFile && it.name.startsWith("wine-mono-") }
            ?.forEach { it.delete() }
    }

    internal companion object {
        /** Written last into the staging directory: its presence (and match) means "installed". */
        const val MARKER = ".amphora-addon.json"
        private const val STAGING = ".staging-"

        /** Slack for the marker and the file system's own bookkeeping. */
        private const val HEADROOM = 16L shl 20
        private const val PUBLISH_NANOS = 100_000_000L
    }
}
