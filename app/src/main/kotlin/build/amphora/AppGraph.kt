package build.amphora

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.util.Log
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import build.amphora.artwork.GameArtworkStore
import build.amphora.discovery.DiscoveryCoordinator
import build.amphora.game.GameBackup
import build.amphora.plugin.ControllerSupport
import build.amphora.plugin.InstallState
import build.amphora.plugin.PluginContract
import build.amphora.plugin.SyncDirection
import build.amphora.plugin.SyncResolution
import build.amphora.plugin.SyncStatus
import build.amphora.plugin.host.ActiveInstall
import build.amphora.plugin.host.CloudSyncCancelHandle
import build.amphora.plugin.host.CloudSyncOutcome
import build.amphora.plugin.host.CloudSyncProgress
import build.amphora.plugin.host.PluginHost
import build.amphora.plugin.host.PreparedPluginLaunch
import build.amphora.plugins.DownloadSpeedTracker
import build.amphora.plugins.DownloadTelemetry
import build.amphora.plugins.PluginArtworkCache
import build.amphora.sdk.AmphoraLocale
import build.amphora.sdk.AmphoraSdk
import build.amphora.sdk.engine.AddonResult
import build.amphora.sdk.engine.AddonState
import build.amphora.sdk.engine.Component
import build.amphora.sdk.engine.RedistPackage
import build.amphora.sdk.internal.engine.CompatibilityToolManager
import build.amphora.sdk.library.Game
import build.amphora.sdk.session.LaunchEstimate
import build.amphora.sdk.session.LaunchExtras
import build.amphora.sdk.session.LaunchPresentation
import build.amphora.sdk.session.LaunchResult
import build.amphora.sdk.session.LaunchTarget
import build.amphora.sdk.session.SessionState
import build.amphora.sdk.settings.SettingLevel
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The app's object graph: the SDK plus the few things screens share. Manual
 * DI, one per process, created on first use (never in the `:wine` process).
 */
class AppGraph(val app: Application) {
    /** Work that must outlive the screen that started it: launches, removals. */
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val sdk: AmphoraSdk = AmphoraSdk.get(app)
    val compatibilityTools: CompatibilityToolManager by lazy {
        CompatibilityToolManager(
            app,
            sdk.dataDir,
            sdk.recipe,
            sessionBusy = {
                sdk.sessions.state.value !is SessionState.Idle
            },
        )
    }
    val messages = Messages()
    val prefs = UiPrefs(app)
    val launcher =
        Launcher(sdk, messages, scope, ::string, ::plural, ::plugins, ::isMeteredNetwork, ::awaitUserdataReady)

    @Volatile
    private var userdataSweepJob: Job? = null

    internal suspend fun awaitUserdataReady() {
        userdataSweepJob?.join()
    }

    /** True when the active network is metered (cellular / hotspot); used to guard large cloud transfers. */
    fun isMeteredNetwork(): Boolean = runCatching {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        cm?.isActiveNetworkMetered == true
    }.getOrDefault(false)

    /** Game-source plugins (17-PLUGIN-ARCHITECTURE), created on first use like the SDK. */
    val plugins: PluginHost by lazy { PluginHost.get(app, sdk) }

    /**
     * The settings tab's last measured prefix overview: a revisit shows it (dimmed) while a fresh
     * measurement runs, instead of dashes. Measuring dozens of prefixes takes seconds.
     */
    @Volatile
    internal var lastPrefixOverview: build.amphora.system.PrefixOverview? = null

    /** Process-wide memory + disk cache for plugin catalog covers. */
    val pluginArtwork: PluginArtworkCache by lazy { PluginArtworkCache(File(app.cacheDir, "plugin-artwork")) }

    /** Persistent multi-slot cover/hero/logo store with silent auto-scraping and custom overrides. */
    internal val artworkStore: GameArtworkStore by lazy {
        GameArtworkStore(
            rootDir = File(app.filesDir, "game-artwork"),
            scope = scope,
            pluginArtwork = pluginArtwork,
            plugins = ::plugins,
            ensureIcon = { game -> sdk.library.ensureIcon(game) },
            autoFetchEnabled = { prefs.autoFetchArtwork.value },
        )
    }

    /** Host-owned local game discovery (MediaStore index + pinned folder supplemental scan). */
    val discovery: DiscoveryCoordinator by lazy { DiscoveryCoordinator(app, sdk, ::plugins, scope) }

    private val downloadTracker: DownloadSpeedTracker by lazy {
        DownloadSpeedTracker(plugins.installs, scope, freeBytes = {
            android.os.StatFs(app.filesDir.path).availableBytes
        })
    }

    /** Live aggregate download speed curve and totals shared across screens. */
    val downloadTelemetry: StateFlow<DownloadTelemetry> get() = downloadTracker.telemetry

    private val _downloadsOpen = MutableStateFlow(false)

    /** The one downloads sheet, hosted by the shell and opened from any page's header entry. */
    val downloadsOpen: StateFlow<Boolean> = _downloadsOpen.asStateFlow()

    fun openDownloads() {
        _downloadsOpen.value = true
    }

    fun closeDownloads() {
        _downloadsOpen.value = false
    }

