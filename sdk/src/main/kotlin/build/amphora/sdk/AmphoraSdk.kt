package build.amphora.sdk

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import build.amphora.sdk.container.PrefixStore
import build.amphora.sdk.engine.DeviceInfo
import build.amphora.sdk.engine.DeviceProbe
import build.amphora.sdk.engine.MonoManager
import build.amphora.sdk.engine.Recipe
import build.amphora.sdk.engine.RedistManager
import build.amphora.sdk.engine.RuntimeManager
import build.amphora.sdk.engine.RuntimeSource
import build.amphora.sdk.engine.VulkanDriverManager
import build.amphora.sdk.internal.AmphoraLog
import build.amphora.sdk.internal.AmphoraPaths
import build.amphora.sdk.internal.engine.CompatibilityToolManager
import build.amphora.sdk.internal.engine.Downloader
import build.amphora.sdk.internal.io.emptyTrash
import build.amphora.sdk.internal.io.moveToTrashAndDelete
import build.amphora.sdk.internal.session.ScreenSize
import build.amphora.sdk.internal.session.SessionPlanner
import build.amphora.sdk.internal.settings.CoreSettingsBridge
import build.amphora.sdk.library.Game
import build.amphora.sdk.library.GameLibrary
import build.amphora.sdk.logs.LogStore
import build.amphora.sdk.session.SessionController
import build.amphora.sdk.settings.SettingsCatalog
import build.amphora.sdk.settings.SettingsRepository
import build.amphora.sdk.settings.SettingsStore
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/**
 * The SDK, one per app process. Everything an app needs to run Windows
 * programs: the runtime, the library, settings, prefixes, sessions and logs.
 *
 * Construction is cheap and does no I/O on the caller's thread. Do not touch
 * it from the `:wine` session process, which has its own minimal state.
 */
public class AmphoraSdk private constructor(context: Context) {
    private val app: Context = context.applicationContext
    private val paths = AmphoraPaths(app)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val io = Dispatchers.IO

    private val bundledRecipe: Recipe = parseRecipe(loadRecipeText(app))
    private val runtimeSessionLock = Mutex()
    private val startupRecovery = RuntimeManager.recoverStartup(bundledRecipe, paths)
    private val activeRecipe = MutableStateFlow(startupRecovery.second)

    /** The active combination of runtime and fixes this build runs (12 §2.1). */
    public val recipe: Recipe get() = activeRecipe.value

    private val downloader = Downloader(userAgent(app), io)

    /** The runtime the recipe pins: disk state, install progress, verification, and OTA channel updates. */
    public val runtime: RuntimeManager =
        RuntimeManager(
            recipe = bundledRecipe,
            paths = paths,
            scope = scope,
            io = io,
            downloader = downloader,
            sessionBusy = { sessions.isBusy() },
            sessionGuardLock = runtimeSessionLock,
            context = app,
            activeRecipe = activeRecipe,
            initialSource = startupRecovery.third,
            onRecipeChanged = {
                mono.refresh()
                prefixes.syncMono()
            },
            store = startupRecovery.first,
        )

    private val initialFixesReady = CompletableDeferred<Unit>()

    /** The settings catalog, the user's global and per-game layers, and resolution (13 §2). */
    public val settings: SettingsRepository =
        SettingsRepository(
            SettingsStore(paths, io),
            bundledRecipe,
            context = app,
            recipeFlow = activeRecipe,
            initialFixesReady = initialFixesReady,
        )

    /** Wine Mono for .NET Framework programs: optional, installed on demand, outside the runtime. */
    public val mono: MonoManager =
        MonoManager(
            artifact = activeRecipe.value.mono,
            paths = paths,
            scope = scope,
            io = io,
            downloader = downloader,
            sessionBusy = { sessions.isBusy() },
            context = app,
            artifactProvider = { activeRecipe.value.mono },
            onChanged = { prefixes.syncMono() },
        )

    /** Official Microsoft Windows redistributables downloaded on demand and installed per prefix. */
    public val redist: RedistManager =
        RedistManager(
            paths = paths,
            scope = scope,
            io = io,
            downloader = downloader,
            settings = settings,
            launchSession = { target, extras -> sessions.launch(target, extras = extras) },
            sessionState = { sessions.state },
        )

    /** Wine prefixes: inspect, reset and delete; building one is part of launching (12 §3.3). */
    public val prefixes: PrefixStore =
        PrefixStore(
            paths,
            bundledRecipe,
            io,
            context = app,
            sessionBusy = { sessions.isBusy() },
            mono = { mono.installedDir() },
            recipeProvider = { activeRecipe.value },
        )

    /** The games the user added. */
    public val library: GameLibrary =
        GameLibrary(paths, io, scope, sessionBusy = { sessions.isBusy() }, context = app) { game, remaining ->
            sessions.cancelShaderUploads(game.id)
            settings.forget(game.id)
            vulkanDrivers.selectForGame(game.id, null)
            compatibilityTools.selectForGame(game.id, null)
            val shared = game.prefixId == Game.DEFAULT_PREFIX || remaining.any { it.prefixId == game.prefixId }
            if (!shared) prefixes.delete(game.prefixId)
            withContext(io) {
                runCatching { moveToTrashAndDelete(paths.gameCache(game.id), paths.trash) }
                    .onFailure { AmphoraLog.w("could not remove shader cache for ${game.id}", it) }
            }
        }

