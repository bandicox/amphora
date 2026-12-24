package build.amphora.sdk.session

import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.os.Build
import build.amphora.sdk.R
import build.amphora.sdk.container.PrefixStore
import build.amphora.sdk.engine.Recipe
import build.amphora.sdk.engine.RuntimeManager
import build.amphora.sdk.internal.AmphoraJson
import build.amphora.sdk.internal.AmphoraLog
import build.amphora.sdk.internal.AmphoraPaths
import build.amphora.sdk.internal.container.PrepareStep
import build.amphora.sdk.internal.io.readTextOrNull
import build.amphora.sdk.internal.io.writeTextAtomically
import build.amphora.sdk.internal.sdkString
import build.amphora.sdk.internal.session.LaunchHistory
import build.amphora.sdk.internal.session.LaunchTracker
import build.amphora.sdk.internal.session.SessionActivity
import build.amphora.sdk.internal.session.SessionFinalizer
import build.amphora.sdk.internal.session.SessionLock
import build.amphora.sdk.internal.session.SessionLog
import build.amphora.sdk.internal.session.SessionPlanner
import build.amphora.sdk.internal.session.SessionPreparer
import build.amphora.sdk.internal.session.SessionProblemDetector
import build.amphora.sdk.internal.session.SessionRecord
import build.amphora.sdk.internal.session.SessionRecords
import build.amphora.sdk.internal.session.SessionSpec
import build.amphora.sdk.internal.session.SessionWarmup
import build.amphora.sdk.internal.session.ShaderCacheCoordinator
import build.amphora.sdk.internal.session.WineProcesses
import build.amphora.sdk.internal.session.WineServer
import build.amphora.sdk.library.Game
import build.amphora.sdk.library.GameLibrary
import build.amphora.sdk.logs.LogStore
import java.io.File
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Starts, watches and ends sessions from the app process. A session runs in
 * the `:wine` process ([SessionActivity]); this side only plans it, hands it
 * over, and reads `sessions/current.json` to follow it. The session process
 * can die at any moment (Wine's driver `_exit`s when the desktop goes away),
 * so ending is detected, never announced: whoever looks next finalizes it.
 */
public class SessionController internal constructor(
    private val context: Context?,
    private val paths: AmphoraPaths,
    private val runtime: RuntimeManager,
    private val planner: SessionPlanner,
    private val prefixes: PrefixStore,
    private val library: GameLibrary,
    private val logs: LogStore,
    private val scope: CoroutineScope,
    private val io: CoroutineContext,
    private val recipe: Recipe? = null,
    private val shaderCloudMode: suspend (Game) -> String = { "off" },
    private val isAlive: () -> Boolean = SessionLock(paths.sessionLock)::heldByOther,
    private val startSession: ((SessionSpec) -> Unit)? = null,
    private val resumeSession: () -> Unit = {
        val ctx = requireNotNull(context)
        val options =
            ActivityOptions.makeCustomAnimation(
                ctx,
                R.anim.amphora_session_enter,
                R.anim.amphora_session_hold,
            )
        ctx.startActivity(
            SessionActivity.resumeIntent(ctx).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            options.toBundle(),
        )
    },
    private val killServer: (SessionSpec) -> Unit = WineServer::kill,
    private val killServerForce: (SessionSpec) -> Unit = { spec ->
        WineServer.kill(spec, timeoutSeconds = FORCE_KILL_SERVER_TIMEOUT_S, force = true)
    },
    private val killPid: (Int) -> Unit = android.os.Process::killProcess,
    private val sweepProcesses: suspend (Long, ((String) -> Unit)?) -> Unit = { drainGraceMs, log ->
        if (drainGraceMs > 0) {
            WineProcesses.waitThenSweep(
                context = context,
                prefixRoot = paths.prefixes,
                runtimeRoot = paths.runtimes,
                drainGraceMs = drainGraceMs,
                log = log,
            )
        } else {
            WineProcesses.sweep(
                context = context,
                prefixRoot = paths.prefixes,
                runtimeRoot = paths.runtimes,
                log = log,
            )
        }
    },
    private val clearSessionTask: (() -> Unit)? = null,
    private val detectProblem: (Int, File, ((String) -> Unit)?) -> SessionProblem? = { pid, logFile, log ->
        SessionProblemDetector.detect(context, pid, logFile, log)
    },
    private val reportTimeoutMs: Long = REPORT_TIMEOUT_MS,
    private val endGraceMs: Long = END_GRACE_MS,
    private val killGraceMs: Long = KILL_GRACE_MS,
    private val finalizeDrainMs: Long = FINALIZE_DRAIN_MS,
    private val runtimeSwitchLock: Mutex = Mutex(),
) {
    private val records = SessionRecords(paths.currentSession)
    private val history = LaunchHistory(File(paths.sessions, "launch-history.json"))
    private val dispatch = File(paths.sessions, "dispatch")
    private val lastPlay = File(paths.sessions, "last-play")
    private val shaders =
        ShaderCacheCoordinator(
            paths = paths,
            library = library,
            scope = scope,
            io = io,
            baseUrl = recipe?.shaderCacheUrl,
            installedRuntime = { runtime.current },
            selectedRuntimeForGame = { gameId -> planner.selectedRuntimeForGame(gameId, runtime.current) },
            shaderCloudMode = shaderCloudMode,
            backend = ShaderCacheCoordinator.DefaultBackend(context),
        )
    private val preparer =
        SessionPreparer(
            context = context,
            paths = paths,
            planner = planner,
            prefixes = prefixes,
            logs = logs,
            io = io,
            installedRuntime = { runtime.current },
            shaders = shaders,
        )
    private val finalizer =
        SessionFinalizer(
            library = library,
            finalizeDrainMs = finalizeDrainMs,
            sweepProcesses = sweepProcesses,
            detectProblem = detectProblem,
            shaders = shaders,
            history = history,
        )

    // Lock order: lifecycleLock (serializes launch vs end), then lock (guards observe/records).
    private val lifecycleLock = Mutex()
    private val lock = Mutex()
    private val launching = MutableStateFlow<SessionState.Launching?>(null)
    private val ending = MutableStateFlow(false)
    private val last = MutableStateFlow<EndedSession?>(null)
    private val live = MutableStateFlow<LiveSession?>(null)

    @Volatile
    private var pendingDispatchTitle: String = ""

    /** The launch in progress, followed step by step for its [LaunchEstimate]. */
    @Volatile
    private var tracker: LaunchTracker? = null

    private val ticker =
        flow {
            while (currentCoroutineContext().isActive) {
                val reported = observe()
                emit(reported == null && awaitingReport())
                delay(if (live.value != null) POLL_LIVE_MS else POLL_IDLE_MS)
            }
        }

    /** Polls only while someone is watching. */
    public val state: StateFlow<SessionState> =
        combine(live, launching, ending, last, ticker) { session, starting, isEnding, ended, pending ->
            when {
                session != null ->
                    SessionState.Live(if (isEnding) session.copy(phase = SessionPhase.Ending) else session)
                starting != null -> starting
                pending -> SessionState.Launching(pendingDispatchTitle, LaunchStep.Starting)
                else -> SessionState.Idle(ended)
            }
        }.stateIn(scope, SharingStarted.WhileSubscribed(5_000), SessionState.Idle(null))

    /** Stops [gameId]'s shader-cache uploads and waits for them, e.g. before its cache is deleted. */
    internal suspend fun cancelShaderUploads(gameId: String): Unit = shaders.cancelUploads(gameId)

    /** True while a session is starting, running, or ending. */
    internal suspend fun isBusy(): Boolean =
        launching.value != null || ending.value || observe() != null || awaitingReport()

    private suspend fun awaitingReport(): Boolean = lock.withLock {
        withContext(io) {
            if (isAlive() || paths.currentSession.exists()) return@withContext true
            if (!dispatch.exists()) return@withContext false
            val age = System.currentTimeMillis() - dispatch.lastModified()
            if (age in 0 until DISPATCH_GRACE_MS || !dispatch.delete()) return@withContext true
            // Wine checks this ticket *after* taking the lock. Recheck a concurrent claim
            // after revocation: a late activity either owns the lock or can no longer run.
            isAlive() || paths.currentSession.exists()
        }
    }

    /**
     * Waits for ownership to return to the host, even after its process was restarted.
     * True only for the last finalized play session that actually reached the desktop.
     * False permits scratch cleanup, never a speculative save upload.
     */
    public suspend fun awaitSessionRelease(sessionId: String, gameId: String): Boolean {
        while (isBusy()) delay(POLL_LIVE_MS)
        val ended = last.value
        if (ended != null) {
            return ended.id == sessionId && ended.gameId == gameId && ended.reachedDesktop && !ended.auxiliary
        }
        return withContext(io) { lastPlay.readTextOrNull() == "$sessionId\n$gameId" }
    }

    /** What [launch] would run for [target]; null until the runtime is installed. */
    public suspend fun preview(target: LaunchTarget): LaunchPreview? = preview(target, LaunchExtras.Empty)

    /** What [launch] would run for [target] with [extras]; null until the runtime is installed. */
    public suspend fun preview(target: LaunchTarget, extras: LaunchExtras): LaunchPreview? {
        val installed = runtime.current ?: return null
        val plan = planner.plan(target, installed, extras = extras)
        return LaunchPreview(plan.config, plan.spec.argv(), plan.spec.workingDir, plan.warnings)
    }

    /**
     * When a launch of [target] started now would be expected to show the game, from this
     * device's launch history (see [LaunchEstimate]); null until the runtime is installed. Hosts
     * can show it while their own pre-launch work runs, before [launch] reports its own
     * [SessionState.Launching.estimate].
     */
    public suspend fun estimate(target: LaunchTarget): LaunchEstimate? {
        if (runtime.current == null) return null
        val predicted = predictedSteps(target)
        val now = System.currentTimeMillis()
        return withContext(io) { LaunchTracker(history, gameIdOf(target), predicted, now).estimate(now) }
    }

    /** Plans, prepares and starts a session for [target]; [presentation] says how the host hands over. */
    public suspend fun launch(
        target: LaunchTarget,
        presentation: LaunchPresentation = LaunchPresentation(),
    ): LaunchResult = launch(target, presentation, LaunchExtras.Empty)

    /**
     * Plans, prepares and starts a session for [target] with per-launch [extras]; [presentation]
     * says how the host hands over.
     */
    public suspend fun launch(
        target: LaunchTarget,
        presentation: LaunchPresentation = LaunchPresentation(),
        extras: LaunchExtras,
    ): LaunchResult = launch(target, presentation, extras) {}

    /**
     * [beforeDispatch] can durably associate host resources with the SDK session id before
     * starting its activity. Once dispatched, a report timeout is not evidence of termination.
     */
    public suspend fun launch(
        target: LaunchTarget,
        presentation: LaunchPresentation,
        extras: LaunchExtras,
        beforeDispatch: suspend (sessionId: String) -> Unit,
    ): LaunchResult {
        val displayTitle =
            when (target) {
                is LaunchTarget.Play -> target.game.title
                is LaunchTarget.Tool -> {
                    val toolName = context.sdkString(target.tool.titleRes, target.tool.title)
                    target.game?.let { "$toolName · ${it.title}" } ?: toolName
                }
            }
        val preflightFailure: LaunchResult? =
            runtimeSwitchLock.withLock {
                if (runtime.current == null) return@withLock LaunchResult.RuntimeNotReady
                observe()?.let { return@withLock LaunchResult.Busy(it) }
                if (!launching.compareAndSet(null, SessionState.Launching(displayTitle))) {
                    return@withLock LaunchResult.Failed(
                        context.sdkString(
                            R.string.amphora_err_session_already_starting,
                            "Another session is already starting",
                        ),
                    )
                }
                null
            }
        if (preflightFailure != null) return preflightFailure
        return try {
            lifecycleLock.withLock {
                if (runtime.current == null) return LaunchResult.RuntimeNotReady
                observe()?.let { return LaunchResult.Busy(it) }
                if (awaitingReport()) {
                    return LaunchResult.Failed(
                        context.sdkString(R.string.amphora_err_session_already_starting, "Another session is starting"),
                    )
                }
                // Pre-launch hygiene: sweep any orphaned Wine processes or multi-thread zombie ghosts
                // left by a prior crash/OOM before preparing the prefix or starting the new session.
                lock.withLock {
                    if (!isAlive()) {
                        withContext(io) { sweepProcesses(0L, null) }
                    }
                }
                // Start the session process now, beside the preparer, so it is warm when the activity starts.
                if (startSession == null) context?.let(SessionWarmup::bind)
                val predicted = predictedSteps(target)
                val (launchTracker, initialEstimate) =
                    withContext(io) {
                        val now = System.currentTimeMillis()
                        LaunchTracker(history, gameIdOf(target), predicted, now).let { it to it.estimate(now) }
                    }
                tracker = launchTracker
                launching.update { it?.copy(steps = launchTracker.steps, estimate = initialEstimate) }
                val prepared = preparer.prepare(target, extras, ::step)
                step(LaunchStep.Starting)
                val startingAt = System.currentTimeMillis()
                withContext(io) { launchTracker.recordPreparation() }
                presentation.awaitReadyToPresent?.invoke()
                val spec =
                    prepared.spec.copy(boot = launchTracker.bootForecast(), coverArt = presentation.coverArt()?.path)
                val id = spec.id
                try {
                    pendingDispatchTitle = displayTitle
                    lock.withLock { withContext(io) { writeTextAtomically(dispatch, id) } }
                    beforeDispatch(id)
                    currentCoroutineContext().ensureActive()
                    start(spec, presentation)
                } catch (e: Throwable) {
                    withContext(NonCancellable + io) { dispatch.delete() }
                    throw e
                }
                AmphoraLog.i("session ${spec.id}: ${spec.argv()}")
                // Stay "launching" until the session process reports in, so the UI does not flash idle.
                if (awaitRecord(id)) {
                    live.value?.takeIf { it.id == id }?.let { session ->
                        withContext(io) { history.record(LaunchHistory.Phase.Handoff, session.startedAt - startingAt) }
                    }
                    LaunchResult.Started(id, prepared.warnings)
                } else {
                    LaunchResult.Failed("Session $id did not confirm startup")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AmphoraLog.e("launch failed", e)
            LaunchResult.Failed(e.message ?: e.javaClass.simpleName)
        } finally {
            if (startSession == null) context?.let(SessionWarmup::unbind)
            tracker = null
            launching.value = null
        }
    }

    /** Brings the running session to the front. */
    public fun resume(): Boolean {
        if (live.value == null) return false
        resumeSession()
        return true
    }

    /**
     * Ends the running session: `wineserver -k` first, so Windows programs
     * see a normal termination and the registry is saved; the session process
     * is killed only if it is still there afterwards.
     */
    public suspend fun end() {
        if (withContext(io) { records.read() } == null) return
        if (!ending.compareAndSet(false, true)) return
        try {
            lifecycleLock.withLock {
                val record = withContext(io) { records.read() } ?: return@withLock
                withContext(io) {
                    val sessionLog = SessionLog(File(record.spec.logFile))
                    sessionLog.line("end requested from the app")
                    killServer(record.spec)
                    if (!waitForExit(endGraceMs)) {
                        sessionLog.line("session still alive after wineserver -k; forcing wineserver -k9 and sweep")
                        killServerForce(record.spec)
                        sweepProcesses(0L, sessionLog::line)
                        if (isAlive()) {
                            sessionLog.line("session process still alive, killing pid ${record.pid}")
                            killPid(record.pid)
                            waitForExit(killGraceMs)
                        }
                    }
                }
                observe()
            }
        } finally {
            ending.value = false
        }
    }

    /** Immediately re-checks whether the session process is still alive (used on host return). */
    public suspend fun refresh() {
        observe()
    }

    /** Reads the record, and finalizes it if its process is gone. */
    private suspend fun observe(): LiveSession? = lock.withLock {
        val session =
            withContext(io) {
                val record = records.read() ?: return@withContext null
                if (dispatch.readTextOrNull() == record.spec.id) dispatch.delete()
                if (isAlive()) return@withContext record.toLive()
                withContext(NonCancellable) {
                    val ended = finalizer.finalize(record)
                    // Persist only the identity, never a second copy of the launch environment.
                    runCatching {
                        val play = ended.reachedDesktop && ended.gameId != null && !ended.auxiliary
                        writeTextAtomically(lastPlay, if (play) "${ended.id}\n${ended.gameId}" else "")
                    }.onFailure { AmphoraLog.w("Could not persist session receipt", it) }
                    records.delete()
                    removeSessionTask()
                    last.value = ended
                }
                null
            }
        live.value = session
        session
    }

    /**
     * The session process dies without finishing its activity, so its task
     * stays in recents showing a session that is gone. Remove it.
     */
    private fun removeSessionTask() {
        clearSessionTask?.let {
            it()
            return
        }
        try {
            context?.getSystemService(ActivityManager::class.java)
                ?.appTasks
                ?.filter(SessionActivity::owns)
                ?.forEach { it.finishAndRemoveTask() }
        } catch (e: RuntimeException) {
            AmphoraLog.w("cannot remove the session task", e)
        }
    }

    private fun step(step: LaunchStep) {
        val now = System.currentTimeMillis()
        val current = tracker
        if (current == null) {
            launching.update { it?.copy(step = step) }
            return
        }
        current.enter(step, now)
        val estimate = current.estimate(now)
        launching.update { it?.copy(step = step, steps = current.steps, estimate = estimate) }
    }

    /** The slow preparation steps [target]'s prefix is expected to need, from a read-only peek. */
    private suspend fun predictedSteps(target: LaunchTarget): List<LaunchStep> {
        val installed = runtime.current ?: return emptyList()
        val prefixGame = (target as? LaunchTarget.Play)?.game ?: (target as? LaunchTarget.Tool)?.game
        val selectedRuntime = planner.selectedRuntimeFor(target, installed)
        return try {
            prefixes.pendingSteps(prefixGame?.prefixId ?: Game.DEFAULT_PREFIX, selectedRuntime).map {
                when (it) {
                    PrepareStep.Template -> LaunchStep.Template
                    PrepareStep.Prefix -> LaunchStep.Prefix
                    PrepareStep.Mono -> LaunchStep.Mono
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AmphoraLog.w("could not predict launch steps", e)
            emptyList()
        }
    }

    private fun gameIdOf(target: LaunchTarget): String? = (target as? LaunchTarget.Play)?.game?.id

    private fun start(spec: SessionSpec, presentation: LaunchPresentation) {
        startSession?.let {
            it(spec)
            return
        }
        // Resolved only now: the host may have gone away while the launch was being prepared.
        val hostActivity = presentation.hostActivity
        val floodColor = presentation.floodColor
        val ctx = hostActivity ?: requireNotNull(context)
        val intent =
            SessionActivity.launchIntent(
                context = ctx,
                specJson = AmphoraJson.encodeToString(SessionSpec.serializer(), spec),
                floodColor = floodColor,
                launchStartedAt = presentation.launchStartedAt,
                inHostTask = hostActivity != null,
                continuesHostProgress = floodColor != null && presentation.hostShowsProgress(),
            )
        if (floodColor != null) {
            val options =
                ActivityOptions.makeCustomAnimation(
                    ctx,
                    R.anim.amphora_no_anim,
                    R.anim.amphora_no_anim,
                )
            ctx.startActivity(intent, options.toBundle())
            if (hostActivity != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                @Suppress("DEPRECATION")
                hostActivity.overridePendingTransition(R.anim.amphora_no_anim, R.anim.amphora_no_anim)
            }
        } else {
            val options =
                ActivityOptions.makeCustomAnimation(
                    ctx,
                    R.anim.amphora_session_enter,
                    R.anim.amphora_session_hold,
                )
            ctx.startActivity(intent, options.toBundle())
        }
    }

    private suspend fun awaitRecord(id: String): Boolean {
        val start = System.nanoTime()
        do {
            if (observe()?.id == id) return true
            // Fast-exit: the session confirmed startup, ran, and finalized before this poll tick.
            if (last.value?.id == id) return true
            delay(50)
        } while ((System.nanoTime() - start) / 1_000_000L < reportTimeoutMs)
        AmphoraLog.w("session $id did not confirm startup within ${reportTimeoutMs}ms")
        return false
    }

    private suspend fun waitForExit(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!isAlive()) return true
            delay(100)
        }
        return !isAlive()
    }

    private fun SessionRecord.toLive(): LiveSession = LiveSession(
        id = spec.id,
        title = spec.title,
        gameId = spec.gameId,
        pid = pid,
        startedAt = startedAt,
        phase = phase,
        desktop = desktop,
        logFile = File(spec.logFile),
        executableOverride = spec.executableOverride,
        auxiliary = spec.auxiliary,
    )

    /** Finalizes a session that ended while the app was not running, and sweeps leftover orphans. */
    internal suspend fun housekeeping() {
        logs.prune()
        if (observe() == null && !awaitingReport()) {
            lock.withLock {
                if (launching.value == null && !ending.value && !isAlive()) {
                    withContext(io) { sweepProcesses(0L, null) }
                }
            }
        }
    }

    private companion object {
        const val POLL_LIVE_MS = 1_000L
        const val POLL_IDLE_MS = 2_500L
        const val REPORT_TIMEOUT_MS = 8_000L
        const val DISPATCH_GRACE_MS = 60_000L
        const val END_GRACE_MS = 6_000L
        const val KILL_GRACE_MS = 2_000L
        const val FORCE_KILL_SERVER_TIMEOUT_S = 2L
        const val FINALIZE_DRAIN_MS = 6_000L
    }
}