    /** What a player calls an install: its store title, the library entry's, then the source id. */
    fun installTitle(install: ActiveInstall): String = install.title
        ?: sdk.library.games.value?.firstOrNull { it.id == install.gameId }?.title
        ?: plugins.managedGames.value.entries.firstOrNull {
            it.value.pluginId == install.pluginId && it.value.sourceGameId == install.sourceGameId
        }?.let { sdk.library.find(it.key)?.title }
        ?: install.sourceGameId

    private val _openGameRequests = MutableSharedFlow<String>(extraBufferCapacity = 1)

    /** Game pages to open from outside any screen (a toast's "Open" after an install ends). */
    val openGameRequests: SharedFlow<String> = _openGameRequests.asSharedFlow()

    private val _pendingExternalAdd = MutableStateFlow<PendingExternalAdd?>(null)
    val pendingExternalAdd: StateFlow<PendingExternalAdd?> = _pendingExternalAdd.asStateFlow()

    fun requestExternalAddConfirmation(pending: PendingExternalAdd) {
        _pendingExternalAdd.value = pending
    }

    fun clearExternalAddConfirmation() {
        _pendingExternalAdd.value = null
    }

    /** Resolves a string resource using the currently active in-app language. */
    fun string(@StringRes id: Int, vararg args: Any): String = AmphoraLocale.wrap(app).getString(id, *args)

    /** Resolves a plural resource using the currently active in-app language. */
    fun plural(@PluralsRes id: Int, quantity: Int, vararg args: Any): String =
        AmphoraLocale.wrap(app).resources.getQuantityString(id, quantity, *args)

    private var monoJob: Job? = null

    /** Installs an official Microsoft redistributable via [AmphoraSdk.redist] and shows a snackbar notice. */
    fun installRedist(game: Game, pack: RedistPackage) {
        sdk.redist.install(game, pack) { _, errorMessage ->
            if (errorMessage != null) {
                messages.show(string(R.string.redist_failed, errorMessage), Message.Tone.Error)
            } else {
                messages.show(string(R.string.redist_started, pack.shortTitle), Message.Tone.Ok)
            }
        }
    }

    /**
     * One toast per install that ends while the app runs, from whichever screen is showing: done
     * (with Open) or failed, worded for a repair or an install. Installs already ended when this
     * starts are seeded as told, so a cold start never repeats history; cancelling needs no toast.
     */
    private suspend fun announceEndedInstalls() {
        var told: MutableSet<String>? = null
        plugins.installs.collect { list ->
            val ended = list.filter { it.isTerminal }
            val seen = told ?: ended.mapTo(HashSet()) { it.installId }.also { told = it }
            for (install in ended) {
                if (!seen.add(install.installId)) continue
                val title = installTitle(install)
                val gameId = install.gameId
                when (install.status) {
                    InstallState.STATUS_DONE -> messages.show(
                        text = string(
                            if (install.verify) R.string.msg_verify_done else R.string.msg_install_done,
                            title,
                        ),
                        tone = Message.Tone.Ok,
                        actionLabel = if (gameId != null && !install.verify) string(R.string.btn_open) else null,
                        onAction = { gameId?.let(_openGameRequests::tryEmit) },
                    )
                    InstallState.STATUS_FAILED -> messages.show(
                        string(if (install.verify) R.string.msg_verify_failed else R.string.msg_install_failed, title),
                        Message.Tone.Error,
                    )
                }
            }
        }
    }

    private var pluginsStarted = false
    private val packageChanges = Channel<PackageChange>(Channel.UNLIMITED)