    /** One log per session: Wine's output plus `amphora:` lines from the SDK. */
    public val logs: LogStore = LogStore(app, paths, io)

    /** Imported Vulkan HAL catalog and per-game selections, private to this app. */
    public val vulkanDrivers: VulkanDriverManager = VulkanDriverManager(app)

    /** Imported full compatibility runtimes and per-game tool selections. */
    internal val compatibilityTools: CompatibilityToolManager by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        CompatibilityToolManager(app, paths.root, bundledRecipe, sessionBusy = { sessions.isBusy() })
    }

    private val probedGpu: Pair<String?, Int?> by lazy { DeviceProbe.probeGpu() }

    /** Starts, watches and ends sessions; there is at most one ([SessionController.state]). */
    public val sessions: SessionController =
        SessionController(
            context = app,
            paths = paths,
            runtime = runtime,
            planner =
            SessionPlanner(
                paths,
                bundledRecipe,
                prefixes,
                settings,
                context = app,
                gpu = { probedGpu },
                recipeProvider = { activeRecipe.value },
                screen = { screenSize(app) },
                vulkanDrivers = vulkanDrivers,
                compatibilityTools = { compatibilityTools },
            ),
            prefixes = prefixes,
            library = library,
            logs = logs,
            scope = scope,
            io = io,
            recipe = bundledRecipe,
            shaderCloudMode = { game ->
                settings.resolve(game).items
                    .firstOrNull { it.spec.id == SettingsCatalog.SHADER_CLOUD }
                    ?.value ?: "download"
            },
            runtimeSwitchLock = runtimeSessionLock,
        )

    /** Where the SDK keeps its data. */
    public val dataDir: File get() = paths.root

    /** Where a runtime archive can be side-loaded (`adb push`), if external storage is available. */
    public val sideloadDir: File? get() = paths.sideload

    init {
        scope.launch {
            withContext(io) {
                try {
                    val cachedFixes =
                        CoreSettingsBridge.loadCachedFixes(paths.fixes, minChannelSeq = bundledRecipe.fixesSeq)
                    if (cachedFixes != null) {
                        settings.updateOtaFixes(cachedFixes)
                    }
                } finally {
                    initialFixesReady.complete(Unit)
                }
                probedGpu
                emptyTrash(paths.trash)
            }
            sessions.housekeeping()
            withContext(io) {
                val outcome =
                    CoreSettingsBridge.syncFixes(
                        bundledRecipe.shaderCacheUrl,
                        paths.fixes,
                        minChannelSeq = bundledRecipe.fixesSeq,
                    )
                if (outcome.fixes != null) {
                    settings.updateOtaFixes(outcome.fixes)
                } else if (outcome.status == "up_to_date") {
                    // Re-read disk cache so a floor purge reverts cleanly to bundled fixes.
                    settings.updateOtaFixes(
                        CoreSettingsBridge.loadCachedFixes(paths.fixes, minChannelSeq = bundledRecipe.fixesSeq),
                    )
                }
            }
            runtime.syncChannelInBackground()
        }
    }

    /** Probes the device (GPU through EGL, memory, storage). Takes a few milliseconds. */
    public suspend fun device(): DeviceInfo = withContext(io) {
        paths.root.mkdirs()
        DeviceProbe.probe(app, paths.root)
    }

    /** Entry point: [get]. */
    public companion object {
        private const val RECIPE_ASSET = "amphora/recipe.json"

        // Holds only the application context.
        @SuppressLint("StaticFieldLeak")
        @Volatile
        private var instance: AmphoraSdk? = null

        /**
         * The process-wide instance, created on first call. Must not be called
         * from the `:wine` session process.
         */
        public fun get(context: Context): AmphoraSdk = instance ?: synchronized(this) {
            instance ?: AmphoraSdk(context).also { instance = it }
        }

        private fun loadRecipeText(context: Context): String =
            context.assets.open(RECIPE_ASSET).use { it.readBytes().decodeToString() }

        private fun parseRecipe(text: String): Recipe {
            val recipe = Recipe.parse(text)
            AmphoraLog.i("recipe ${recipe.id}, runtime ${recipe.runtime.name}")
            return recipe
        }

        /** The panel's native size and active refresh rate: what a full-screen session gets. */
        private fun screenSize(context: Context): ScreenSize {
            val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            val mode = display.mode
            val activeRate = mode.refreshRate
            // Defend against LTPO panels idling down to 10/24/30 Hz on a static UI screen
            // while still honoring a user-configured 60/90/120/144 Hz active mode.
            val effectiveRate =
                if (activeRate < 59f && display.supportedModes.any { it.refreshRate >= 59f }) {
                    60f
                } else {
                    activeRate
                }
            val hz = Math.round(effectiveRate).coerceIn(24, 240)
            return ScreenSize(mode.physicalWidth, mode.physicalHeight, hz)
        }

        private fun userAgent(context: Context): String {
            val version =
                runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()
                    ?: "dev"
            return "Amphora/$version"
        }
    }
}
