package build.amphora.sdk.engine

import android.content.Context
import android.os.StatFs
import build.amphora.core.CancelToken
import build.amphora.core.ChannelSyncStatus
import build.amphora.core.DownloadTicket
import build.amphora.core.ExtractObserver
import build.amphora.core.ExtractPhase
import build.amphora.core.ExtractProgress
import build.amphora.core.RuntimeSourceKind
import build.amphora.core.RuntimeStore
import build.amphora.core.RuntimeStoreException
import build.amphora.core.isRuntimeUpdateNewer
import build.amphora.sdk.R
import build.amphora.sdk.internal.AmphoraLog
import build.amphora.sdk.internal.AmphoraPaths
import build.amphora.sdk.internal.engine.CoreRuntimeBridge
import build.amphora.sdk.internal.engine.CoreRuntimeBridge.toCore
import build.amphora.sdk.internal.engine.CoreRuntimeBridge.toPublicUpdate
import build.amphora.sdk.internal.engine.CoreRuntimeBridge.toRecipe
import build.amphora.sdk.internal.engine.CoreRuntimeBridge.toSdk
import build.amphora.sdk.internal.engine.Downloader
import build.amphora.sdk.internal.engine.HttpStatusException
import build.amphora.sdk.internal.io.deleteTree
import build.amphora.sdk.internal.sdkQuantityString
import build.amphora.sdk.internal.sdkString
import build.amphora.sdk.internal.session.ShaderCacheSync
import java.io.File
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Owns the runtime the recipe pins: finds it on disk, installs it (download
 * or side-loaded archive → verify → extract → commit via `amphora-core` S1),
 * syncs signed OTA updates, and rolls back to N-1 offline.
 *
 * Side-loading: an archive named `<runtime>.tar.xz` in the app's external
 * files directory (`/sdcard/Android/data/<package>/files/`) is used instead of
 * downloading. It is verified by `amphora-core` identically to a download.
 */