    /**
     * Once per process, from the main activity: discovers plugins, re-attaches installs
     * left pending by an earlier process, and watches package install/uninstall broadcasts
     * scoped to known or plugin-declaring APKs so companion plugins appear and disappear
     * without manual refresh.
     */
    fun startPlugins() {
        if (pluginsStarted) return
        pluginsStarted = true
        downloadTracker.start()
        val filter =
            IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addAction(Intent.ACTION_PACKAGE_CHANGED)
                addDataScheme("package")
            }
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    val pkg = intent.data?.schemeSpecificPart?.takeIf { it.isNotEmpty() } ?: return
                    if (
                        intent.action == Intent.ACTION_PACKAGE_REMOVED &&
                        intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
                    ) {
                        return
                    }
                    val isKnownPlugin = plugins.plugins.value.any { it.packageName == pkg }
                    if (!isKnownPlugin && !declaresPluginService(pkg)) return
                    packageChanges.trySend(
                        PackageChange(
                            packageName = pkg,
                            replacedKnownPlugin = isKnownPlugin && intent.action == Intent.ACTION_PACKAGE_REPLACED,
                        ),
                    )
                }
            }
        ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        userdataSweepJob =
            scope.launch(Dispatchers.IO) {
                runCatching { GameBackup.sweepStaging(File(sdk.dataDir, "userdata")) }
            }
        scope.launch {
            awaitUserdataReady()
            var previousIds: Set<String>? = null
            sdk.library.games.collect { list ->
                if (list == null) return@collect
                val liveIds = list.mapTo(HashSet(list.size)) { it.id }
                val prev = previousIds
                previousIds = liveIds
                if (prev == null) {
                    artworkStore.pruneOrphans(liveIds)
                } else {
                    for (removed in prev - liveIds) {
                        artworkStore.deleteGame(removed)
                    }
                }
            }
        }
        scope.launch { announceEndedInstalls() }
        scope.launch {
            awaitUserdataReady()
            refreshPlugins(reconnectAll = true)
            launcher.recoverPluginLaunches()
            syncStoreTitles(onlyWhenStale = true)
            for (first in packageChanges) {
                delay(PACKAGE_REFRESH_DEBOUNCE_MS)
                val replaced = LinkedHashSet<String>()
                if (first.replacedKnownPlugin) replaced += first.packageName
                while (true) {
                    val next = packageChanges.tryReceive().getOrNull() ?: break
                    if (next.replacedKnownPlugin) replaced += next.packageName
                }
                refreshPlugins(reconnectAll = false, replacedPackages = replaced)
                if (replaced.isNotEmpty()) syncStoreTitles()
            }
        }
    }

    /**
     * Library names follow each store's (localized) listing, off the plugin-refresh path: on a
     * plugin update, and at start once a day or when the system language changed.
     */
    private fun syncStoreTitles(onlyWhenStale: Boolean = false) {
        val prefs = app.getSharedPreferences(STORE_TITLES_PREFS, Context.MODE_PRIVATE)
        val locale = java.util.Locale.getDefault().toLanguageTag()
        val now = System.currentTimeMillis()
        if (onlyWhenStale && prefs.getString(KEY_TITLES_LOCALE, null) == locale &&
            now - prefs.getLong(KEY_TITLES_SYNCED_AT, 0L) < STORE_TITLES_TTL_MS
        ) {
            return
        }
        scope.launch {
            try {
                plugins.syncStoreTitles()
                prefs.edit {
                    putString(KEY_TITLES_LOCALE, locale)
                    putLong(KEY_TITLES_SYNCED_AT, now)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "store title sync failed", e)
            }
        }
    }

    private fun declaresPluginService(packageName: String): Boolean = runCatching {
        app.packageManager
            .queryIntentServices(Intent(PluginContract.ACTION_GAME_SOURCE_PLUGIN).setPackage(packageName), 0)
            .isNotEmpty()
    }.getOrDefault(false)

    private suspend fun refreshPlugins(reconnectAll: Boolean, replacedPackages: Set<String> = emptySet()) {
        try {
            plugins.refresh()
            if (reconnectAll) {
                plugins.reconnectPendingInstalls()
            } else {
                for (pkg in replacedPackages) {
                    plugins.reconnectPendingInstallsForPackage(pkg)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "plugin refresh failed", e)
        }
    }

    private data class PackageChange(val packageName: String, val replacedKnownPlugin: Boolean)

    /** Installs Wine Mono in the app scope (leaving the screen must not stop it) and says how it ended. */
    fun installMono() {
        val state = sdk.mono.state.value
        if (monoJob?.isActive == true || state is AddonState.Downloading || state is AddonState.Installing) return
        monoJob =
            scope.launch {
                when (val result = sdk.mono.install()) {
                    is AddonResult.Installed -> messages.show(string(R.string.msg_mono_installed), Message.Tone.Ok)
                    is AddonResult.Failed ->
                        messages.show(
                            string(R.string.mono_failed, result.error.message(AmphoraLocale.wrap(app))),
                            Message.Tone.Error,
                        )
                    AddonResult.Unavailable -> Unit
                }
            }
    }
}

private const val TAG = "AmphoraApp"
private const val PACKAGE_REFRESH_DEBOUNCE_MS = 350L
private const val STORE_TITLES_PREFS = "store-titles"
private const val KEY_TITLES_LOCALE = "locale"
private const val KEY_TITLES_SYNCED_AT = "synced_at"
private const val STORE_TITLES_TTL_MS = 24L * 60 * 60 * 1000

val LocalAppGraph = staticCompositionLocalOf<AppGraph> { error("no AppGraph") }

/** One-line notices for the snackbar, with an optional action (Undo, Log). */
class Messages {
    private val flow = MutableSharedFlow<Message>(extraBufferCapacity = 8)
    val events: SharedFlow<Message> = flow.asSharedFlow()
    private val dismissFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val dismissals: SharedFlow<Unit> = dismissFlow.asSharedFlow()

    fun show(
        text: String,
        tone: Message.Tone = Message.Tone.Info,
        actionLabel: String? = null,
        onAction: (() -> Unit)? = null,
    ) {
        flow.tryEmit(Message(text, tone, actionLabel, onAction))
    }

    fun dismiss() {
        dismissFlow.tryEmit(Unit)
    }
}

data class Message(
    val text: String,
    val tone: Tone,
    val actionLabel: String? = null,
    val onAction: (() -> Unit)? = null,
) {
    enum class Tone { Info, Ok, Warn, Error }
}

