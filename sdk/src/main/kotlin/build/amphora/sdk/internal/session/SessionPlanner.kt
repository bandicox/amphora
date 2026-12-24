package build.amphora.sdk.internal.session

import android.app.GameManager
import android.content.Context
import build.amphora.sdk.R
import build.amphora.sdk.container.PrefixStore
import build.amphora.sdk.engine.Component
import build.amphora.sdk.engine.FixIniPatch
import build.amphora.sdk.engine.InstalledRuntime
import build.amphora.sdk.engine.Recipe
import build.amphora.sdk.engine.VulkanDriverManager
import build.amphora.sdk.internal.AmphoraPaths
import build.amphora.sdk.internal.container.DriveMount
import build.amphora.sdk.internal.container.InstallScriptParser
import build.amphora.sdk.internal.container.PrefixDrives
import build.amphora.sdk.internal.engine.CompatibilityToolManager
import build.amphora.sdk.internal.engine.FexCacheManager
import build.amphora.sdk.internal.engine.VulkanDriverRouter
import build.amphora.sdk.internal.engine.engineDllOverrides
import build.amphora.sdk.internal.engine.engineEnv
import build.amphora.sdk.internal.sdkString
import build.amphora.sdk.internal.settings.GameFixActions
import build.amphora.sdk.library.Game
import build.amphora.sdk.session.LaunchExtras
import build.amphora.sdk.session.LaunchRegistryEntry
import build.amphora.sdk.session.LaunchTarget
import build.amphora.sdk.settings.EffectiveConfig
import build.amphora.sdk.settings.Resolution
import build.amphora.sdk.settings.ResolvedSettings
import build.amphora.sdk.settings.SettingsCatalog
import build.amphora.sdk.settings.SettingsRepository
import build.amphora.sdk.settings.ValueSource
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** A launch, worked out: the spec for the session process and what it will use. */
internal data class Plan(
    val spec: SessionSpec,
    val config: EffectiveConfig,
    val warnings: List<String>,
    val cacheDir: File,
    val drives: List<DriveMount> = emptyList(),
    val redactedEnvKeys: Set<String> = emptySet(),
    val registryEntries: List<LaunchRegistryEntry> = emptyList(),
    val iniPatches: List<FixIniPatch> = emptyList(),
    val appliedFixNotes: List<String> = emptyList(),
    val fexVersion: String? = null,
    val runtime: InstalledRuntime? = null,
)

/** The display a session goes full screen on, in pixels and active Hz, either orientation. */
internal data class ScreenSize(val width: Int, val height: Int, val refreshHz: Int = 60)