public class RuntimeManager internal constructor(
    recipe: Recipe,
    private val paths: AmphoraPaths,
    private val scope: CoroutineScope,
    private val io: CoroutineContext,
    private val downloader: Downloader,
    private val sessionBusy: suspend () -> Boolean = { false },
    private val sessionGuardLock: Mutex = Mutex(),
    private val freeSpace: (File) -> Long = { StatFs(it.path).availableBytes },
    private val context: Context? = null,
    private val activeRecipe: MutableStateFlow<Recipe> = MutableStateFlow(recipe),
    initialSource: RuntimeSource = RuntimeSource.Bundled,
    private val onRecipeChanged: suspend (Recipe) -> Unit = {},
    private val trustedPublicKeys: Map<String, ByteArray> = ShaderCacheSync.TRUSTED_PUBLIC_KEYS,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val store: RuntimeStore = CoreRuntimeBridge.createStore(
        runtimesDir = paths.runtimes,
        channelDir = paths.runtimeChannel,
        bundled = recipe,
        trustedPublicKeys = trustedPublicKeys,
    ),
) {
    private val bundledRecipe: Recipe = recipe

    /** The active recipe currently in effect (bundled APK recipe, or a verified OTA channel override). */
    public val recipe: StateFlow<Recipe> = activeRecipe.asStateFlow()

    /** The runtime build the active recipe pins. */
    public val artifact: RuntimeArtifact get() = activeRecipe.value.runtime

    private val _source = MutableStateFlow(initialSource)

    /** Whether the active recipe is the APK's bundled recipe or a user-accepted signed channel update. */
    public val source: StateFlow<RuntimeSource> = _source.asStateFlow()

    private val _canRollback =
        MutableStateFlow(
            initialSource == RuntimeSource.Channel && store.inspectInstalled(recipe.runtime.toCore()) != null,
        )

    /** True when running a channel override and the user can roll back to the bundled APK recipe. */
    public val canRollback: StateFlow<Boolean> = _canRollback.asStateFlow()

    private val _availableUpdate = MutableStateFlow<RuntimeUpdate?>(null)

    /** Verified, protocol-compatible runtime update strictly newer than [recipe], or null if up to date. */
    public val availableUpdate: StateFlow<RuntimeUpdate?> = _availableUpdate.asStateFlow()

    private val _state = MutableStateFlow<RuntimeState>(RuntimeState.Checking)

    /** Where the runtime is in its life; [RuntimeState.Checking] until the first disk read settles. */
    public val state: StateFlow<RuntimeState> = _state.asStateFlow()

    private val lock = Any()
    private val lifecycleMutex = Mutex()
    private var job: Job? = null
    private var installing: Boolean = false
    private var uninstalling: Boolean = false

    /** The installed runtime, if ready. */
    public val current: InstalledRuntime? get() = (state.value as? RuntimeState.Ready)?.runtime

    init {
        refresh()
    }

    /** Re-reads the disk. Does nothing while an install, switch, or uninstall is running. */
    public fun refresh() {
        synchronized(lock) {
            if (uninstalling || installing || lifecycleMutex.isLocked || job?.isActive == true) return
            job = scope.launch {
                val inspected = withContext(io) {
                    val state = inspect()
                    if (state is RuntimeState.Ready) cleanStale(state.runtime.manifest.name)
                    state
                }
                _state.value = inspected
            }
        }
    }

    /**
     * Checks the signed runtime channel for a newer protocol-compatible runtime.
     * When [force] is false, respects the 6-hour sync TTL (used for background startup checks).
     */
    public suspend fun checkForUpdates(force: Boolean = true): UpdateCheckResult = withContext(io) {
        val now = nowMs()
        val current = activeRecipe.value
        val outcome =
            CoreRuntimeBridge.syncChannel(
                baseUrl = bundledRecipe.shaderCacheUrl,
                channelDir = paths.runtimeChannel,
                trustedPublicKeys = trustedPublicKeys,
                force = force,
                nowMs = now,
            )
        val cached = outcome.manifest ?: store.loadCachedChannel(now)
        val update = cached?.takeIf { isNewerThan(it, current) }?.toPublicUpdate()
        _availableUpdate.value = update
        if (update != null) {
            AmphoraLog.i("runtime-channel: update available ${update.recipeId} (${update.runtime.name})")
            return@withContext UpdateCheckResult.Available(update)
        }
        when (outcome.status) {
            ChannelSyncStatus.Updated,
            ChannelSyncStatus.UpToDate,
            ChannelSyncStatus.TtlSkip,
            ChannelSyncStatus.NotFound,
            -> UpdateCheckResult.UpToDate
            else -> UpdateCheckResult.Failed(outcome.statusCode)
        }
    }

    /** Loads any already-cached verified channel update and then runs a TTL-governed background check. */
    internal suspend fun syncChannelInBackground() {
        withContext(io) {
            val cached = store.loadCachedChannel(nowMs())
            val update = cached?.takeIf { isNewerThan(it, activeRecipe.value) }?.toPublicUpdate()
            _availableUpdate.value = update
        }
        checkForUpdates(force = false)
    }

    /**
     * Transactionally prepares a content-bound [DownloadTicket], stages (download/sideload →
     * verify → extract) into an independent runtime directory, and atomically activates the exact
     * staged envelope via `amphora-core`. Any failure, cancellation, concurrent channel refresh,
     * or session launch leaves the previous runtime intact and ready.
     */
    public suspend fun applyUpdate(): RuntimeSwitchResult {
        if (!lifecycleMutex.tryLock()) {
            return RuntimeSwitchResult.Busy(
                context.sdkString(
                    R.string.amphora_err_runtime_busy_install,
                    "Another runtime operation is already in progress",
                ),
            )
        }
        try {
            val busy = sessionGuardLock.withLock { sessionBusy() }
            if (busy) {
                return RuntimeSwitchResult.Busy(
                    context.sdkString(
                        R.string.amphora_err_runtime_busy_switch,
                        "Cannot switch runtime while a session is running",
                    ),
                )
            }
            val priorRefresh = synchronized(lock) {
                if (uninstalling || installing) {
                    return RuntimeSwitchResult.Busy(
                        context.sdkString(
                            R.string.amphora_err_runtime_busy_install,
                            "Another runtime operation is already in progress",
                        ),
                    )
                }
                job
            }
            priorRefresh?.join()

            val currentRecipe = activeRecipe.value
            val ticket =
                try {
                    withContext(io) {
                        store.prepareChannelUpdate(
                            currentSeq = currentRecipe.channelSeq.coerceAtLeast(0).toUInt(),
                            currentId = currentRecipe.id,
                            currentRuntimeName = currentRecipe.runtime.name,
                            nowMs = nowMs(),
                        )
                    }
                } catch (_: RuntimeStoreException.NoUpdateAvailable) {
                    _availableUpdate.value = null
                    return RuntimeSwitchResult.Unavailable(
                        context.sdkString(
                            R.string.amphora_err_runtime_no_update,
                            "No newer compatible runtime update is available",
                        ),
                    )
                }

            val keepDuringStage = setOf(currentRecipe.runtime.name, bundledRecipe.runtime.name)
            val stagedState: RuntimeState =
                try {
                    withContext(io) { store.inspectInstalled(ticket.artifact)?.let { RuntimeState.Ready(it.toSdk()) } }
                        ?: run {
                            // M8 + N1: isolate staging in an SDK-owned child Job so cancel()/rollback()
                            // never cancel the caller's coroutine, while caller cancellation cleanly
                            // cancels and joins stageJob before resetting state.
                            val stageJob = scope.async(io) {
                                runInstallTicket(ticket, keepExtra = keepDuringStage)
                            }
                            synchronized(lock) {
                                installing = true
                                job = stageJob
                            }
                            try {
                                // Synchronously propagate caller cancellation to stageJob so a cancelled
                                // caller never races ahead of stageJob while waiting on dispatcher resume.
                                CoreRuntimeBridge.withImmediateCancelHook(onCancel = { stageJob.cancel() }) {
                                    stageJob.await()
                                }
                            } catch (e: CancellationException) {
                                withContext(NonCancellable) {
                                    stageJob.cancelAndJoin()
                                }
                                throw e
                            } finally {
                                synchronized(lock) {
                                    installing = false
                                    if (job == stageJob) job = null
                                }
                            }
                        }
                } catch (e: CancellationException) {
                    withContext(NonCancellable + io) {
                        store.discardTicket(ticket)
                        _state.value = inspect()
                    }
                    // N2: propagate cancellation only when the caller coroutine itself was cancelled;
                    // if the user invoked cancel() on RuntimeManager, return a structured failure
                    // instead of silently aborting an active caller coroutine.
                    if (!currentCoroutineContext().isActive) throw e
                    return RuntimeSwitchResult.Failed("Runtime update cancelled")
                }

            if (stagedState !is RuntimeState.Ready) {
                withContext(NonCancellable + io) {
                    store.discardTicket(ticket)
                    _state.value = inspect()
                }
                val reason =
                    when (stagedState) {
                        is RuntimeState.Failed -> context?.let { stagedState.error.message(it) }
                            ?: stagedState.error.message
                        else -> "Runtime update failed"
                    }
                return RuntimeSwitchResult.Failed(reason)
            }

            // M2 + L4: keep disk commit, in-memory state updates, and onRecipeChanged atomic and non-cancellable.
            var committedRecipe: Recipe? = null
            var busyOnCommit = false
            var commitError: String? = null
            withContext(NonCancellable) {
                sessionGuardLock.withLock {
                    if (sessionBusy()) {
                        busyOnCommit = true
                    } else {
                        try {
                            val promoted = withContext(io) { store.commitChannelTicket(ticket, emptyList()) }
                            val bundledOnDisk =
                                withContext(io) { store.inspectInstalled(bundledRecipe.runtime.toCore()) != null }
                            val nextRecipe = promoted.toRecipe(bundledRecipe)
                            activeRecipe.value = nextRecipe
                            _source.value = RuntimeSource.Channel
                            _canRollback.value = bundledOnDisk
                            _availableUpdate.value = null
                            _state.value = stagedState
                            committedRecipe = nextRecipe
                            onRecipeChanged(nextRecipe)
                        } catch (_: RuntimeStoreException.Busy) {
                            busyOnCommit = true
                        } catch (e: RuntimeStoreException) {
                            commitError = e.message ?: "Failed to verify cached runtime update"
                        }
                    }
                }
            }
            if (busyOnCommit) {
                withContext(NonCancellable + io) {
                    store.discardTicket(ticket)
                    _state.value = inspect()
                }
                return RuntimeSwitchResult.Busy(
                    context.sdkString(
                        R.string.amphora_err_runtime_busy_switch,
                        "Cannot switch runtime while a session is running",
                    ),
                )
            }
            if (commitError != null || committedRecipe == null) {
                withContext(NonCancellable + io) {
                    store.discardTicket(ticket)
                    _state.value = inspect()
                }
                return RuntimeSwitchResult.Failed(commitError ?: "Failed to verify cached runtime update")
            }

            val committed = committedRecipe
            withContext(io) {
                cleanDownloadParts(keepPartName = "${committed.runtime.archiveName}.part")
                val cached = store.loadCachedChannel(nowMs())
                _availableUpdate.value = cached?.takeIf { isNewerThan(it, committed) }?.toPublicUpdate()
            }
            AmphoraLog.i("runtime-channel: activated ${committed.id} (${committed.runtime.name})")
            return RuntimeSwitchResult.Switched(committed.id, committed.runtime.name)
        } finally {
            lifecycleMutex.unlock()
        }
    }

    /**
     * Reverts from a channel override back to the APK's bundled recipe. When the N-1 bundled
     * runtime is still present on disk, readiness is restored immediately without downloading;
     * otherwise installation of the bundled runtime is triggered automatically.
     */
    public suspend fun rollback(): RuntimeSwitchResult {
        val activeJob = synchronized(lock) {
            val prev = job
            if (installing) prev?.cancel()
            prev
        }
        activeJob?.join()

        val result: RuntimeSwitchResult = lifecycleMutex.withLock {
            synchronized(lock) { job }?.join()
            var outcome: RuntimeSwitchResult? = null
            withContext(NonCancellable) {
                sessionGuardLock.withLock {
                    if (sessionBusy()) {
                        outcome = RuntimeSwitchResult.Busy(
                            context.sdkString(
                                R.string.amphora_err_runtime_busy_switch,
                                "Cannot switch runtime while a session is running",
                            ),
                        )
                        return@withLock
                    }
                    if (_source.value != RuntimeSource.Channel) {
                        outcome = RuntimeSwitchResult.Unavailable(
                            context.sdkString(
                                R.string.amphora_err_runtime_no_rollback,
                                "Already using the bundled runtime",
                            ),
                        )
                        return@withLock
                    }
                    val restored =
                        try {
                            withContext(io) { store.rollbackToBundled().toSdk() }
                        } catch (_: RuntimeStoreException.AlreadyBundled) {
                            outcome = RuntimeSwitchResult.Unavailable(
                                context.sdkString(
                                    R.string.amphora_err_runtime_no_rollback,
                                    "Already using the bundled runtime",
                                ),
                            )
                            return@withLock
                        } catch (_: RuntimeStoreException.BundledNotInstalled) {
                            _canRollback.value = false
                            outcome = RuntimeSwitchResult.Unavailable(
                                context.sdkString(
                                    R.string.amphora_err_runtime_no_rollback,
                                    "Bundled runtime is not installed on disk; cannot roll back offline",
                                ),
                            )
                            return@withLock
                        } catch (_: RuntimeStoreException.Busy) {
                            outcome = RuntimeSwitchResult.Busy(
                                context.sdkString(
                                    R.string.amphora_err_runtime_busy_install,
                                    "Another runtime operation is already in progress",
                                ),
                            )
                            return@withLock
                        } catch (e: Exception) {
                            outcome = RuntimeSwitchResult.Failed(e.message ?: "Rollback failed")
                            return@withLock
                        }

                    activeRecipe.value = bundledRecipe
                    _source.value = RuntimeSource.Bundled
                    _canRollback.value = false
                    _state.value = RuntimeState.Ready(restored)
                    onRecipeChanged(bundledRecipe)
                }
            }
            if (outcome != null) return@withLock outcome

            withContext(io) {
                cleanDownloadParts(keepPartName = "${bundledRecipe.runtime.archiveName}.part")
                val cached = store.loadCachedChannel(nowMs())
                _availableUpdate.value = cached?.takeIf { isNewerThan(it, bundledRecipe) }?.toPublicUpdate()
            }
            AmphoraLog.i("runtime-channel: rolled back to bundled ${bundledRecipe.id} (${bundledRecipe.runtime.name})")
            RuntimeSwitchResult.Switched(bundledRecipe.id, bundledRecipe.runtime.name)
        }
        return result
    }

    /** Starts (or resumes) installing. Idempotent while running, uninstalling, or ready. */
    public fun install() {
        synchronized(lock) {
            if (uninstalling || installing || lifecycleMutex.isLocked || state.value is RuntimeState.Ready) return
            val prior = job
            installing = true
            job = scope.launch {
                try {
                    prior?.join()
                    lifecycleMutex.withLock {
                        val currentRecipe = activeRecipe.value
                        val ticket =
                            store.ticketForArtifact(
                                recipeId = currentRecipe.id,
                                channelSeq = currentRecipe.channelSeq.coerceAtLeast(0).toUInt(),
                                artifact = currentRecipe.runtime.toCore(),
                            )
                        _state.value = withContext(io) { runInstallTicket(ticket) }
                    }
                } catch (e: CancellationException) {
                    withContext(NonCancellable + io) { _state.value = inspect() }
                    throw e
                } finally {
                    synchronized(lock) { installing = false }
                }
            }
        }
    }

    /** Stops an install. The partial download is kept and resumed next time. */
    public fun cancel() {
        synchronized(lock) { if (installing) job?.cancel() }
    }

    /** Deletes the installed runtime and any downloads. Prefixes stay. */
    public suspend fun uninstall() {
        val active =
            synchronized(lock) {
                uninstalling = true
                val prev = job
                job?.cancel()
                prev
            }
        try {
            active?.join()
            lifecycleMutex.withLock {
                synchronized(lock) { job }?.join()
                var switchedToBundled = false
                sessionGuardLock.withLock {
                    check(!sessionBusy()) {
                        context.sdkString(
                            R.string.amphora_err_runtime_busy_uninstall,
                            "Cannot uninstall runtime while a session is running",
                        )
                    }
                    // Clear Ready state under sessionGuardLock so concurrent launches never see a deleted runtime.
                    _state.value = RuntimeState.Checking
                    if (_source.value != RuntimeSource.Bundled) {
                        activeRecipe.value = bundledRecipe
                        _source.value = RuntimeSource.Bundled
                        _canRollback.value = false
                        switchedToBundled = true
                    }
                }
                withContext(io) {
                    runCatching { store.clearActiveAndRemoveAll() }.onFailure { AmphoraLog.w("uninstall runtime", it) }
                    runCatching { deleteTree(paths.templates) }.onFailure { AmphoraLog.w("uninstall templates", it) }
                    runCatching { deleteTree(paths.downloads) }
                }
                if (switchedToBundled) onRecipeChanged(bundledRecipe)
                val cached = withContext(io) { store.loadCachedChannel(nowMs()) }
                _availableUpdate.value = cached?.takeIf { isNewerThan(it, bundledRecipe) }?.toPublicUpdate()
                _state.value = withContext(io) { inspect() }
            }
        } finally {
            synchronized(lock) { uninstalling = false }
        }
    }

    /** Deep check of the installed tree: every file present, totals as the manifest says. */
    public suspend fun verify(): VerifyResult = withContext(io) {
        val runtime =
            current ?: return@withContext VerifyResult(
                false,
                context.sdkString(R.string.amphora_verify_not_installed, "Runtime is not installed"),
            )
        val target = artifact
        val report = store.verifyInstalled(target.toCore())
        when {
            report.ok ->
                VerifyResult(
                    true,
                    context.sdkQuantityString(
                        R.plurals.amphora_verify_ok,
                        runtime.manifest.files,
                        "${runtime.manifest.files} files verified, size matches",
                        runtime.manifest.files,
                    ),
                )
            report.reason == "file_count_mismatch" ->
                VerifyResult(
                    false,
                    context.sdkString(
                        R.string.amphora_verify_file_mismatch,
                        "File count mismatch: found ${report.foundFiles}, expected ${report.expectedFiles}",
                        report.foundFiles.toInt(),
                        report.expectedFiles.toInt(),
                    ),
                )
            report.reason == "size_mismatch" ->
                VerifyResult(
                    false,
                    context.sdkString(
                        R.string.amphora_verify_size_mismatch,
                        "Total size mismatch: found ${report.foundBytes} B, expected ${report.expectedBytes} B",
                        report.foundBytes,
                        report.expectedBytes,
                    ),
                )
            else ->
                VerifyResult(
                    false,
                    context.sdkString(R.string.amphora_verify_not_installed, "Runtime is not installed"),
                )
        }
    }

    private fun sideloaded(target: RuntimeArtifact = artifact): File? = paths.sideload
        ?.let { File(it, target.archiveName) }
        ?.takeIf { it.isFile && it.length() == target.size }

    private fun partial(target: RuntimeArtifact = artifact): File = File(paths.downloads, "${target.archiveName}.part")

    private fun inspect(): RuntimeState {
        val target = artifact
        store.inspectInstalled(target.toCore())?.let { return RuntimeState.Ready(it.toSdk()) }
        return RuntimeState.Missing(
            target,
            sideloaded = sideloaded(target) != null,
            downloaded = partial(target).length(),
        )
    }

    private suspend fun runInstallTicket(ticket: DownloadTicket, keepExtra: Set<String> = emptySet()): RuntimeState {
        currentCoroutineContext().ensureActive()
        val target = ticket.artifact.toSdk()
        store.inspectInstalled(ticket.artifact)?.let { return RuntimeState.Ready(it.toSdk()) }
        val meter = Meter(target)
        val local = sideloaded(target)
        val part = partial(target)
        return try {
            cleanStale(target.name, keepExtra, keepPartName = "${target.archiveName}.part")
            val remaining = if (part.length() <= target.size) target.size - part.length() else target.size
            val needed = target.bytes + (if (local == null) remaining else 0) + HEADROOM
            val available = freeSpace(paths.root.apply { mkdirs() })
            currentCoroutineContext().ensureActive()
            if (available < needed) return RuntimeState.Failed(target, RuntimeError.Storage(needed, available))

            val archive =
                local ?: run {
                    meter.start(InstallPhase.Downloading, target.size, part.length())
                    downloader.download(target.url, part, target.size) { meter.update(it) }
                    part
                }

            meter.start(InstallPhase.Verifying, target.size)
            val cancelToken = CancelToken()
            val installed =
                CoreRuntimeBridge.withImmediateCancelHook(onCancel = { cancelToken.cancel() }) {
                    store.installTicket(
                        ticket = ticket,
                        archivePath = archive.path,
                        observer = object : ExtractObserver {
                            override fun onProgress(progress: ExtractProgress) {
                                when (progress.phase) {
                                    ExtractPhase.VERIFY -> {
                                        if (meter.phase != InstallPhase.Verifying) {
                                            meter.start(InstallPhase.Verifying, target.size, progress.done.toLong())
                                        } else {
                                            meter.update(progress.done.toLong())
                                        }
                                    }
                                    ExtractPhase.EXTRACT -> {
                                        if (meter.phase != InstallPhase.Extracting) {
                                            meter.start(InstallPhase.Extracting, target.size, progress.done.toLong())
                                        } else {
                                            meter.update(progress.done.toLong())
                                        }
                                    }
                                }
                            }
                        },
                        cancel = cancelToken,
                    ).toSdk()
                }

            meter.start(InstallPhase.Finalizing, 1)
            part.delete()
            cleanStale(target.name, keepExtra, keepPartName = "${target.archiveName}.part")
            AmphoraLog.i(
                "runtime ${target.name} installed from ${if (local != null) "side-loaded archive" else "download"}",
            )
            RuntimeState.Ready(installed)
        } catch (e: CancellationException) {
            withContext(NonCancellable) { _state.value = inspect() }
            throw e
        } catch (e: RuntimeStoreException.Cancelled) {
            withContext(NonCancellable) { _state.value = inspect() }
            throw CancellationException("cancelled", e)
        } catch (e: HttpStatusException) {
            RuntimeState.Failed(
                target,
                RuntimeError.Network(
                    context.sdkString(R.string.amphora_err_http_status, "Server returned HTTP ${e.status}", e.status),
                ),
            )
        } catch (e: RuntimeStoreException.DigestMismatch) {
            if (local == null) part.delete()
            RuntimeState.Failed(target, RuntimeError.Integrity(e.expected, e.actual))
        } catch (e: RuntimeStoreException.SizeMismatch) {
            if (local == null) part.delete()
            RuntimeState.Failed(target, RuntimeError.Integrity(target.sha256, "size=${e.actual}"))
        } catch (e: RuntimeStoreException.ManifestMismatch) {
            RuntimeState.Failed(
                target,
                RuntimeError.Corrupt(
                    e.detail.ifBlank {
                        context.sdkString(
                            R.string.amphora_err_runtime_mismatch,
                            "Runtime package contents do not match recipe",
                        )
                    },
                ),
            )
        } catch (e: RuntimeStoreException.ArchiveRejected) {
            RuntimeState.Failed(
                target,
                RuntimeError.Corrupt(
                    e.message.ifBlank {
                        context.sdkString(R.string.amphora_err_runtime_tar, "Malformed runtime archive")
                    },
                ),
            )
        } catch (e: RuntimeStoreException.OverLimit) {
            RuntimeState.Failed(
                target,
                RuntimeError.Corrupt(
                    context.sdkString(
                        R.string.amphora_err_runtime_mismatch,
                        "Runtime package contents do not match recipe",
                    ),
                ),
            )
        } catch (e: RuntimeStoreException.Io) {
            AmphoraLog.w("runtime install failed in ${meter.phase}", e)
            RuntimeState.Failed(target, RuntimeError.Io(e.reason))
        } catch (e: IOException) {
            AmphoraLog.w("runtime install failed in ${meter.phase}", e)
            val error =
                if (meter.phase == InstallPhase.Downloading) {
                    RuntimeError.Network(e.message ?: e.javaClass.simpleName)
                } else {
                    RuntimeError.Io(e.message ?: e.javaClass.simpleName)
                }
            RuntimeState.Failed(target, error)
        } catch (e: Exception) {
            AmphoraLog.w("runtime install failed unexpectedly in ${meter.phase}", e)
            RuntimeState.Failed(target, RuntimeError.Io(e.message ?: e.javaClass.simpleName))
        }
    }

    private fun cleanStale(
        targetName: String,
        keepExtra: Set<String> = emptySet(),
        keepPartName: String? = "${artifact.archiveName}.part",
    ) {
        val keep =
            buildSet {
                add(targetName)
                addAll(keepExtra)
                if (_source.value == RuntimeSource.Channel &&
                    store.inspectInstalled(bundledRecipe.runtime.toCore()) != null
                ) {
                    add(bundledRecipe.runtime.name)
                }
            }
        runCatching { store.cleanStale(keep.toList()) }.onFailure { AmphoraLog.w("cannot clean stale runtimes", it) }
        cleanDownloadParts(keepPartName)
    }

    private fun cleanDownloadParts(keepPartName: String?) {
        // M3: preserve any cached pending OTA update's partial download across app restarts.
        val pendingOtaPart = store.loadCachedChannel(nowMs())?.runtime?.name?.let { "$it.tar.xz.part" }
        paths.downloads.listFiles()
            ?.filter { it.name != keepPartName && it.name != pendingOtaPart }
            ?.forEach { it.delete() }
    }

    private fun isNewerThan(candidate: build.amphora.core.ChannelRuntimeManifest, current: Recipe): Boolean =
        isRuntimeUpdateNewer(
            candidateSeq = candidate.channelSeq,
            candidateId = candidate.id,
            candidateRuntimeName = candidate.runtime.name,
            currentSeq = current.channelSeq.coerceAtLeast(0).toUInt(),
            currentId = current.id,
            currentRuntimeName = current.runtime.name,
        )

    /** Publishes progress at most every 100 ms, with a smoothed rate. */
    private inner class Meter(private val target: RuntimeArtifact) {
        var phase: InstallPhase = InstallPhase.Downloading
            private set
        private var total = 0L
        private var lastPublish = 0L
        private var lastBytes = 0L
        private var lastTime = 0L
        private var rate = 0.0

        fun start(phase: InstallPhase, total: Long, done: Long = 0) {
            this.phase = phase
            this.total = total
            lastBytes = done
            lastTime = System.nanoTime()
            lastPublish = 0
            rate = 0.0
            publish(done)
        }

        fun update(done: Long) {
            val now = System.nanoTime()
            if (now - lastPublish < 100_000_000 && done < total) return
            val dt = (now - lastTime) / 1e9
            if (dt > 0) {
                val instant = (done - lastBytes) / dt
                rate = if (rate == 0.0) instant else rate * 0.8 + instant * 0.2
            }
            lastBytes = done
            lastTime = now
            publish(done)
        }

        private fun publish(done: Long) {
            lastPublish = System.nanoTime()
            _state.value = RuntimeState.Working(target, phase, done, total, rate.toLong())
        }
    }

    internal companion object {
        /** Room for the prefix template to be built on the first launch: Wine copies its system files once. */
        private const val HEADROOM = 768L shl 20

        /** Runs `amphora-core` startup recovery and resolves the initial active recipe + source. */
        internal fun recoverStartup(
            bundled: Recipe,
            paths: AmphoraPaths,
            trustedPublicKeys: Map<String, ByteArray> = ShaderCacheSync.TRUSTED_PUBLIC_KEYS,
        ): Triple<RuntimeStore, Recipe, RuntimeSource> {
            val store = CoreRuntimeBridge.createStore(paths.runtimes, paths.runtimeChannel, bundled, trustedPublicKeys)
            val recovery = runCatching { store.recover() }.getOrNull()
            if (recovery != null && recovery.cleanedEntries > 0u) {
                AmphoraLog.i("runtime-store: startup recovery cleaned ${recovery.cleanedEntries} leftover entry(ies)")
            }
            val active = recovery?.activeChannel
            return if (recovery?.source == RuntimeSourceKind.CHANNEL && active != null) {
                Triple(store, active.toRecipe(bundled), RuntimeSource.Channel)
            } else {
                Triple(store, bundled, RuntimeSource.Bundled)
            }
        }
    }
}