/** UI preferences: not settings (those belong to the SDK), just how screens are shown. */
class UiPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("ui", Context.MODE_PRIVATE)
    private val _settingsLevel = MutableStateFlow(readLevel())
    val settingsLevel: StateFlow<SettingLevel> = _settingsLevel.asStateFlow()

    private val _autoFetchArtwork = MutableStateFlow(prefs.getBoolean(KEY_AUTO_ARTWORK, true))
    val autoFetchArtwork: StateFlow<Boolean> = _autoFetchArtwork.asStateFlow()

    fun setSettingsLevel(level: SettingLevel) {
        prefs.edit { putString(KEY_LEVEL, level.name) }
        _settingsLevel.value = level
    }

    fun setAutoFetchArtwork(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_AUTO_ARTWORK, enabled) }
        _autoFetchArtwork.value = enabled
    }

    /** Where the add-game browser was last, so it reopens there. */
    var browseDir: String?
        get() = prefs.getString(KEY_BROWSE, null)
        set(value) = prefs.edit { putString(KEY_BROWSE, value) }

    private fun readLevel(): SettingLevel =
        prefs.getString(KEY_LEVEL, null)?.let { name -> SettingLevel.entries.firstOrNull { it.name == name } }
            ?: SettingLevel.Basic

    private companion object {
        const val KEY_LEVEL = "settings.level"
        const val KEY_BROWSE = "browse.dir"
        const val KEY_AUTO_ARTWORK = "artwork.auto_fetch"
    }
}

/** The key a launch button registers under in [LaunchAnchors]. */
val LaunchTarget.anchorKey: String
    get() =
        when (this) {
            is LaunchTarget.Play -> "game:${game.id}"
            is LaunchTarget.Tool -> game?.let { "tool:${tool.name}:${it.id}" } ?: "tool:${tool.name}"
        }

/**
 * Where each launch button is now, so a flood that left from it can come back
 * to it. Holds layout coordinates weakly: screens come and go, and a detached
 * button is simply not there to land on.
 */
class LaunchAnchors {
    private val coordinates = HashMap<String, WeakReference<LayoutCoordinates>>()

    fun put(key: String, layout: LayoutCoordinates) {
        coordinates[key] = WeakReference(layout)
    }

    fun boundsOf(key: String): Rect? = coordinates[key]?.get()
        ?.takeIf { it.isAttached }
        ?.boundsInRoot()
        ?.takeIf { it.width > 1f && it.height > 1f }
}

/**
 * The flood that was on screen when the library went behind the session. The
 * system's task snapshot of the library shows it, so the library comes back
 * showing it too, then returns it to the button it left from.
 */
data class ReturnFlood(val anchorKey: String, val floodColor: Color, val accentMorph: Boolean)

/** Active Canvas color-flood expansion from the tapped Start button into [SessionActivity]. */
data class LaunchTransition(
    val target: LaunchTarget,
    val origin: Rect?,
    val floodColor: Color,
    val accentMorph: Boolean = true,
    val startedAt: Long = System.currentTimeMillis(),
    val onCovered: () -> Unit,
    /**
     * Set by [LaunchRevealOverlay] once it shows the launch progress (laid out like the session's
     * boot screen) on the flood; read at hand-over so the boot screen takes over in place.
     */
    val progressShown: AtomicBoolean = AtomicBoolean(false),
    /** The library's cover for [target], written out by [LaunchRevealOverlay] for the session's boot screen. */
    val coverArt: AtomicReference<File?> = AtomicReference(null),
)

/** Live cloud save sync state displayed on [LaunchRevealOverlay] when pre-launch sync takes > 350 ms. */
data class CloudSyncOverlayState(val gameTitle: String, val progress: CloudSyncProgress?, val onSkip: () -> Unit)

/** Pending cloud save conflict awaiting a Keep Local / Keep Cloud choice from the user. */
data class PendingCloudConflict(
    val game: Game,
    val outcome: CloudSyncOutcome,
    val onResolve: (resolution: Int) -> Unit,
    val onCancel: () -> Unit,
)

/** Records a local one-shot executable override so Spotlight can offer "Set as primary?" after >= 60s play. */
data class OneShotPromotion(val sessionId: String, val gameId: String, val exe: File)

/** No launch arguments, environment or plugin-provided file paths survive process death. */
@Serializable
private data class PluginExitWork(
    val sessionId: String,
    val pluginSessionId: String,
    val pluginId: String,
    val sourceGameId: String,
    val gameId: String,
    val prefixId: String,
    val syncSaves: Boolean,
    val ended: Boolean = false,
)

/**
 * Starts sessions and turns every outcome into something the user can read.
 * Launches run in the app scope: leaving the screen must not cancel one
 * halfway through handing over to the session process.
 */
