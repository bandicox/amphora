package build.amphora.sdk.internal.session

import android.annotation.SuppressLint
import android.content.Context
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.annotation.MainThread
import androidx.annotation.StringRes
import build.amphora.sdk.R
import build.amphora.sdk.internal.AmphoraLog
import build.amphora.sdk.internal.LocaleWrap
import build.amphora.sdk.internal.driver.WineDriver
import build.amphora.sdk.internal.engine.VulkanDriverRouter
import build.amphora.sdk.internal.window.CursorContext
import build.amphora.sdk.internal.window.DriverPort
import build.amphora.sdk.internal.window.ModifierLatch
import build.amphora.sdk.internal.window.PointerDispatcher
import build.amphora.sdk.internal.window.PresentMetrics
import build.amphora.sdk.internal.window.ScaleMode
import build.amphora.sdk.internal.window.SurfaceHost
import build.amphora.sdk.internal.window.TopView
import build.amphora.sdk.internal.window.TouchMode
import build.amphora.sdk.internal.window.TrackpadCursorState
import build.amphora.sdk.internal.window.WinVKey
import build.amphora.sdk.internal.window.WindowTree
import build.amphora.sdk.session.LaunchStep
import build.amphora.sdk.session.SessionPhase
import build.amphora.sdk.settings.Resolution
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** One job owns STOP through CONT, including the dispatcher return where cancellation can win. */
internal class BackgroundPause {
    private val mutex = Mutex()

    suspend fun hold(stop: () -> Set<Int>, resume: (Set<Int>) -> Unit, paused: (Set<Int>) -> Unit) = mutex.withLock {
        var pids = emptySet<Int>()
        try {
            withContext(Dispatchers.IO) { pids = stop() }
            if (pids.isNotEmpty()) {
                paused(pids)
                awaitCancellation()
            }
        } finally {
            // Even a partial STOP (exception before it returned the set) needs a /proc rescan.
            withContext(NonCancellable) {
                withContext(Dispatchers.IO) { resume(pids) }
            }
        }
    }
}

/** Where a session is, as the session process sees it. */
internal enum class Stage(@get:StringRes val labelRes: Int) {
    Driver(R.string.amphora_stage_driver),
    Launch(R.string.amphora_stage_launch),
    Desktop(R.string.amphora_stage_desktop),
    GameWindow(R.string.amphora_stage_game),
    Running(R.string.amphora_stage_running),
    Ending(R.string.amphora_stage_ending),
    Failed(R.string.amphora_stage_failed),
    ;

    val booting: Boolean get() = this == Driver || this == Launch || this == Desktop || this == GameWindow
}

/** In-session performance HUD level ("display.hud"). */
internal enum class HudMode(val key: String) {
    Off("off"),
    Mini("mini"),
    Fps("fps"),
    Detail("detail"),
    ;

    /** Cycles through the visible HUD tiers when the user taps the HUD directly. */
    fun nextActive(): HudMode = when (this) {
        Off -> Mini
        Mini -> Fps
        Fps -> Detail
        Detail -> Mini
    }

    companion object {
        fun of(key: String): HudMode = entries.firstOrNull { it.key == key } ?: Off
    }
}

/** Corner where the performance HUD snaps when chosen from the session menu. */
internal enum class HudCorner {
    TopLeft,
    TopRight,
    BottomLeft,
    BottomRight,
}

/** Performance HUD background opacity preset. */
internal enum class HudOpacity(val key: String, val bgAlpha: Float, val borderAlpha: Float, val label: String) {
    Ghost("ghost", 0.50f, 0.45f, "50%"),
    Balanced("balanced", 0.87f, 0.80f, "85%"),
    Solid("solid", 0.94f, 1.0f, "95%"),
    ;

    companion object {
        fun of(key: String?): HudOpacity = entries.firstOrNull { it.key == key } ?: Balanced
    }
}

/** On-screen virtual gamepad sizing multiplier. */
internal enum class GamepadScale(val factor: Float) {
    Compact(0.85f),
    Standard(1.0f),
    Large(1.15f),
}

/**
 * On-screen virtual gamepad strength preset. The overlay is glass ([OverlayPalette] tints its body
 * at a fraction of this), so even the strongest tier keeps the game visible through the keys.
 */
internal enum class GamepadOpacity(val surfaceAlpha: Float, val label: String) {
    Subtle(0.35f, "35%"),
    Balanced(0.55f, "55%"),
    Bold(0.75f, "75%"),
}

internal data class SessionUi(
    val title: String,
    val gameId: String? = null,
    val iconPath: String? = null,
    val exePath: String? = null,
    /** The host's cover image for the game, preferred over the one found next to [exePath]. */
    val coverArtPath: String? = null,
    val isGame: Boolean = true,
    val stage: Stage,
    val startedAt: Long,
    /** When the user tapped launch, so the boot timer runs on from the tap; [startedAt] when unknown. */
    val launchedAt: Long = startedAt,
    /** The preparation steps the launch ran before this process started, shown as done. */
    val prepSteps: List<LaunchStep> = emptyList(),
    /** Expected time from [startedAt] to the game's first frame; 0 when unknown. */
    val bootEstimateMs: Long = 0L,
    /** [bootEstimateMs] came from this device's history rather than defaults. */
    val estimateMeasured: Boolean = false,
    /** The launch included one-time setup (Windows environment or the game's prefix). */
    val firstLaunch: Boolean = false,
    val desktop: Resolution,
    val scale: ScaleMode,
    val hud: HudMode = HudMode.Off,
    val hudCorner: HudCorner = HudCorner.TopRight,
    val hudOpacity: HudOpacity = HudOpacity.Balanced,
    val hudLocked: Boolean = false,
    val touchMode: TouchMode = TouchMode.Direct,
    val overlayMode: VirtualOverlayMode = VirtualOverlayMode.Off,
    val overlayPeekHidden: Boolean = false,
    val kbmPresetId: String = KbmPresets.RTS_ID,
    val kbmOverrides: Map<String, String> = emptyMap(),
    val gamepadKbmActive: Boolean = false,
    val cursorHidden: Boolean = false,
    val gamepadScale: GamepadScale = GamepadScale.Standard,
    val gamepadOpacity: GamepadOpacity = GamepadOpacity.Balanced,
    val physicalGamepads: Int = 0,
    val thermalStatus: Int = 0,
    val dpi: Int,
    val runtime: String,
    val graphicsStack: String = "Turnip UBWC · SurfaceControl",
    val syncAudioStack: String = "Android fsync · AAudio",
    val logFile: File,
    val runningSince: Long? = null,
    val failure: String? = null,
    val menuOpen: Boolean = false,
    val menuHandleVisible: Boolean = true,
    val screenBrightness: Float = -1f,
    val trackpadGuideVisible: Boolean = false,
) {
    val virtualGamepad: Boolean get() = overlayMode == VirtualOverlayMode.Gamepad
    val overlayVisible: Boolean get() = stage != Stage.Running || menuOpen || trackpadGuideVisible
    val virtualGamepadVisible: Boolean
        get() = stage == Stage.Running && !menuOpen && !trackpadGuideVisible && !overlayPeekHidden &&
            overlayMode == VirtualOverlayMode.Gamepad
    val kbmOverlayVisible: Boolean
        get() = stage == Stage.Running && !menuOpen && !trackpadGuideVisible && !overlayPeekHidden &&
            overlayMode == VirtualOverlayMode.Kbm

    fun effectiveKbmPreset(): KbmPreset = KbmBindings.apply(KbmPresets.resolveOrDefault(kbmPresetId), kbmOverrides)
}