/** Outcome of [RuntimeManager.verify]: whether the installed tree is complete, and what was found. */
public data class VerifyResult(val ok: Boolean, val detail: String)

/** A verified, protocol-compatible runtime update offered by the signed runtime channel. */
public data class RuntimeUpdate(
    val recipeId: String,
    val channelSeq: Int,
    val runtime: RuntimeArtifact,
    val updatedAt: String,
    val notes: String? = null,
)

/** Origin of the currently active runtime recipe. */
public enum class RuntimeSource { Bundled, Channel }

/** Outcome of [RuntimeManager.checkForUpdates]. */
public sealed interface UpdateCheckResult {
    public data class Available(val update: RuntimeUpdate) : UpdateCheckResult

    public data object UpToDate : UpdateCheckResult

    public data class Failed(val status: String) : UpdateCheckResult
}

/** Outcome of [RuntimeManager.applyUpdate] or [RuntimeManager.rollback]. */
public sealed interface RuntimeSwitchResult {
    /** Active recipe switched; observe [RuntimeManager.state] for install progress or instant readiness. */
    public data class Switched(val recipeId: String, val runtimeName: String) : RuntimeSwitchResult

    /** Refused because a session or another runtime operation is active. */
    public data class Busy(val reason: String) : RuntimeSwitchResult

    /** Nothing newer to apply, or already on the bundled runtime. */
    public data class Unavailable(val reason: String) : RuntimeSwitchResult

    /** Failed to verify or activate the target runtime. */
    public data class Failed(val reason: String) : RuntimeSwitchResult
}