class Launcher(
    private val sdk: AmphoraSdk,
    private val messages: Messages,
    private val scope: CoroutineScope,
    private val string: (Int, Array<out Any>) -> String,
    private val plural: (Int, Int, Array<out Any>) -> String = { _, _, _ -> "" },
    private val plugins: () -> PluginHost,
    private val isMeteredNetwork: () -> Boolean = { false },
    private val awaitUserdataReady: suspend () -> Unit = {},
) {
    private val _transition = MutableStateFlow<LaunchTransition?>(null)
    val transition: StateFlow<LaunchTransition?> = _transition.asStateFlow()
    private var transitionCleanupJob: Job? = null
    private val _returning = MutableStateFlow<ReturnFlood?>(null)
    val returning: StateFlow<ReturnFlood?> = _returning.asStateFlow()
    private val _preparingPlugin = MutableStateFlow(false)
    val preparingPlugin: StateFlow<Boolean> = _preparingPlugin.asStateFlow()
    private val _cloudSync = MutableStateFlow<CloudSyncOverlayState?>(null)
    val cloudSync: StateFlow<CloudSyncOverlayState?> = _cloudSync.asStateFlow()
    private val _estimate = MutableStateFlow<LaunchEstimate?>(null)

    /** The SDK's estimate for the launch in progress, made before cloud sync and plugin preparation. */
    val estimate: StateFlow<LaunchEstimate?> = _estimate.asStateFlow()
    private val _pendingCloudConflict = MutableStateFlow<PendingCloudConflict?>(null)
    val pendingCloudConflict: StateFlow<PendingCloudConflict?> = _pendingCloudConflict.asStateFlow()
    private val _lastOneShot = MutableStateFlow<OneShotPromotion?>(null)
    val lastOneShot: StateFlow<OneShotPromotion?> = _lastOneShot.asStateFlow()
    private val _restarting = MutableStateFlow(false)
    val restarting: StateFlow<Boolean> = _restarting.asStateFlow()
    private val preparing = AtomicBoolean(false)
    private var savesBusy = false
    private var launchJob: Job? = null
    private var pendingCover: CompletableDeferred<Unit>? = null
    private var handedOff = false
    private val watching = mutableSetOf<String>()
    private val exitDir = File(sdk.dataDir, "plugin-exits")
    val anchors = LaunchAnchors()

    // Main-thread admission shared by all GameViewModels, including after navigation.
    internal fun reserveSaves(): Boolean {
        if (savesBusy || launchJob != null || watching.isNotEmpty() || sdk.sessions.state.value !is SessionState.Idle) {
            return false
        }
        savesBusy = true
        return true
    }

    internal fun releaseSaves() {
        savesBusy = false
    }

    fun clearOneShotPromotion(sessionId: String? = null) {
        if (sessionId == null || _lastOneShot.value?.sessionId == sessionId) {
            _lastOneShot.value = null
        }
    }

    /**
     * Prompts the user to resolve a [CloudSyncOutcome] conflict via the global conflict dialog.
     * Returns `SyncResolution.KEEP_LOCAL`, `SyncResolution.KEEP_REMOTE`, or null if cancelled.
     */
    suspend fun awaitCloudConflictResolution(game: Game, outcome: CloudSyncOutcome): Int? {
        val choice = CompletableDeferred<Int?>()
        _pendingCloudConflict.value =
            PendingCloudConflict(
                game = game,
                outcome = outcome,
                onResolve = { resolution ->
                    _pendingCloudConflict.value = null
                    choice.complete(resolution)
                },
                onCancel = {
                    _pendingCloudConflict.value = null
                    choice.complete(null)
                },
            )
        return try {
            choice.await()
        } finally {
            if (_pendingCloudConflict.value?.game?.id == game.id) {
                _pendingCloudConflict.value = null
            }
        }
    }

    /** The component [target] needs that this recipe lacks (x86 without FEX), if any. */
    fun missingComponent(target: LaunchTarget): Component? {
        val game = (target as? LaunchTarget.Play)?.game ?: return null
        return Component.Fex.takeIf { !game.arch.native && it !in sdk.recipe.components }
    }

    fun launch(
        target: LaunchTarget,
        origin: Rect? = null,
        accentMorph: Boolean = true,
        floodColor: Color = Color(0xFF0B0C0E),
        hostContext: Context? = null,
        extras: LaunchExtras? = null,
    ) {
        if (target is LaunchTarget.Play) {
            val host = plugins()
            val managed = host.managedGames.value[target.game.id]
            val updating =
                managed != null &&
                    host.installs.value.any {
                        !it.isTerminal &&
                            it.pluginId == managed.pluginId &&
                            it.sourceGameId == managed.sourceGameId
                    }
            if (updating) {
                messages.show(
                    string(R.string.msg_launch_blocked_updating, arrayOf(target.game.title)),
                    Message.Tone.Warn,
                )
                return
            }
        }
        if (savesBusy || launchJob != null || !preparing.compareAndSet(false, true)) return
        handedOff = false
        _estimate.value = null
        val canFlood = sdk.runtime.current != null && sdk.sessions.state.value is SessionState.Idle
        val covered = CompletableDeferred<Unit>()
        pendingCover = covered
        val active =
            if (canFlood) {
                LaunchTransition(
                    target = target,
                    origin = origin,
                    floodColor = floodColor,
                    accentMorph = accentMorph,
                    onCovered = { covered.complete(Unit) },
                )
            } else {
                null
            }
        if (active != null) {
            transitionCleanupJob?.cancel()
            _returning.value = null
            _transition.value = active
        }
        // Built outside the coroutine so only the presentation's weak reference outlives this call.
        val presentation =
            LaunchPresentation(
                floodColor = active?.floodColor?.toArgb(),
                hostActivity = hostContext?.findActivity(),
                awaitReadyToPresent = active?.let {
                    {
                        withTimeoutOrNull(1_500L) { covered.await() }
                        Unit
                    }
                },
                launchStartedAt = active?.startedAt ?: System.currentTimeMillis(),
                hostShowsProgress = { active?.progressShown?.get() == true },
                coverArt = { active?.coverArt?.get() },
            )
        val job = scope.launch(start = CoroutineStart.LAZY) launchAttempt@{
            var prepared: PreparedPluginLaunch? = null
            var work: PluginExitWork? = null
            var started = false
            try {
                awaitUserdataReady()
                if (canFlood) _estimate.value = sdk.sessions.estimate(target)
                // 1. Pre-launch cloud save sync (runs BEFORE prepareLaunch so online plugins like
                //    depotcore still hold their CM connection before handing off to dockhost).
                // Auxiliary runs (config tools, installers) touch no saves: no cloud sync either way.
                val auxiliary = extras?.auxiliary == true
                if (target is LaunchTarget.Play && canFlood && !auxiliary) {
                    val keepGoing = runPreLaunchCloudSync(target.game, active)
                    if (!keepGoing) return@launchAttempt
                }

                // 2. Plugin launch preparation (runtime helpers, launch targets, auth handoff).
                prepared =
                    if (target is LaunchTarget.Play && canFlood) {
                        _preparingPlugin.value = true
                        try {
                            val wineLocale =
                                runCatching { sdk.settings.resolve(target.game).value("wine.locale") }
                                    .getOrNull()
                                    ?.takeIf { it.isNotBlank() && it != "auto" }
                                    ?.replace('_', '-')
                            plugins().prepareLaunch(target.game, localeOverride = wineLocale)
                        } finally {
                            _preparingPlugin.value = false
                        }
                    } else {
                        null
                    }
                val preferVirtualGamepad =
                    (target as? LaunchTarget.Play)?.let { play ->
                        val record = plugins().managedGames.value[play.game.id]
                        record != null &&
                            record.controllerSupport == ControllerSupport.FULL &&
                            !record.preferDirectTouch
                    } ?: false
                val launchExtras =
                    when {
                        prepared != null && extras != null -> prepared.extras.copy(
                            executableOverride = extras.executableOverride ?: prepared.extras.executableOverride,
                            workingDirOverride = extras.workingDirOverride ?: prepared.extras.workingDirOverride,
                            args = if (extras.executableOverride !=
                                null
                            ) {
                                extras.args
                            } else {
                                prepared.extras.args + extras.args
                            },
                            env = prepared.extras.env + extras.env,
                            auxiliary = extras.auxiliary,
                            preferVirtualGamepad =
                            prepared.extras.preferVirtualGamepad || extras.preferVirtualGamepad || preferVirtualGamepad,
                        )
                        prepared != null -> prepared.extras.copy(
                            preferVirtualGamepad = prepared.extras.preferVirtualGamepad || preferVirtualGamepad,
                        )
                        extras != null -> extras.copy(
                            preferVirtualGamepad = extras.preferVirtualGamepad || preferVirtualGamepad,
                        )
                        preferVirtualGamepad -> LaunchExtras(preferVirtualGamepad = true)
                        else -> null
                    }
                val playGame = (target as? LaunchTarget.Play)?.game
                val result = sdk.sessions.launch(target, presentation, launchExtras ?: LaunchExtras.Empty) { id ->
                    if (playGame != null) {
                        val record = plugins().managedGames.value[playGame.id]
                        if (record != null || prepared != null) {
                            val pending = PluginExitWork(
                                id,
                                prepared?.sessionId.orEmpty(),
                                prepared?.pluginId ?: requireNotNull(record).pluginId,
                                prepared?.sourceGameId ?: requireNotNull(record).sourceGameId,
                                playGame.id,
                                playGame.prefixId,
                                !auxiliary,
                            )
                            work = pending
                            persist(pending)
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    handedOff = true
                }
                when (result) {
                    is LaunchResult.Started -> {
                        started = true
                        val overrideExe = extras?.executableOverride
                        if (playGame != null &&
                            overrideExe != null &&
                            !auxiliary &&
                            !plugins().managedGames.value.containsKey(playGame.id)
                        ) {
                            _lastOneShot.value = OneShotPromotion(result.sessionId, playGame.id, overrideExe)
                        } else if (playGame != null && _lastOneShot.value?.gameId == playGame.id) {
                            _lastOneShot.value = null
                        }
                        result.warnings.forEach { messages.show(it, Message.Tone.Warn) }
                        if (active != null) {
                            // Hold solid flood until SessionActivity covers MainActivity (ON_STOP),
                            // with a fallback timeout if the host stayed visible.
                            transitionCleanupJob?.cancel()
                            transitionCleanupJob =
                                scope.launch {
                                    delay(TRANSITION_HANDOFF_TIMEOUT_MS)
                                    if (_transition.value === active) _transition.value = null
                                }
                        }
                    }
                    is LaunchResult.Busy -> {
                        messages.show(
                            string(R.string.msg_session_busy, arrayOf(result.session.title)),
                            Message.Tone.Warn,
                        )
                    }
                    LaunchResult.RuntimeNotReady -> {
                        messages.show(string(R.string.msg_runtime_not_ready, emptyArray()), Message.Tone.Warn)
                    }
                    is LaunchResult.Failed -> {
                        messages.show(
                            string(R.string.msg_launch_failed, arrayOf(result.message)),
                            Message.Tone.Error,
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                messages.show(
                    string(R.string.msg_launch_failed, arrayOf(e.message ?: e.javaClass.simpleName)),
                    Message.Tone.Error,
                )
            } finally {
                covered.cancel()
                if (!started && _transition.value === active) clearTransition()
                pendingCover = null
                if (handedOff) {
                    work?.let(::watchSessionEnd)
                } else if (prepared != null || work != null) {
                    scope.launch {
                        prepared?.let { cleanupPrepared(it) }
                        work?.let { discard(it) }
                    }
                }
            }
        }
        launchJob = job
        job.invokeOnCompletion {
            if (launchJob === job) {
                launchJob = null
                preparing.set(false)
            }
        }
        job.start()
    }

    /** Cancellation owns the preparation only. Wine owns the resources after dispatch. */
    fun cancelLaunch() {
        if (handedOff || !preparing.compareAndSet(true, false)) return
        _cloudSync.value?.onSkip?.invoke()
        launchJob?.cancel()
        pendingCover?.cancel()
        clearTransition()
    }

    private suspend fun runPreLaunchCloudSync(game: Game, active: LaunchTransition?): Boolean {
        val host = plugins()
        val record = host.managedGames.value[game.id] ?: return true
        if (!record.cloudAutoSync) return true
        if (!host.supportsCloudSync(game.id)) return true

        val cancelHandle = CloudSyncCancelHandle()
        _cloudSync.value = CloudSyncOverlayState(game.title, null, cancelHandle::cancel)
        val outcome =
            try {
                host.syncGameSaves(
                    game = game,
                    direction = SyncDirection.DOWNLOAD,
                    resolution = SyncResolution.AUTO,
                    allowMetered = !isMeteredNetwork(),
                    onProgress = { progress ->
                        _cloudSync.value = CloudSyncOverlayState(game.title, progress, cancelHandle::cancel)
                    },
                    cancelHandle = cancelHandle,
                )
            } finally {
                _cloudSync.value = null
            }

        if (outcome.isConflict) {
            // Briefly lower the launch flood so the conflict dialog sits cleanly over the host UI.
            val hidden = active != null && _transition.value === active
            if (hidden) _transition.value = null
            val chosen = awaitCloudConflictResolution(game, outcome) ?: return false
            if (hidden) _transition.value = active
            val resolveCancel = CloudSyncCancelHandle()
            _cloudSync.value = CloudSyncOverlayState(game.title, null, resolveCancel::cancel)
            val resolved =
                try {
                    host.syncGameSaves(
                        game = game,
                        direction = SyncDirection.DOWNLOAD,
                        resolution = chosen,
                        allowMetered = true,
                        onProgress = { progress ->
                            _cloudSync.value = CloudSyncOverlayState(game.title, progress, resolveCancel::cancel)
                        },
                        cancelHandle = resolveCancel,
                    )
                } finally {
                    _cloudSync.value = null
                }
            if (resolved.status == SyncStatus.ERROR && !resolved.message.isNullOrBlank()) {
                messages.show(string(R.string.msg_cloud_sync_failed, arrayOf(resolved.message!!)), Message.Tone.Warn)
            }
        } else if (outcome.status == SyncStatus.ERROR && !outcome.message.isNullOrBlank()) {
            messages.show(string(R.string.msg_cloud_sync_failed, arrayOf(outcome.message!!)), Message.Tone.Warn)
        }
        return true
    }

    private fun exitFile(work: PluginExitWork) = android.util.AtomicFile(File(exitDir, "${work.sessionId}.json"))

    private suspend fun persist(work: PluginExitWork) = withContext(Dispatchers.IO) {
        val file = exitFile(work)
        val stream = file.startWrite()
        try {
            stream.write(Json.encodeToString(PluginExitWork.serializer(), work).encodeToByteArray())
            file.finishWrite(stream)
        } catch (e: Throwable) {
            file.failWrite(stream)
            throw e
        }
    }

    private suspend fun discard(work: PluginExitWork) = withContext(Dispatchers.IO) { exitFile(work).delete() }

    internal suspend fun recoverPluginLaunches() {
        val pending = withContext(Dispatchers.IO) {
            exitDir.listFiles().orEmpty().filter { it.extension == "json" }.mapNotNull { file ->
                runCatching {
                    val bytes = android.util.AtomicFile(file).readFully()
                    Json.decodeFromString(PluginExitWork.serializer(), bytes.decodeToString())
                        .also { require(file.nameWithoutExtension == it.sessionId) }
                }.onFailure { Log.w(TAG, "Unreadable plugin exit record", it) }.getOrNull()
            }
        }
        pending.forEach(::watchSessionEnd)
    }

    private fun watchSessionEnd(work: PluginExitWork) {
        if (!watching.add(work.sessionId)) return
        scope.launch {
            try {
                val played = sdk.sessions.awaitSessionRelease(work.sessionId, work.gameId)
                val confirmed = work.copy(ended = true, syncSaves = work.syncSaves && played)
                if (confirmed != work) persist(confirmed)
                finishPluginExit(confirmed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Plugin exit pending for ${work.sessionId}", e)
            } finally {
                watching.remove(work.sessionId)
            }
        }
    }

    private suspend fun finishPluginExit(work: PluginExitWork) {
        val host = plugins()
        if (work.pluginSessionId.isNotEmpty()) {
            host.cleanupLaunch(work.pluginSessionId, work.pluginId, work.sourceGameId)
            if (work.syncSaves) persist(work.copy(pluginSessionId = ""))
        }
        if (work.syncSaves) {
            val game = sdk.library.games.first { it != null }?.firstOrNull { it.id == work.gameId }
            val current = host.managedGames.value[work.gameId]
            if (game != null && game.prefixId == work.prefixId &&
                current?.pluginId == work.pluginId && current.sourceGameId == work.sourceGameId
            ) {
                sdk.sessions.state.first { it is SessionState.Idle }
                if (sdk.sessions.awaitSessionRelease(work.sessionId, work.gameId)) runPostExitCloudSync(game)
            }
        }
        discard(work)
    }

    private suspend fun runPostExitCloudSync(game: Game) {
        val host = plugins()
        val record = host.managedGames.value[game.id] ?: return
        if (!record.cloudAutoSync) return
        if (!host.supportsCloudSync(game.id)) return
        val outcome =
            try {
                host.syncGameSaves(
                    game = game,
                    direction = SyncDirection.UPLOAD,
                    resolution = SyncResolution.AUTO,
                    allowMetered = !isMeteredNetwork(),
                )
            } catch (e: Exception) {
                Log.w(TAG, "post-exit cloud sync failed for ${game.id}", e)
                return
            }
        when (outcome.status) {
            SyncStatus.SYNCED -> {
                val touched = outcome.uploadedFiles + outcome.deletedFiles
                if (touched > 0) {
                    messages.show(
                        plural(R.plurals.msg_cloud_uploaded, touched, arrayOf<Any>(game.title, touched)),
                        Message.Tone.Ok,
                    )
                }
            }
            SyncStatus.PENDING_UPLOAD ->
                messages.show(string(R.string.msg_cloud_pending_upload, arrayOf(game.title)), Message.Tone.Warn)
            SyncStatus.CONFLICT ->
                messages.show(string(R.string.msg_cloud_conflict_after_exit, arrayOf(game.title)), Message.Tone.Warn)
            SyncStatus.ERROR ->
                outcome.message?.let { msg ->
                    messages.show(string(R.string.msg_cloud_sync_failed, arrayOf(msg)), Message.Tone.Warn)
                }
        }
    }

    private suspend fun cleanupPrepared(prepared: PreparedPluginLaunch) {
        try {
            plugins().cleanupLaunch(prepared)
        } catch (e: Exception) {
            Log.w(TAG, "cleanupLaunch failed for ${prepared.sessionId}", e)
        }
    }

    /** Clears the launch flood overlay once SessionActivity has taken the foreground. */
    fun clearTransition() {
        transitionCleanupJob?.cancel()
        transitionCleanupJob = null
        _transition.value = null
    }

    /**
     * The library stopped: a flood still on screen is what its task snapshot shows,
     * so keep it as the return flood the library comes back with.
     */
    fun onHostStopped() {
        if (!handedOff) {
            cancelLaunch()
            return
        }
        val active = _transition.value ?: return
        _returning.value = ReturnFlood(active.target.anchorKey, active.floodColor, active.accentMorph)
        clearTransition()
    }

    /** The return flood has landed (or faded): the library is itself again. */
    fun clearReturn() {
        _returning.value = null
    }

    fun resume() {
        if (!sdk.sessions.resume()) {
            messages.show(string(R.string.msg_session_already_ended, emptyArray()), Message.Tone.Info)
        }
    }

    fun end() {
        scope.launch {
            sdk.sessions.end()
            messages.show(string(R.string.msg_session_ended, emptyArray()), Message.Tone.Ok)
        }
    }

    /** Ends the running session and immediately starts [target] so setting changes take effect in one tap. */
    fun restart(
        target: LaunchTarget,
        origin: Rect? = null,
        accentMorph: Boolean = true,
        floodColor: Color = Color(0xFF0B0C0E),
        hostContext: Context? = null,
    ) {
        if (!_restarting.compareAndSet(false, true)) return
        scope.launch {
            try {
                sdk.sessions.end()
                withTimeoutOrNull(RESTART_IDLE_TIMEOUT_MS) {
                    sdk.sessions.state.first { it is SessionState.Idle }
                }
            } finally {
                _restarting.value = false
            }
            launch(target, origin, accentMorph, floodColor, hostContext)
        }
    }

    private companion object {
        const val TRANSITION_HANDOFF_TIMEOUT_MS = 2_500L
        const val RESTART_IDLE_TIMEOUT_MS = 10_000L
    }
}

internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