/**
 * The session, inside the `:wine` process: loads the driver, starts Wine,
 * builds the window tree and keeps `sessions/current.json` up to date. One
 * per process, outliving activity instances; the activity only lends it a
 * [SurfaceHost] to show the desktop in.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal object SessionHost : WindowTree.Events {
    private val scope = MainScope()

    /** Record writes, in order and off the main thread. */
    private val writer = Dispatchers.IO.limitedParallelism(1)

    private val _ui = MutableStateFlow<SessionUi?>(null)
    val ui: StateFlow<SessionUi?> = _ui.asStateFlow()

    private val _pointerCapture = MutableStateFlow(false)
    val pointerCapture: StateFlow<Boolean> = _pointerCapture.asStateFlow()

    private val _trackpadCursor = MutableStateFlow(TrackpadCursorState(0f, 0f))
    val trackpadCursor: StateFlow<TrackpadCursorState> = _trackpadCursor.asStateFlow()

    private val _radialMenu = MutableStateFlow<RadialMenuUiState?>(null)
    val radialMenu: StateFlow<RadialMenuUiState?> = _radialMenu.asStateFlow()

    private val _modifierLatches = MutableStateFlow<Map<Int, ModifierLatch>>(emptyMap())
    val modifierLatches: StateFlow<Map<Int, ModifierLatch>> = _modifierLatches.asStateFlow()

    private val _keyboardToggle = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val keyboardToggle: SharedFlow<Unit> = _keyboardToggle.asSharedFlow()

    var spec: SessionSpec? = null
        private set

    @SuppressLint("StaticFieldLeak")
    private var appContext: Context? = null

    // Built on the application context: the views outlive activity instances.
    @SuppressLint("StaticFieldLeak")
    private var tree: WindowTree? = null
    private var wine: java.lang.Process? = null

    // Read by writeRecord() and kept @Volatile so R8 cannot eliminate it in release builds.
    @Volatile
    private var sessionLock: SessionLock? = null

    @Volatile
    private var exiting = false
    private var records: SessionRecords? = null
    private var log: SessionLog? = null

    @SuppressLint("StaticFieldLeak")
    private var audio: SessionAudio? = null

    @SuppressLint("StaticFieldLeak")
    private var network: SessionNetwork? = null

    @SuppressLint("StaticFieldLeak")
    private var gamepad: SessionGamepad? = null

    @SuppressLint("StaticFieldLeak")
    private var clipboard: SessionClipboard? = null

    @SuppressLint("StaticFieldLeak")
    private var perf: SessionPerformance? = null
    private var diagnostics: SessionDiagnostics? = null
    private var diagnosticsJob: Job? = null

    // Lent by the activity between attach() and detach().
    @SuppressLint("StaticFieldLeak")
    private var surface: SurfaceHost? = null
    private var onExit: (() -> Unit)? = null
    private var phase = SessionPhase.Starting
    private var desktopSize: String? = null
    private var appContentReady = false
    private var hasClientSurface = false
    private var contentFrameSeen = false
    private var bootRevealJob: Job? = null
    private var contentSettleJob: Job? = null
    private var startedAt = 0L
    private var heartbeat: Job? = null
    private var endVeil: CompletableDeferred<Unit>? = null
    private var exitStopped: CompletableDeferred<Unit>? = null
    private var activityStarted = false
    private var autoVirtualGamepad = false
    private var autoVirtualKbm = false
    private var kbmEngine: GamepadToKbmEngine? = null
    private var kbmTicker: GamepadToKbmTicker? = null
    private var backgroundPauseJob: Job? = null
    private val backgroundPause = BackgroundPause()
    private var suspendedPids: Set<Int> = emptySet()
    private val presentDrainBuf = LongArray(128)

    // Steady-state 3D pacing and battery telemetry, snapshotted into the record for the app's end-of-session log line.
    private val pacing = FramePacingTracker()
    private var pacingJob: Job? = null
    private var pacingVersion = -1L
    private var pacingLine: String? = null

    val active: Boolean get() = spec != null

    /** The view keys and the soft keyboard go to. */
    val focusTarget: View? get() = tree?.focusTarget

    /** Turns the desktop into a text editor for the soft keyboard, or back. Returns the view to restart input on. */
    @MainThread
    fun softKeyboard(on: Boolean): View? {
        val tree = tree ?: return null
        tree.softKeyboard = on
        return tree.focusTarget
    }

    @MainThread
    fun attach(surface: SurfaceHost, onExit: () -> Unit) {
        this.surface = surface
        this.onExit = onExit
        surface.mode = _ui.value?.scale ?: ScaleMode.Fit
        surface.letterboxTouchHandler = { event -> tree?.handleLetterboxTouch(event, surface.transform) ?: false }
        tree?.top?.let(surface::show)
        audio?.onForeground()
    }

    @MainThread
    fun presentMetrics(): PresentMetrics {
        drainPresents()
        return surface?.presentMetrics() ?: PresentMetrics.Idle
    }

    /** Moves queued native 3D present timestamps into the pacing tracker and, if [toHud], the HUD's tracker. */
    @MainThread
    private fun drainPresents(toHud: Boolean = true) {
        val drained = WineDriver.drainPresents(presentDrainBuf)
        if (drained == 0) return
        pacing.recordPresents(presentDrainBuf, drained)
        if (appContentReady && !contentFrameSeen) {
            contentFrameSeen = true
            val first3d = diagnostics?.timeline?.markFirst3d() == true
            if (first3d && _ui.value?.stage == Stage.Running) {
                val diag = diagnostics
                if (diag != null) {
                    val thermal = perf?.thermalStatus ?: 0
                    scope.launch(Dispatchers.IO) { diag.onBootMilestone(thermal, hasFirst3d = true) }
                }
            }
            if (desktopSize != null && _ui.value?.stage?.booting == true) {
                scheduleContentReveal(CONTENT_SETTLE_GDI_MS)
            }
        }
        val host = surface?.takeIf { toHud } ?: return
        for (i in 0 until drained) host.recordPresent(presentDrainBuf[i])
    }

    /**
     * Drains presents often enough that the driver's 128-entry ring never overflows (up to 256 FPS),
     * HUD or not, and samples the battery while 3D frames are flowing.
     */
    private fun startPacing(context: Context) {
        if (!WineDriver.supportsNativePresents()) return
        pacingJob =
            scope.launch {
                var lastBatteryNs = 0L
                while (isActive) {
                    delay(PACING_DRAIN_MS)
                    drainPresents()
                    val now = System.nanoTime()
                    val lastPresent = pacing.lastPresentNs
                    if (lastPresent == 0L || now - lastPresent > PACING_ACTIVE_NS) continue
                    if (now - lastBatteryNs < PACING_BATTERY_NS) continue
                    lastBatteryNs = now
                    val battery = withContext(Dispatchers.IO) { readBatteryTelemetry(context) }
                    pacing.recordBattery(System.nanoTime(), battery.powerWatts, battery.tempC, battery.onAc)
                    perf?.pollHeadroom()
                }
            }
    }

    @MainThread
    private fun pacingSummaryLine(): String? {
        if (pacing.version != pacingVersion) {
            pacingVersion = pacing.version
            pacingLine = pacing.summary(FramePacingTracker.MIN_SUMMARY_FRAMES)?.toLogLine()
        }
        return pacingLine
    }

    @MainThread
    fun onForeground() {
        audio?.onForeground()
        syncGamepadKbmRouting()
    }

    @MainThread
    fun onActivityStarted() {
        activityStarted = true
        resumeBackgrounded()
        syncGamepadKbmRouting()
    }

    @MainThread
    fun onActivityStopped() {
        activityStarted = false
        pacing.breakContinuity()
        releaseInputs()
        exitStopped?.complete(Unit)
        scheduleBackgroundPause()
    }

    @MainThread
    private fun scheduleBackgroundPause() {
        val currentSpec = spec ?: return
        if (!currentSpec.backgroundPause || exiting || _ui.value?.stage != Stage.Running) return
        if (backgroundPauseJob?.isActive == true) return
        val previous = backgroundPauseJob
        backgroundPauseJob =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                withContext(NonCancellable) { previous?.join() }
                try {
                    delay(BACKGROUND_PAUSE_DELAY_MS)
                    if (activityStarted || exiting || _ui.value?.stage != Stage.Running) return@launch
                    val prefixDir = File(currentSpec.prefixDir)
                    val runtimeRoot = runtimeRootOf(currentSpec)
                    backgroundPause.hold(
                        stop = { WineProcesses.suspendSession(appContext, prefixDir, runtimeRoot) },
                        resume = { pids -> WineProcesses.resumeSession(pids, appContext, prefixDir, runtimeRoot) },
                    ) { pids ->
                        suspendedPids = pids
                        perf?.setPaused()
                        log?.line("background pause: suspended ${pids.size} Wine process(es)")
                    }
                } finally {
                    if (suspendedPids.isNotEmpty()) {
                        suspendedPids = emptySet()
                        pacing.breakContinuity()
                        if (!exiting && _ui.value?.stage == Stage.Running) perf?.setPlaying()
                        log?.line("background pause: resumed")
                    }
                }
            }
    }

    @MainThread
    private fun resumeBackgrounded() {
        backgroundPauseJob?.cancel()
    }

    @MainThread
    fun releasePointers() {
        releaseInputs()
    }

    @MainThread
    fun detach(surface: SurfaceHost) {
        if (this.surface !== surface) return
        surface.letterboxTouchHandler = null
        surface.clear()
        this.surface = null
        onExit = null
    }

    /** Starts the session described by [spec]. Once per process. */
    @MainThread
    fun begin(context: Context, spec: SessionSpec, screenWidth: Int, screenHeight: Int, launchedAt: Long? = null) {
        check(this.spec == null) { "session already running in this process" }
        val app = context.applicationContext
        val strings = LocaleWrap.wrap(app)
        this.appContext = app
        this.spec = spec
        appContentReady = false
        hasClientSurface = false
        contentFrameSeen = false
        autoVirtualGamepad = false
        bootRevealJob?.cancel()
        bootRevealJob = null
        contentSettleJob?.cancel()
        contentSettleJob = null
        startedAt = System.currentTimeMillis()
        val log = SessionLog(File(spec.logFile)).also { this.log = it }
        val timeline = BootTimeline(spec.prepTimings).apply { markBegin() }
        val diag =
            SessionDiagnostics(
                hostPackage = app.packageName,
                log = log::line,
                timeline = timeline,
                readVramMiB = WineDriver::vramStatsMiB,
                readRenderInfo = WineDriver::renderInfo,
                expectedPanvkPath =
                    spec.env["WINE_ANDROID_VULKAN_HAL"]?.takeIf { VulkanDriverRouter.isPanvkHal(it) },
            )
        diagnostics = diag
        diagnosticsJob?.cancel()
        diagnosticsJob = null
        SessionService.start(app)
        audio = SessionAudio(app, log::line).also { it.acquire() }
        network = SessionNetwork(app, SessionNetwork.resolvFile(File(spec.prefixDir)), log::line).also { it.start() }
        val desktop = spec.desktop
        val scale = ScaleMode.of(spec.scale)
        val hud = HudMode.of(spec.hud)
        val touchMode = TouchMode.of(spec.touchMode)
        val explicitPreset = KbmPresets.byId(spec.kbmPreset)
        val initialPreset = explicitPreset ?: KbmPresets.RtsBuilder
        val wantGamepadKbm =
            when (GamepadMode.of(spec.gamepadMode)) {
                GamepadMode.Kbm -> true
                GamepadMode.Native -> false
                GamepadMode.Auto -> explicitPreset != null
            }
        _trackpadCursor.value = TrackpadCursorState(desktop.width / 2f, desktop.height / 2f)
        _radialMenu.value = null
        _modifierLatches.value = emptyMap()
        val tuDebug = spec.env["TU_DEBUG"].orEmpty()
        val graphicsStack =
            if (VulkanDriverRouter.isWrapperHal(spec.env["WINE_ANDROID_VULKAN_HAL"])) {
                "Vulkan Wrapper · SurfaceControl"
            } else if (VulkanDriverRouter.isPanvkHal(spec.env["WINE_ANDROID_VULKAN_HAL"])) {
                "PanVK selected · SurfaceControl"
            } else if (tuDebug.contains("noubwc", ignoreCase = true)) {
                "Turnip · SurfaceControl"
            } else {
                "Turnip UBWC · SurfaceControl"
            }
        val syncStack = if (spec.env["WINEFSYNC"] == "0") "wineserver" else "Android fsync"
        val syncAudioStack = "$syncStack · AAudio"
        val uxPrefs = SessionUxPrefs.of(app)
        OverlayLayouts.attach(uxPrefs, spec.gameId)
        val initialKbmOverrides = KbmBindings.decode(
            uxPrefs.kbmBindings(KbmBindings.scopeKey(spec.gameId, initialPreset.id)),
        )
        val effectiveInitialPreset = KbmBindings.apply(initialPreset, initialKbmOverrides)
        val menuHandleVisible = uxPrefs.menuHandleVisible
        val hudOpacity = uxPrefs.hudOpacity
        val hudLocked = uxPrefs.hudLocked
        _ui.value =
            SessionUi(
                title = spec.title,
                gameId = spec.gameId,
                iconPath = spec.iconPath,
                exePath = spec.exePath,
                coverArtPath = spec.coverArt,
                isGame = spec.gameId != null,
                stage = Stage.Driver,
                startedAt = startedAt,
                launchedAt = launchedAt?.takeIf { it in (startedAt - MAX_LAUNCH_LEAD_MS)..startedAt } ?: startedAt,
                prepSteps = spec.boot.prepSteps.mapNotNull { name ->
                    LaunchStep.entries.firstOrNull { it.name == name }
                },
                bootEstimateMs = spec.boot.bootMs,
                estimateMeasured = spec.boot.measured,
                firstLaunch = spec.boot.firstLaunch,
                desktop = desktop,
                scale = scale,
                hud = hud,
                hudOpacity = hudOpacity,
                hudLocked = hudLocked,
                touchMode = touchMode,
                kbmPresetId = initialPreset.id,
                kbmOverrides = initialKbmOverrides,
                gamepadKbmActive = wantGamepadKbm,
                dpi = spec.dpi,
                runtime = spec.runtimeName,
                graphicsStack = graphicsStack,
                syncAudioStack = syncAudioStack,
                logFile = File(spec.logFile),
                menuHandleVisible = menuHandleVisible,
            )
        surface?.mode = scale
        log.line("session process pid ${Process.myPid()}, screen ${screenWidth}x$screenHeight, desktop $desktop")

        scope.launch {
            val lock = SessionLock(File(spec.lockFile))
            val sessionRecords = SessionRecords(File(spec.recordFile))
            val initialRecord =
                SessionRecord(
                    spec = spec,
                    pid = Process.myPid(),
                    startedAt = startedAt,
                    lastSeen = System.currentTimeMillis(),
                    phase = phase,
                    desktop = desktopSize,
                    presents = pacing.totalPresents,
                    pacing = pacingSummaryLine(),
                    diagnostics = diagnostics?.summaryLines().orEmpty(),
                )
            try {
                withContext(Dispatchers.IO) {
                    lock.hold()
                    if (File(File(spec.lockFile).parentFile, "dispatch").readText() != spec.id) {
                        throw IOException("Session dispatch superseded")
                    }
                    sessionRecords.writeOrThrow(initialRecord)
                }
            } catch (e: IOException) {
                lock.close()
                return@launch fail(strings.getString(R.string.amphora_err_lock_session, e.message ?: ""), e)
            }
            sessionLock = lock
            records = sessionRecords
            heartbeat =
                scope.launch {
                    while (isActive) {
                        delay(HEARTBEAT_MS)
                        writeRecord()
                    }
                }

            try {
                withContext(Dispatchers.IO) { WineDriver.load(File(spec.unixLibDir)) }
            } catch (e: UnsatisfiedLinkError) {
                return@launch fail(strings.getString(R.string.amphora_err_load_driver, e.message ?: ""), e)
            } catch (e: SecurityException) {
                return@launch fail(strings.getString(R.string.amphora_err_load_driver, e.message ?: ""), e)
            }
            val prewarmJob = scope.launch(Dispatchers.IO) { WineServer.prewarm(spec) }
            timeline.markDriverLoaded()
            val tree =
                WindowTree(
                    context.applicationContext,
                    DriverPort.Native,
                    desktop.width,
                    desktop.height,
                    this@SessionHost,
                    spec.frameRate.toIntOrNull(),
                )
            this@SessionHost.tree = tree
            tree.touchMode = _ui.value?.touchMode ?: touchMode
            tree.setRtsCameraButton(initialPreset.cameraDragButton)
            val engine =
                GamepadToKbmEngine(
                    desktopWidth = desktop.width,
                    desktopHeight = desktop.height,
                    sink = gamepadKbmSink,
                    isCursorHidden = { _ui.value?.cursorHidden == true },
                    preset = effectiveInitialPreset,
                )
            kbmEngine = engine
            kbmTicker = GamepadToKbmTicker { dt, nowMs -> engine.tick(dt, nowMs) }
            val ipcSocket =
                "amphora-wine-${context.packageName}-${Process.myPid()}".takeIf { name ->
                    try {
                        Os.setenv(IPC_SOCKET_ENV, name, true)
                        true
                    } catch (e: ErrnoException) {
                        AmphoraLog.w("failed to set $IPC_SOCKET_ENV", e)
                        false
                    }
                }
            WineDriver.start(tree)
            startPacing(app)
            clipboard = SessionClipboard(app, log::line).also { it.start() }
            perf =
                SessionPerformance(
                    context = app,
                    log = log::line,
                    onThermalChanged = { status -> _ui.update { it?.copy(thermalStatus = status) } },
                ).also { it.start() }
            startDiagnostics(diag)
            gamepad =
                SessionGamepad(
                    context = app,
                    log = log::line,
                    onPhysicalCountChanged = { count ->
                        _ui.update { it?.copy(physicalGamepads = count) }
                        syncGamepadKbmRouting()
                        if (count > 0 && (autoVirtualGamepad || autoVirtualKbm)) {
                            scope.launch {
                                if (autoVirtualGamepad) {
                                    autoVirtualGamepad = false
                                    disconnectVirtualGamepad(OVERLAY_GAMEPAD_ID)
                                    _ui.update { it?.copy(overlayMode = VirtualOverlayMode.Off) }
                                    log.line("input: hid auto virtual gamepad (physical gamepad connected)")
                                } else if (autoVirtualKbm) {
                                    autoVirtualKbm = false
                                    kbmOverlayActions.onReleaseOverlay()
                                    _radialMenu.value = null
                                    _ui.update { it?.copy(overlayMode = VirtualOverlayMode.Off) }
                                    log.line("input: hid auto KBM overlay (physical gamepad connected)")
                                }
                            }
                        }
                    },
                    onMenuChord = ::toggleMenu,
                ).also { pad ->
                    if (wantGamepadKbm) {
                        pad.setKbmInterception { st -> kbmEngine?.onStateChanged(st) }
                    }
                    pad.start()
                }
            syncGamepadKbmRouting()
            if (spec.preferVirtualGamepad && (_ui.value?.physicalGamepads ?: 0) == 0) {
                if (connectVirtualGamepad(
                        OVERLAY_GAMEPAD_ID,
                        OVERLAY_GAMEPAD_NAME,
                        hasRumble =
                        gamepad?.hasDeviceVibrator == true,
                    )
                ) {
                    autoVirtualGamepad = true
                    _ui.update { it?.copy(overlayMode = VirtualOverlayMode.Gamepad) }
                    log.line("input: auto-enabled virtual gamepad (full controller support, no physical gamepad)")
                }
            } else if (explicitPreset != null && (_ui.value?.physicalGamepads ?: 0) == 0) {
                autoVirtualKbm = true
                _ui.update { it?.copy(overlayMode = VirtualOverlayMode.Kbm, kbmPresetId = explicitPreset.id) }
                log.line("input: auto-enabled KBM overlay (preset=${explicitPreset.id}, no physical gamepad)")
            }
            if (exiting || _ui.value?.stage == Stage.Ending || _ui.value?.stage == Stage.Failed) {
                prewarmJob.cancel()
                return@launch
            }
            stage(Stage.Launch)
            prewarmJob.join()

            val process =
                try {
                    withContext(Dispatchers.IO) { startWine(spec, ipcSocket) }
                } catch (e: IOException) {
                    return@launch fail(strings.getString(R.string.amphora_err_start_wine, e.message ?: ""), e)
                } catch (e: IllegalArgumentException) {
                    return@launch fail(strings.getString(R.string.amphora_err_start_wine, e.message ?: ""), e)
                }
            // Assign wine BEFORE checking Ending so an overlapping end() never leaves an orphan handle.
            wine = process
            if (exiting || _ui.value?.stage == Stage.Ending) {
                runCatching { process.destroyForcibly() }
                return@launch
            }
            log.line("wine started")
            timeline.markWineStarted()
            if (_ui.value?.stage == Stage.Launch) stage(Stage.Desktop)
            val code = withContext(Dispatchers.IO) { process.waitFor() }
            onWineExited(code)
        }
    }

    private fun startWine(spec: SessionSpec, ipcSocket: String?): java.lang.Process = ProcessBuilder(spec.argv())
        .directory(File(spec.workingDir))
        .redirectErrorStream(true)
        .redirectOutput(ProcessBuilder.Redirect.appendTo(File(spec.logFile)))
        .apply {
            environment().putAll(spec.env)
            environment()[WineProcesses.SESSION_ID_ENV] = spec.id
            if (ipcSocket != null) environment()[IPC_SOCKET_ENV] = ipcSocket
        }.start()

    private suspend fun onWineExited(code: Int) {
        log?.line("wine exited with code $code")
        val stage = _ui.value?.stage
        if (stage != null && stage.booting) {
            val message =
                appContext?.let { LocaleWrap.wrap(it).getString(R.string.amphora_err_wine_exited_early, code) }
                    ?: "Wine exited (code $code) before showing a desktop. Check the log for details."
            fail(message, null)
            return
        }
        // Wait for wineserver to flush dirty registry hives and exit cleanly before cleaning up.
        val currentSpec = spec
        val flushed = currentSpec?.let { s ->
            withContext(Dispatchers.IO) { WineServer.wait(s, timeoutSeconds = SERVER_WAIT_TIMEOUT_S) }
        } ?: true
        if (!flushed) {
            log?.line("wineserver still running ${SERVER_WAIT_TIMEOUT_S}s after wine exited; cleaning up and exiting")
            withContext(Dispatchers.IO) {
                WineProcesses.sweep(
                    context = appContext,
                    prefixRoot = File(currentSpec.prefixDir),
                    runtimeRoot = runtimeRootOf(currentSpec),
                    log = log?.let { l -> { msg -> l.line(msg) } },
                )
            }
        }
        exit()
    }

    // WindowTree.Events

    override fun onDesktop(view: TopView) {
        surface?.show(view)
        spec?.let { WineDriver.wine_config_changed(it.dpi) }
    }

    override fun onDesktopSized(width: Int, height: Int) {
        desktopSize = "${width}x$height"
        kbmEngine?.resize(width, height)
        diagnostics?.timeline?.markDesktop()
        if (phase == SessionPhase.Starting) phase = SessionPhase.Running
        log?.line("desktop ${width}x$height")
        val waitForGame = spec?.gameId != null && !appContentReady
        _ui.update {
            if (it == null) return@update null
            val nextStage =
                when {
                    !it.stage.booting -> it.stage
                    waitForGame -> Stage.GameWindow
                    else -> Stage.Running
                }
            it.copy(
                stage = nextStage,
                desktop = Resolution(width, height),
                runningSince =
                if (nextStage == Stage.Running) it.runningSince ?: System.currentTimeMillis() else it.runningSince,
            )
        }
        if (waitForGame && bootRevealJob == null) {
            bootRevealJob =
                scope.launch {
                    delay(APP_CONTENT_TIMEOUT_MS)
                    if (!appContentReady) {
                        log?.line("app window timeout; revealing desktop")
                        revealRunning()
                    }
                }
        } else if (!waitForGame) {
            perf?.setPlaying()
        }
        writeRecord()
    }

    override fun onAppContentReady() {
        if (appContentReady) return
        appContentReady = true
        diagnostics?.timeline?.markAppWindow()
        bootRevealJob?.cancel()
        bootRevealJob = null
        log?.line("app window ready")
        if (desktopSize != null) {
            // When wineandroid.so reports the first 3D frame directly, wait for it (with a safe
            // fallback cap) so BootScreen opens onto a real rendered frame instead of a blank
            // loading window (e.g. games that unpack archives on the UI thread after creating GL).
            val settleMs =
                when {
                    contentFrameSeen -> CONTENT_SETTLE_GDI_MS
                    hasClientSurface && WineDriver.supportsNativePresents() -> CONTENT_SETTLE_3D_NATIVE_MS
                    hasClientSurface -> CONTENT_SETTLE_3D_MS
                    else -> CONTENT_SETTLE_GDI_FALLBACK_MS
                }
            scheduleContentReveal(settleMs)
        }
    }

    private fun scheduleContentReveal(delayMs: Long) {
        contentSettleJob?.cancel()
        contentSettleJob =
            scope.launch {
                delay(delayMs)
                revealRunning()
            }
    }

    private fun revealRunning() {
        _ui.update {
            if (it == null || !it.stage.booting) return@update it
            it.copy(
                stage = Stage.Running,
                runningSince = it.runningSince ?: System.currentTimeMillis(),
            )
        }
        if (_ui.value?.stage == Stage.Running) {
            perf?.setPlaying()
            syncGamepadKbmRouting()
            val diag = diagnostics
            if (diag != null && diag.timeline.markRunning()) {
                val thermal = perf?.thermalStatus ?: 0
                val hasFirst3d = contentFrameSeen
                scope.launch(Dispatchers.IO) { diag.onBootMilestone(thermal, hasFirst3d = hasFirst3d) }
                // The boot time goes into the record now, not at the next heartbeat.
                writeRecord()
            }
        }
    }

    override fun onPointerCapture(capture: Boolean) {
        log?.line("pointer capture=$capture")
        _pointerCapture.value = capture
    }

    override fun onGamepadRumble(id: Int, lowFreq: Int, highFreq: Int, durationMs: Int) {
        gamepad?.onRumble(id, lowFreq, highFreq, durationMs)
    }

    override fun onFramePresented() {
        if (!WineDriver.supportsNativePresents()) surface?.recordPresent()
        // Ignore desktop background repaints before an application window or 3D surface exists,
        // otherwise a pre-launch explorer.exe paint would prematurely dismiss the boot veil.
        if (!appContentReady) return
        if (!contentFrameSeen) {
            contentFrameSeen = true
            val first3d = diagnostics?.timeline?.markFirst3d() == true
            if (first3d && _ui.value?.stage == Stage.Running) {
                val diag = diagnostics
                if (diag != null) {
                    val thermal = perf?.thermalStatus ?: 0
                    scope.launch(Dispatchers.IO) { diag.onBootMilestone(thermal, hasFirst3d = true) }
                }
            }
            if (desktopSize != null && _ui.value?.stage?.booting == true) {
                scheduleContentReveal(CONTENT_SETTLE_GDI_MS)
            }
        }
    }

    override fun onSetClipboardText(text: String) {
        clipboard?.onWineClipboardChanged(text)
    }

    @MainThread
    fun onWindowFocused() {
        clipboard?.syncFromAndroid()
        syncGamepadKbmRouting()
    }

    override fun onPresentMetricsReset() {
        drainPresents(toHud = false)
        pacing.breakContinuity()
        surface?.resetPresentMetrics()
        hasClientSurface = true
        if (_ui.value?.stage?.booting == true) {
            contentFrameSeen = false
            if (appContentReady && desktopSize != null) {
                val settleMs =
                    if (WineDriver.supportsNativePresents()) CONTENT_SETTLE_3D_NATIVE_MS else CONTENT_SETTLE_3D_MS
                scheduleContentReveal(settleMs)
            }
        }
    }

    override fun onTrackpadCursor(state: TrackpadCursorState) {
        _trackpadCursor.value = state
    }

    override fun onCursorContext(context: CursorContext) {
        _ui.update { ui ->
            if (ui == null || ui.cursorHidden == context.hidden) ui else ui.copy(cursorHidden = context.hidden)
        }
    }

    override fun onCursorPosChanged(x: Int, y: Int) {
        kbmEngine?.syncCursorPos(x, y)
    }

    override fun onModifierLatches(latches: Map<Int, ModifierLatch>) {
        _modifierLatches.value = latches
    }

    override fun onThreeFingerTap() {
        _keyboardToggle.tryEmit(Unit)
    }

    /** Actions shared by the Virtual KBM docks. */
    val kbmOverlayActions: KbmOverlayActions =
        object : KbmOverlayActions {
            override fun onKeyDown(vkey: Int, source: String) {
                tree?.vkeyDown(vkey, source)
            }

            override fun onKeyUp(vkey: Int, source: String) {
                tree?.vkeyUp(vkey, source)
            }

            override fun onComboDown(vkeys: List<Int>, source: String) {
                tree?.comboDown(vkeys, source)
            }

            override fun onComboUp(vkeys: List<Int>, source: String) {
                tree?.comboUp(vkeys, source)
            }

            override fun onTapCombo(vkeys: List<Int>) {
                tree?.tapVKeyCombo(vkeys)
            }

            override fun onCycleModifier(vkey: Int) {
                tree?.cycleModifierLatch(vkey)
            }

            override fun onCameraButtonDown(button: Int) {
                tree?.pointerButtonDown(button, PointerDispatcher.SOURCE_KBM_OVERLAY)
            }

            override fun onCameraButtonUp(button: Int) {
                tree?.pointerButtonUp(button, PointerDispatcher.SOURCE_KBM_OVERLAY)
            }

            override fun onCameraTap(button: Int) {
                tree?.pointerTap(button, PointerDispatcher.SOURCE_KBM_OVERLAY)
            }

            override fun onCameraMoveRel(dx: Int, dy: Int) {
                tree?.pointerMoveRel(dx, dy)
            }

            override fun onRadialChanged(state: RadialMenuUiState?) {
                _radialMenu.value = state
            }

            override fun onReleaseOverlay() {
                tree?.releasePointerSource(PointerDispatcher.SOURCE_KBM_OVERLAY)
                tree?.releaseKeySource("kbm:wasd")
                tree?.releaseKeySource("kbm:leftPrimary")
                for (i in 0 until 4) tree?.releaseKeySource("kbm:quick:$i")
                tree?.clearModifierLatches()
            }
        }

    private val gamepadKbmSink: GamepadKbmSink =
        object : GamepadKbmSink {
            override fun keyDown(vkey: Int, source: String) {
                tree?.vkeyDown(vkey, source)
            }

            override fun keyUp(vkey: Int, source: String) {
                tree?.vkeyUp(vkey, source)
            }

            override fun comboDown(vkeys: List<Int>, source: String) {
                tree?.comboDown(vkeys, source)
            }

            override fun comboUp(vkeys: List<Int>, source: String) {
                tree?.comboUp(vkeys, source)
            }

            override fun tapCombo(vkeys: List<Int>) {
                tree?.tapVKeyCombo(vkeys)
            }

            override fun cycleModifier(vkey: Int) {
                tree?.cycleModifierLatch(vkey)
            }

            override fun pointerMoveAbs(x: Int, y: Int) {
                tree?.pointerMoveAbs(x, y)
            }

            override fun pointerMoveRel(dx: Int, dy: Int) {
                tree?.pointerMoveRel(dx, dy)
            }

            override fun pointerButtonDown(button: Int) {
                tree?.pointerButtonDown(button, PointerDispatcher.SOURCE_GAMEPAD)
            }

            override fun pointerButtonUp(button: Int) {
                tree?.pointerButtonUp(button, PointerDispatcher.SOURCE_GAMEPAD)
            }

            override fun pointerTap(button: Int) {
                tree?.pointerTap(button, PointerDispatcher.SOURCE_GAMEPAD)
            }

            override fun pointerWheel(vdelta: Int) {
                tree?.pointerWheel(vdelta)
            }

            override fun onCursorChanged(state: TrackpadCursorState) {
                _trackpadCursor.value = state
            }

            override fun onRadialChanged(state: RadialMenuUiState?) {
                _radialMenu.value = state
            }

            override fun releaseAllGamepadInputs() {
                tree?.releasePointerSource(PointerDispatcher.SOURCE_GAMEPAD)
                tree?.releaseKeySource("pad:wasd")
                for (bit in listOf(
                    SessionGamepad.BTN_A,
                    SessionGamepad.BTN_B,
                    SessionGamepad.BTN_X,
                    SessionGamepad.BTN_Y,
                    SessionGamepad.BTN_DPAD_LEFT,
                    SessionGamepad.BTN_DPAD_RIGHT,
                )) {
                    tree?.releaseKeySource("pad:btn:$bit")
                }
                tree?.clearModifierLatches()
            }
        }

    @MainThread
    private fun syncGamepadKbmRouting() {
        val current = _ui.value ?: return
        val active = activityStarted && !exiting && focusTarget?.hasWindowFocus() == true &&
            current.gamepadKbmActive && current.physicalGamepads > 0 && !current.overlayVisible
        if (current.gamepadKbmActive) {
            gamepad?.setKbmInterception { st -> kbmEngine?.onStateChanged(st) }
        } else {
            kbmEngine?.reset()
            gamepad?.setKbmInterception(null)
        }
        if (active) {
            kbmTicker?.start()
        } else {
            kbmTicker?.stop()
        }
    }

    /** Releases all held pointers, keys, modifier latches, radial menu, and gamepad KBM state. */
    @MainThread
    fun releaseInputs() {
        kbmTicker?.stop()
        kbmEngine?.reset()
        _radialMenu.value = null
        tree?.releaseAllInputs()
    }

    // Physical gamepad forwarding from SessionActivity

    fun dispatchGamepadKey(event: KeyEvent): Boolean = gamepad?.dispatchKeyEvent(event) ?: false

    fun dispatchGamepadMotion(event: MotionEvent): Boolean = gamepad?.dispatchGenericMotionEvent(event) ?: false

    // Virtual / deterministic test input helpers (used by debug builds and future virtual pad)

    fun connectVirtualGamepad(id: Int, name: String, hasRumble: Boolean): Boolean =
        gamepad?.connectVirtual(id, name, hasRumble) ?: false

    @Suppress("LongParameterList")
    fun updateVirtualGamepad(
        id: Int,
        buttons: Int,
        lx: Int,
        ly: Int,
        rx: Int,
        ry: Int,
        lt: Int,
        rt: Int,
        hatX: Int,
        hatY: Int,
    ): Boolean = gamepad?.updateVirtual(id, buttons, lx, ly, rx, ry, lt, rt, hatX, hatY) ?: false

    fun disconnectVirtualGamepad(id: Int) {
        gamepad?.disconnectVirtual(id)
    }

    fun injectRelativeMouse(dx: Int, dy: Int, buttons: Int, action: Int, vscroll: Int): Boolean {
        val targetHwnd = tree?.desktop?.hwnd ?: 0
        return tree?.injectRelativeMouse(targetHwnd, action, dx, dy, buttons, vscroll) ?: false
    }

    // Menu & Live Controls

    @MainThread
    fun setScale(mode: ScaleMode) {
        surface?.mode = mode
        _ui.update { it?.copy(scale = mode) }
    }

    @MainThread
    fun setHud(mode: HudMode) {
        _ui.update { it?.copy(hud = mode) }
    }

    @MainThread
    fun cycleHudMode() {
        _ui.update { ui -> ui?.copy(hud = ui.hud.nextActive()) }
    }

    @MainThread
    fun setHudCorner(corner: HudCorner) {
        _ui.update { it?.copy(hudCorner = corner) }
    }

    @MainThread
    fun setHudOpacity(opacity: HudOpacity) {
        appContext?.let { SessionUxPrefs.of(it).hudOpacity = opacity }
        _ui.update { it?.copy(hudOpacity = opacity) }
    }

    @MainThread
    fun setHudLocked(locked: Boolean) {
        appContext?.let { SessionUxPrefs.of(it).hudLocked = locked }
        _ui.update { it?.copy(hudLocked = locked) }
    }

    @MainThread
    fun setMenuHandleVisible(visible: Boolean) {
        appContext?.let { SessionUxPrefs.of(it).menuHandleVisible = visible }
        _ui.update { it?.copy(menuHandleVisible = visible) }
    }

    @MainThread
    fun setScreenBrightness(brightness: Float) {
        val normalized = if (brightness < 0f) -1f else brightness.coerceIn(MIN_SCREEN_BRIGHTNESS, 1f)
        _ui.update { it?.copy(screenBrightness = normalized) }
    }

    @MainThread
    fun setTouchMode(mode: TouchMode) {
        val previous = _ui.value?.touchMode
        tree?.touchMode = mode
        var showGuide = false
        if (mode == TouchMode.Trackpad && previous != TouchMode.Trackpad) {
            val prefs = appContext?.let(SessionUxPrefs::of)
            if (prefs != null && !prefs.trackpadGuideShown) {
                prefs.trackpadGuideShown = true
                showGuide = true
            }
        }
        _ui.update { ui ->
            ui?.copy(
                touchMode = mode,
                trackpadGuideVisible = ui.trackpadGuideVisible || showGuide,
            )
        }
    }

    @MainThread
    fun dismissTrackpadGuide() {
        _ui.update { it?.copy(trackpadGuideVisible = false) }
        syncGamepadKbmRouting()
    }

    @MainThread
    fun setVirtualGamepad(enabled: Boolean) {
        setOverlayMode(if (enabled) VirtualOverlayMode.Gamepad else VirtualOverlayMode.Off)
    }

    @MainThread
    fun setOverlayMode(mode: VirtualOverlayMode) {
        autoVirtualGamepad = false
        autoVirtualKbm = false
        val current = _ui.value?.overlayMode ?: VirtualOverlayMode.Off
        if (mode == current) return
        if (current == VirtualOverlayMode.Gamepad) {
            disconnectVirtualGamepad(OVERLAY_GAMEPAD_ID)
        } else if (current == VirtualOverlayMode.Kbm) {
            kbmOverlayActions.onReleaseOverlay()
            _radialMenu.value = null
        }
        when (mode) {
            VirtualOverlayMode.Gamepad -> {
                if (connectVirtualGamepad(
                        OVERLAY_GAMEPAD_ID,
                        OVERLAY_GAMEPAD_NAME,
                        hasRumble =
                        gamepad?.hasDeviceVibrator == true,
                    )
                ) {
                    _ui.update { it?.copy(overlayMode = VirtualOverlayMode.Gamepad, overlayPeekHidden = false) }
                } else {
                    _ui.update { it?.copy(overlayMode = VirtualOverlayMode.Off, overlayPeekHidden = false) }
                }
            }
            VirtualOverlayMode.Kbm -> {
                _ui.update { it?.copy(overlayMode = VirtualOverlayMode.Kbm, overlayPeekHidden = false) }
            }
            VirtualOverlayMode.Off -> {
                _ui.update { it?.copy(overlayMode = VirtualOverlayMode.Off, overlayPeekHidden = false) }
            }
        }
    }

    /** Temporarily hides or restores the active virtual overlay without changing saved layouts. */
    @MainThread
    fun toggleOverlayPeek() {
        val current = _ui.value ?: return
        if (current.overlayMode == VirtualOverlayMode.Off) return
        setOverlayPeekHidden(!current.overlayPeekHidden)
    }

    @MainThread
    fun setOverlayPeekHidden(hidden: Boolean) {
        val current = _ui.value ?: return
        if (current.overlayPeekHidden == hidden) return
        if (hidden && current.overlayMode == VirtualOverlayMode.Kbm) {
            kbmOverlayActions.onReleaseOverlay()
            _radialMenu.value = null
        }
        _ui.update { it?.copy(overlayPeekHidden = hidden) }
    }

    @MainThread
    fun setKbmPreset(presetId: String) {
        val base = KbmPresets.resolveOrDefault(presetId)
        val gameId = _ui.value?.gameId
        val overrides = appContext?.let { ctx ->
            KbmBindings.decode(SessionUxPrefs.of(ctx).kbmBindings(KbmBindings.scopeKey(gameId, base.id)))
        }.orEmpty()
        val effective = KbmBindings.apply(base, overrides)
        tree?.setRtsCameraButton(effective.cameraDragButton)
        kbmEngine?.setPreset(effective)
        _ui.update { it?.copy(kbmPresetId = base.id, kbmOverrides = overrides) }
    }

    @MainThread
    fun setKbmBinding(slotId: String, keySpec: String?) {
        val ui = _ui.value ?: return
        if (KbmBindingSlot.of(slotId) == null) return
        val nextOverrides = LinkedHashMap(ui.kbmOverrides)
        if (keySpec.isNullOrBlank()) {
            nextOverrides.remove(slotId)
        } else {
            if (KbmBindings.parseAction(keySpec) == null) return
            nextOverrides[slotId] = keySpec
        }
        val base = KbmPresets.resolveOrDefault(ui.kbmPresetId)
        val effective = KbmBindings.apply(base, nextOverrides)
        appContext?.let { ctx ->
            SessionUxPrefs.of(ctx).setKbmBindings(
                KbmBindings.scopeKey(ui.gameId, base.id),
                KbmBindings.encode(nextOverrides),
            )
        }
        kbmEngine?.setPreset(effective)
        _ui.update { it?.copy(kbmOverrides = nextOverrides) }
    }

    @MainThread
    fun resetKbmBindings() {
        val ui = _ui.value ?: return
        val base = KbmPresets.resolveOrDefault(ui.kbmPresetId)
        appContext?.let { ctx ->
            SessionUxPrefs.of(ctx).setKbmBindings(KbmBindings.scopeKey(ui.gameId, base.id), "")
        }
        kbmEngine?.setPreset(base)
        _ui.update { it?.copy(kbmOverrides = emptyMap()) }
    }

    @MainThread
    fun exportControlProfile(): String? {
        val ui = _ui.value ?: return null
        return ControlProfileCodec.encode(
            ControlProfile(
                presetId = ui.kbmPresetId,
                kbmOverrides = ui.kbmOverrides,
                kbmLayout = OverlayLayouts.layout(LayoutTarget.Kbm).value,
                gamepadLayout = OverlayLayouts.layout(LayoutTarget.Gamepad).value,
            ),
        )
    }

    @MainThread
    fun importControlProfile(raw: String): Boolean {
        val ui = _ui.value ?: return false
        val profile = ControlProfileCodec.decode(raw) ?: return false
        val base = KbmPresets.resolveOrDefault(profile.presetId)
        val effective = KbmBindings.apply(base, profile.kbmOverrides)
        appContext?.let { ctx ->
            SessionUxPrefs.of(ctx).setKbmBindings(
                KbmBindings.scopeKey(ui.gameId, base.id),
                KbmBindings.encode(profile.kbmOverrides),
            )
        }
        OverlayLayouts.replaceLayout(LayoutTarget.Kbm, profile.kbmLayout)
        OverlayLayouts.replaceLayout(LayoutTarget.Gamepad, profile.gamepadLayout)
        tree?.setRtsCameraButton(effective.cameraDragButton)
        kbmEngine?.setPreset(effective)
        _ui.update { it?.copy(kbmPresetId = base.id, kbmOverrides = profile.kbmOverrides) }
        return true
    }

    @MainThread
    fun setGamepadKbmActive(enabled: Boolean) {
        val current = _ui.value?.gamepadKbmActive ?: false
        if (enabled == current) return
        _ui.update { it?.copy(gamepadKbmActive = enabled) }
        syncGamepadKbmRouting()
        log?.line("input: physical gamepad mode=${if (enabled) "kbm" else "native"}")
    }

    @MainThread
    fun setGamepadScale(scale: GamepadScale) {
        _ui.update { it?.copy(gamepadScale = scale) }
    }

    @MainThread
    fun setGamepadOpacity(opacity: GamepadOpacity) {
        _ui.update { it?.copy(gamepadOpacity = opacity) }
    }

    /** Sends a synthetic PC shortcut keypress (press + brief hold + release) to the Wine desktop. */
    @MainThread
    fun sendShortcutKey(keyCode: Int, metaState: Int = 0) {
        val tree = tree ?: return
        val vkeys = ArrayList<Int>(3)
        if ((metaState and KeyEvent.META_CTRL_ON) != 0) vkeys += WinVKey.VK_LCONTROL
        if ((metaState and KeyEvent.META_SHIFT_ON) != 0) vkeys += WinVKey.VK_LSHIFT
        if ((metaState and KeyEvent.META_ALT_ON) != 0) vkeys += WinVKey.VK_LMENU
        val primaryVk =
            when (keyCode) {
                KeyEvent.KEYCODE_ESCAPE -> WinVKey.VK_ESCAPE
                KeyEvent.KEYCODE_TAB -> WinVKey.VK_TAB
                KeyEvent.KEYCODE_ENTER -> WinVKey.VK_RETURN
                KeyEvent.KEYCODE_F11 -> WinVKey.VK_F11
                KeyEvent.KEYCODE_SPACE -> WinVKey.VK_SPACE
                else -> 0
            }
        if (primaryVk != 0) {
            vkeys += primaryVk
            tree.tapVKeyCombo(vkeys)
            return
        }
        val hwnd = tree.desktop?.hwnd ?: return
        val altHeld = (metaState and KeyEvent.META_ALT_ON) != 0
        val now = System.currentTimeMillis()
        if (altHeld) {
            tree.key(hwnd, KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ALT_LEFT, 0, metaState))
        }
        tree.key(hwnd, KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, metaState))
        scope.launch {
            delay(SHORTCUT_RELEASE_MS)
            val currentTree = this@SessionHost.tree ?: return@launch
            val upTime = System.currentTimeMillis()
            currentTree.key(hwnd, KeyEvent(now, upTime, KeyEvent.ACTION_UP, keyCode, 0, metaState))
            if (altHeld) {
                currentTree.key(hwnd, KeyEvent(now, upTime, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ALT_LEFT, 0, 0))
            }
        }
    }

    @Suppress("LongParameterList")
    fun updateOverlayGamepad(
        buttons: Int,
        lx: Int,
        ly: Int,
        rx: Int,
        ry: Int,
        lt: Int,
        rt: Int,
        hatX: Int,
        hatY: Int,
    ) {
        updateVirtualGamepad(OVERLAY_GAMEPAD_ID, buttons, lx, ly, rx, ry, lt, rt, hatX, hatY)
    }

    fun toggleMenu() {
        _ui.update { ui ->
            when {
                ui == null -> null
                ui.stage == Stage.Running -> ui.copy(menuOpen = !ui.menuOpen)
                else -> ui
            }
        }
        syncGamepadKbmRouting()
    }

    fun closeMenu() {
        _ui.update { it?.copy(menuOpen = false) }
        syncGamepadKbmRouting()
    }

    /** Ends the session: `wineserver -k`, and the driver takes the process down when the desktop goes. */
    fun end() {
        val spec = spec ?: return exit()
        val current = _ui.value ?: return exit()
        if (current.stage == Stage.Ending) return
        if (current.stage == Stage.Failed) return exit()
        resumeBackgrounded()
        releaseInputs()
        if (current.virtualGamepad) {
            disconnectVirtualGamepad(OVERLAY_GAMEPAD_ID)
            _ui.update { it?.copy(overlayMode = VirtualOverlayMode.Off) }
        } else if (current.overlayMode != VirtualOverlayMode.Off) {
            _ui.update { it?.copy(overlayMode = VirtualOverlayMode.Off) }
        }
        val veil = CompletableDeferred<Unit>().also { endVeil = it }
        stage(Stage.Ending)
        phase = SessionPhase.Ending
        drainPresents()
        val recordJob = writeRecord()
        log?.line("end requested in the session")
        scope.launch {
            // Wine's driver `_exit`s the process as soon as the desktop goes. Cover the game
            // first, then let SessionActivity finish cleanly while :wine is still alive so
            // MainActivity takes the screen with zero black window-death gap; kill Wine right after.
            withTimeoutOrNull(END_VEIL_TIMEOUT_MS) { veil.await() }
            recordJob?.join()
            val closeActivity = onExit
            if (closeActivity != null) {
                val stopped = if (activityStarted) CompletableDeferred<Unit>().also { exitStopped = it } else null
                closeActivity()
                if (stopped != null) {
                    withTimeoutOrNull(EXIT_HANDOFF_TIMEOUT_MS) { stopped.await() }
                    exitStopped = null
                }
            }
            backgroundPauseJob?.join()
            withContext(Dispatchers.IO) { WineServer.kill(spec) }
            val flushed = withContext(Dispatchers.IO) { WineServer.wait(spec, timeoutSeconds = SERVER_KILL_WAIT_S) }
            if (!flushed) {
                log?.line("still running ${SERVER_KILL_WAIT_S}s after wineserver -k; forcing cleanup")
                withContext(Dispatchers.IO) {
                    WineServer.kill(spec, timeoutSeconds = FORCE_KILL_SERVER_TIMEOUT_S, force = true)
                    WineProcesses.sweep(
                        context = appContext,
                        prefixRoot = File(spec.prefixDir),
                        runtimeRoot = runtimeRootOf(spec),
                        log = log?.let { l -> { msg -> l.line(msg) } },
                    )
                }
            }
            exit()
        }
    }

    /** The ending screen has covered the game in the flood color. */
    @MainThread
    fun onEndVeilCovered() {
        endVeil?.complete(Unit)
    }

    private fun runtimeRootOf(spec: SessionSpec): File? = File(spec.unixLibDir).parentFile?.parentFile?.parentFile

    /** Appends a non-fatal warning to the session log (e.g. foreground promotion degraded). */
    fun logWarning(message: String) {
        log?.line("warn: $message")
    }

    /** Leaves for good: the driver cannot be started again in this process. */
    fun exit() {
        if (exiting) return
        exiting = true
        releaseSessionResources()
        onExit?.invoke()
        // Keep the process lock until death and wait for any in-flight STOP compensation.
        scope.launch {
            backgroundPauseJob?.join()
            delay(EXIT_KILL_DELAY_MS)
            Process.killProcess(Process.myPid())
        }
    }

    private fun releaseSessionResources() {
        resumeBackgrounded()
        bootRevealJob?.cancel()
        bootRevealJob = null
        contentSettleJob?.cancel()
        contentSettleJob = null
        heartbeat?.cancel()
        heartbeat = null
        pacingJob?.cancel()
        pacingJob = null
        diagnosticsJob?.cancel()
        diagnosticsJob = null
        perf?.close()
        perf = null
        clipboard?.stop()
        clipboard = null
        kbmTicker?.stop()
        kbmTicker = null
        kbmEngine?.reset()
        kbmEngine = null
        _radialMenu.value = null
        gamepad?.stop()
        gamepad = null
        network?.stop()
        network = null
        audio?.release()
        audio = null
        // Keep sessionLock held until Process.killProcess(myPid()) so the kernel releases
        // the POSIX fcntl lock atomically with process death (no 280 ms relaunch race).
        // Stop SessionService synchronously BEFORE finishAndRemoveTask() / killProcess() so
        // AMS clears the service record and does not re-queue onTaskRemoved or restart :wine.
        appContext?.let(SessionService::stop)
    }

    private fun fail(message: String, error: Throwable?) {
        AmphoraLog.e(message, error)
        log?.line("failed: $message")
        releaseSessionResources()
        // Keep sessionLock held while Stage.Failed is shown: :wine is still alive and
        // SessionHost.active remains true until exit() terminates the process.
        _ui.update { it?.copy(stage = Stage.Failed, failure = message, menuOpen = false) }
    }

    private fun stage(stage: Stage) {
        _ui.update { cur ->
            if (cur == null) return@update null
            // Terminal stages are monotonic: a late boot step must never clobber Ending or Failed.
            if (cur.stage == Stage.Ending) return@update cur
            if (cur.stage == Stage.Failed && stage != Stage.Ending) return@update cur
            cur.copy(stage = stage)
        }
    }

    private fun writeRecord(): Job? {
        if (exiting || sessionLock?.isHeld != true) return null
        val spec = spec ?: return null
        val records = records ?: return null
        diagnostics?.refreshGpu()
        val record =
            SessionRecord(
                spec,
                Process.myPid(),
                startedAt,
                System.currentTimeMillis(),
                phase,
                desktopSize,
                presents = pacing.totalPresents,
                pacing = pacingSummaryLine(),
                diagnostics = diagnostics?.summaryLines().orEmpty(),
                bootMs = diagnostics?.timeline?.bootDurationMs ?: 0L,
            )
        return scope.launch(writer) { records.write(record) }
    }

    /** Samples CPU frequency caps, memory/IO peaks, and hot threads off the main thread every 10 s. */
    private fun startDiagnostics(diag: SessionDiagnostics) {
        diagnosticsJob?.cancel()
        diagnosticsJob =
            scope.launch(Dispatchers.IO) {
                diag.sampleStart(perf?.thermalStatus ?: 0)
                while (isActive) {
                    delay(DIAGNOSTICS_POLL_MS)
                    if (suspendedPids.isNotEmpty()) continue
                    diag.samplePeriodic(perf?.thermalStatus ?: 0)
                    perf?.pollHeadroom()
                    withContext(Dispatchers.Main) { writeRecord() }
                }
            }
    }

    private const val IPC_SOCKET_ENV = "WINE_ANDROID_SOCKET"
    private const val HEARTBEAT_MS = 5_000L
    private const val APP_CONTENT_TIMEOUT_MS = 8_000L
    private const val CONTENT_SETTLE_GDI_MS = 120L
    private const val CONTENT_SETTLE_GDI_FALLBACK_MS = 1_500L
    private const val CONTENT_SETTLE_3D_MS = 420L
    private const val CONTENT_SETTLE_3D_NATIVE_MS = 20_000L
    private const val SERVER_WAIT_TIMEOUT_S = 5L
    private const val SERVER_KILL_WAIT_S = 4L
    private const val EXIT_HANDOFF_TIMEOUT_MS = 400L
    private const val EXIT_KILL_DELAY_MS = 280L
    private const val END_VEIL_TIMEOUT_MS = 1_600L
    private const val MAX_LAUNCH_LEAD_MS = 10 * 60_000L
    private const val FORCE_KILL_SERVER_TIMEOUT_S = 2L
    private const val OVERLAY_GAMEPAD_ID = -100
    private const val OVERLAY_GAMEPAD_NAME = "Amphora Virtual Controller"
    private const val SHORTCUT_RELEASE_MS = 45L
    private const val PACING_DRAIN_MS = 500L
    private const val BACKGROUND_PAUSE_DELAY_MS = 1_500L
    private const val PACING_ACTIVE_NS = 1_000_000_000L
    private const val PACING_BATTERY_NS = 2_000_000_000L
    private const val DIAGNOSTICS_POLL_MS = 10_000L
}