/** Turns a launch target into a [SessionSpec] using the settings, the runtime and the prefix. */
internal class SessionPlanner(
    private val paths: AmphoraPaths,
    recipe: Recipe,
    private val prefixes: PrefixStore,
    private val settings: SettingsRepository,
    private val context: Context? = null,
    private val drives: () -> List<DriveMount> = { PrefixDrives.discover(context) },
    private val gpu: () -> Pair<String?, Int?> = { "Adreno (TM) 830" to 830 },
    private val gameMode: () -> Int = { SessionPerformance.gameMode(context) },
    private val recipeProvider: (() -> Recipe)? = null,
    private val vulkanDrivers: VulkanDriverManager? = null,
    private val compatibilityTools: () -> CompatibilityToolManager? = { null },
    private val screen: () -> ScreenSize,
) {
    private val initialRecipe: Recipe = recipe
    private val recipe: Recipe get() = recipeProvider?.invoke() ?: initialRecipe

    internal fun selectedRuntimeFor(target: LaunchTarget, fallback: InstalledRuntime): InstalledRuntime {
        val game = (target as? LaunchTarget.Play)?.game ?: (target as? LaunchTarget.Tool)?.game
        return game?.id?.let { compatibilityTools()?.selectedForGame(it) } ?: fallback
    }

    internal fun selectedRuntimeForGame(gameId: String, fallback: InstalledRuntime?): InstalledRuntime? =
        fallback?.let { compatibilityTools()?.selectedForGame(gameId) ?: it }

    suspend fun plan(
        target: LaunchTarget,
        runtime: InstalledRuntime,
        now: Long = System.currentTimeMillis(),
        extras: LaunchExtras = LaunchExtras.Empty,
    ): Plan {
        val playGame = (target as? LaunchTarget.Play)?.game
        val scopeGame = playGame ?: (target as? LaunchTarget.Tool)?.game
        val selectedRuntime = selectedRuntimeFor(target, runtime)
        val (rawResolved, scopeMatchingRules) = settings.resolveWithFixes(scopeGame)
        val (resolved, gameModeNote) = applyAndroidGameModeDefaults(rawResolved, gameMode())
        val prefixId = scopeGame?.prefixId ?: Game.DEFAULT_PREFIX
        val prefixDir = paths.prefix(prefixId)
        val cacheDir = paths.gameCache(playGame?.id ?: TOOLS_CACHE)
        val mounts = drives()
        val display = screen()
        val hostHz = display.refreshHz.coerceIn(24, 240)
        val effectiveDisplayHz =
            resolved.items.firstOrNull { it.spec.id == "display.frameRate" }?.value?.toIntOrNull()
                ?.coerceIn(24, hostHz)
                ?: hostHz
        val (gpuName, adreno) = gpu()
        val driverPreference =
            resolved.items.firstOrNull { it.spec.id == VulkanDriverRouter.DRIVER_SETTING_ID }?.value
                ?: VulkanDriverRouter.DRIVER_AUTO
        val importedDriver = scopeGame?.id?.let { vulkanDrivers?.selectedForGame(it) }
        val selectedDriver =
            VulkanDriverRouter.select(
                selectedRuntime,
                gpuName,
                adreno,
                driverPreference,
                importedDriver,
            )
        val config =
            EffectiveConfig.build(
                resolved,
                engineEnv(
                    paths,
                    selectedRuntime,
                    prefixDir,
                    cacheDir,
                    recordShaders = playGame != null,
                    selectedDriver = selectedDriver,
                    displayHz = effectiveDisplayHz,
                ),
                playGame?.detectedAppId,
                engineDllOverrides(selectedRuntime, prefixDir),
                extraEnv = extras.env,
            )

        val warnings = ArrayList<String>()
        selectedDriver?.warning?.let(warnings::add)
        val appliedFixNotes = ArrayList<String>()
        if (gameModeNote != null) appliedFixNotes += gameModeNote
        val installScript =
            playGame?.let {
                InstallScriptParser.parseGameDir(
                    gameDir = it.directory,
                    exeDir = it.exeDirectory,
                    installDosDir = PrefixDrives.toDosPath(it.directory, mounts),
                )
            }
        val installScriptRegistry = installScript?.registryEntries.orEmpty()
        if (installScriptRegistry.isNotEmpty()) {
            appliedFixNotes += "installscript(reg=${installScriptRegistry.size})"
        }
        val matchingRules = if (playGame != null) scopeMatchingRules else emptyList()
        val fixRegistryEntries = GameFixActions.toLaunchRegistryEntries(matchingRules)
        val fixIniPatches = matchingRules.flatMap { it.iniPatches }
        val command: List<String>
        val workingDir: File
        val title: String
        when (target) {
            is LaunchTarget.Play -> {
                val baseExe = extras.executableOverride ?: File(target.game.exePath)
                val rewrite =
                    if (extras.executableOverride == null) {
                        GameFixActions.resolveExeRewrite(baseExe, matchingRules, target.game.directory)
                    } else {
                        null
                    }
                val exe = rewrite?.first ?: baseExe
                if (rewrite != null) {
                    appliedFixNotes += "exeRewrite ${rewrite.second.from} -> ${rewrite.second.to}"
                }
                if (!exe.isFile) {
                    warnings += context.sdkString(
                        R.string.amphora_warn_missing_exe,
                        "File not found: ${exe.path} (moved, or missing storage permission)",
                        exe.path,
                    )
                }
                if (!target.game.arch.native && selectedRuntime.manifest.fex == null) {
                    warnings += context.sdkString(
                        R.string.amphora_warn_needs_fex,
                        "${target.game.arch.label} binaries require FEX (${Component.Fex.milestone}), not included in this recipe",
                        target.game.arch.label,
                        Component.Fex.milestone,
                    )
                }
                command = listOf(PrefixDrives.toDosPath(exe, mounts)) + extras.args + config.args
                workingDir = extras.workingDirOverride ?: target.game.exeDirectory
                title = target.game.title
            }
            is LaunchTarget.Tool -> {
                command = target.tool.command + extras.args
                workingDir = extras.workingDirOverride ?: target.game?.directory ?: paths.home
                val toolTitle = context.sdkString(target.tool.titleRes, target.tool.title)
                title = target.game?.let { "$toolTitle · ${it.title}" } ?: toolTitle
            }
        }
        val id = sessionId(now, title)
        val desktop = Resolution.resolve(config.resolution, config.customResolution, display.width, display.height)
        val spec =
            SessionSpec(
                id = id,
                title = title,
                gameId = playGame?.id,
                runtimeName = selectedRuntime.manifest.name,
                loader = selectedRuntime.loader.path,
                server = selectedRuntime.server.path,
                unixLibDir = selectedRuntime.unixLibDir.path,
                prefixDir = prefixDir.path,
                workingDir = workingDir.path,
                command = command,
                env = config.envMap(),
                desktopWidth = desktop.width,
                desktopHeight = desktop.height,
                scale = config.scale,
                dpi = config.dpi,
                frameRate = config.frameRate,
                hud = config.hud,
                touchMode = config.touchMode,
                kbmPreset = config.kbmPreset,
                gamepadMode = config.gamepadMode,
                preferVirtualGamepad = extras.preferVirtualGamepad &&
                    resolved[SettingsCatalog.KBM_PRESET].source == ValueSource.Default,
                backgroundPause = config.backgroundPause,
                iconPath = playGame?.let { paths.cover(it.id).takeIf { f -> f.isFile && f.length() > 0L }?.path },
                exePath = playGame?.exePath,
                executableOverride = extras.executableOverride?.path,
                auxiliary = extras.auxiliary || target is LaunchTarget.Tool,
                logFile = paths.log(id).path,
                recordFile = paths.currentSession.path,
                lockFile = paths.sessionLock.path,
                createdAt = now,
            )
        return Plan(
            spec = spec,
            config = config,
            warnings = warnings,
            cacheDir = cacheDir,
            drives = mounts,
            redactedEnvKeys = extras.redactedEnvKeys,
            registryEntries = installScriptRegistry + fixRegistryEntries + extras.registryEntries,
            iniPatches = fixIniPatches,
            appliedFixNotes = appliedFixNotes,
            fexVersion = selectedRuntime.manifest.fex?.let { "${it.version}:${it.commit}" },
            runtime = selectedRuntime,
        )
    }

    /** Removes any stale `<prefix>/amphora-dxvk.conf` left by older builds; DXVK overrides now use `DXVK_CONFIG`. */
    fun cleanStaleDxvkConfig(plan: Plan) {
        val file = File(plan.spec.prefixDir, DXVK_CONFIG_FILE)
        if (file.isFile) {
            file.delete()
        }
    }

    /**
     * Prepares the per-game cache layout: creates `fex-emu/` (migrating any legacy DiskCache out
     * of `userdata/<prefix>/steamuser/AppData/Local/fex-emu`) and removes legacy multi-file
     * `mesa_shader_cache/` now replaced by `mesa_shader_cache_db/`.
     */
    fun prepareCacheDir(plan: Plan, prefixId: String) {
        plan.cacheDir.mkdirs()
        plan.fexVersion?.let { FexCacheManager.prepare(plan.cacheDir, it) }
        val fexCacheDir = File(plan.cacheDir, "fex-emu").apply { mkdirs() }
        val legacyFexRoot = File(paths.userdata(prefixId), "steamuser/AppData/Local/fex-emu")
        val legacyDiskCache = File(legacyFexRoot, "DiskCache")
        if (legacyDiskCache.isDirectory) {
            legacyDiskCache.listFiles().orEmpty().forEach { child ->
                val target = File(fexCacheDir, child.name)
                if (!target.exists()) child.renameTo(target)
            }
            legacyFexRoot.deleteRecursively()
        }
        val legacyMesaDir = File(plan.cacheDir, "mesa_shader_cache")
        if (legacyMesaDir.isDirectory) {
            legacyMesaDir.deleteRecursively()
        }
        plan.spec.env["WRAPPER_CACHE_DIR"]?.let { File(it).mkdirs() }
        plan.spec.env["AMPHORA_VULKAN_CUSTOM_CACHE_DIR"]?.let { File(it).mkdirs() }
        plan.spec.env["AMPHORA_VULKAN_CUSTOM_D3D_CACHE_DIR"]?.let { File(it).mkdirs() }
        if (VulkanDriverRouter.isWrapperHal(plan.spec.env["WINE_ANDROID_VULKAN_HAL"])) {
            File(plan.cacheDir, VulkanDriverRouter.WRAPPER_MESA_SUBDIR).mkdirs()
            File(plan.cacheDir, VulkanDriverRouter.WRAPPER_D3D_SUBDIR).mkdirs()
        }
        if (VulkanDriverRouter.isPanvkHal(plan.spec.env["WINE_ANDROID_VULKAN_HAL"])) {
            File(plan.cacheDir, VulkanDriverRouter.PANVK_MESA_SUBDIR).mkdirs()
            File(plan.cacheDir, VulkanDriverRouter.PANVK_D3D_SUBDIR).mkdirs()
        }
        if (plan.spec.gameId != null) {
            FossilizeReplayer.ensureDirs(plan.cacheDir)
        }
    }

    private fun sessionId(now: Long, title: String): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date(now))
        val slug = title.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "-").trim('-').take(24).trimEnd('-')
        val base = if (slug.isEmpty()) stamp else "$stamp-$slug"
        // An immediate relaunch must not inherit an earlier dispatch or exit receipt.
        return if (paths.log(base).exists()) "$base-${UUID.randomUUID()}" else base
    }

    internal companion object {
        const val TOOLS_CACHE = "tools"
        const val DXVK_CONFIG_FILE = "amphora-dxvk.conf"
        private const val BATTERY_MODE_FPS = "60"
        private const val BATTERY_MODE_COMPILER_THREADS = "2"

        /**
         * Honors Android's system Battery Game Mode without ever overriding user global/per-game
         * settings or maintained per-game fixes (strictly Layer-1 [ValueSource.Default] only).
         */
        internal fun applyAndroidGameModeDefaults(
            resolved: ResolvedSettings,
            mode: Int,
        ): Pair<ResolvedSettings, String?> {
            if (mode != GameManager.GAME_MODE_BATTERY) return resolved to null
            val adjusted = ArrayList<String>(2)
            val items =
                resolved.items.map { item ->
                    if (item.source != ValueSource.Default) return@map item
                    when (item.spec.id) {
                        "display.frameRate" -> {
                            adjusted += "fps=$BATTERY_MODE_FPS"
                            item.copy(value = BATTERY_MODE_FPS)
                        }
                        "d3d.compilerThreads" -> {
                            adjusted += "compilerThreads=$BATTERY_MODE_COMPILER_THREADS"
                            item.copy(value = BATTERY_MODE_COMPILER_THREADS)
                        }
                        else -> item
                    }
                }
            if (adjusted.isEmpty()) return resolved to null
            return resolved.copy(items = items) to "android-game-mode(battery: ${adjusted.joinToString(", ")})"
        }
    }
}
