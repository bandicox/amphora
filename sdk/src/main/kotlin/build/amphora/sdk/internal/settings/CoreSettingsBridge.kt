package build.amphora.sdk.internal.settings

import android.content.Context
import build.amphora.core.AddonArtifact as CoreAddonArtifact
import build.amphora.core.ChannelSyncStatus
import build.amphora.core.ChoiceOption as CoreChoiceOption
import build.amphora.core.Component as CoreComponent
import build.amphora.core.FixExeRewrite as CoreFixExeRewrite
import build.amphora.core.FixIniPatch as CoreFixIniPatch
import build.amphora.core.FixMatch as CoreFixMatch
import build.amphora.core.FixRegistryAction as CoreFixRegistryAction
import build.amphora.core.FixesChannelSession
import build.amphora.core.FixesSyncConfig
import build.amphora.core.FixesSyncStep
import build.amphora.core.GameFix as CoreGameFix
import build.amphora.core.GameIdentity
import build.amphora.core.GameSettingsLayer
import build.amphora.core.HttpGetResponse
import build.amphora.core.Recipe as CoreRecipe
import build.amphora.core.RegistryHive as CoreRegistryHive
import build.amphora.core.RuntimeTarget
import build.amphora.core.SettingAvailability as CoreSettingAvailability
import build.amphora.core.SettingDoc as CoreSettingDoc
import build.amphora.core.SettingErrorCode
import build.amphora.core.SettingGroup as CoreSettingGroup
import build.amphora.core.SettingLevel as CoreSettingLevel
import build.amphora.core.SettingScope as CoreSettingScope
import build.amphora.core.SettingSpec as CoreSettingSpec
import build.amphora.core.SettingValidationError
import build.amphora.core.SettingValueKind
import build.amphora.core.TextValidationRule
import build.amphora.core.ValueSource as CoreValueSource
import build.amphora.core.channelSyncStatusCode
import build.amphora.core.loadCachedFixes as coreLoadCachedFixes
import build.amphora.core.parseRecipeJsonForTarget
import build.amphora.core.resolveSettings as coreResolveSettings
import build.amphora.core.sanitizeFixesForTarget
import build.amphora.core.settingAvailability as coreSettingAvailability
import build.amphora.sdk.R
import build.amphora.sdk.engine.AddonArtifact
import build.amphora.sdk.engine.Component
import build.amphora.sdk.engine.FixExeRewrite
import build.amphora.sdk.engine.FixIniPatch
import build.amphora.sdk.engine.FixMatch
import build.amphora.sdk.engine.FixRegistryAction
import build.amphora.sdk.engine.GameFix
import build.amphora.sdk.engine.Recipe
import build.amphora.sdk.engine.RuntimeManifest
import build.amphora.sdk.internal.AmphoraLog
import build.amphora.sdk.internal.LocaleWrap
import build.amphora.sdk.internal.engine.CoreRuntimeBridge
import build.amphora.sdk.internal.engine.CoreRuntimeBridge.toCore
import build.amphora.sdk.internal.engine.CoreRuntimeBridge.toCoreKeys
import build.amphora.sdk.internal.engine.CoreRuntimeBridge.toSdk
import build.amphora.sdk.internal.sdkString
import build.amphora.sdk.internal.session.ShaderCacheSync
import build.amphora.sdk.library.Game
import build.amphora.sdk.session.RegistryHive
import build.amphora.sdk.settings.Availability
import build.amphora.sdk.settings.GameLayer
import build.amphora.sdk.settings.ResolvedSetting
import build.amphora.sdk.settings.ResolvedSettings
import build.amphora.sdk.settings.SettingGroup
import build.amphora.sdk.settings.SettingLevel
import build.amphora.sdk.settings.SettingScope
import build.amphora.sdk.settings.SettingSpec
import build.amphora.sdk.settings.SettingType
import build.amphora.sdk.settings.SettingsCatalog
import build.amphora.sdk.settings.ValueSource
import java.io.File
import kotlinx.coroutines.CancellationException

/**
 * Thin Android host bridge over `amphora-core` S2 (`recipe`, `settings`, and `fixes`):
 * - Parses `recipe.json` via `amphora-core` (single schema across Android and macOS).
 * - Drives Sans-I/O `FixesChannelSession` over [CoreRuntimeBridge.httpGet] with full-snapshot semantics.
 * - Delegates D15 settings resolution, validation, and mutation planning to `amphora-core`.
 */
internal object CoreSettingsBridge {
    internal const val SUCCESS_TTL_MS: Long = 6L * 60L * 60L * 1000L

    internal data class FixesSyncOutcome(val status: String, val fixes: List<GameFix>? = null)

    internal fun parseRecipe(json: String): Recipe =
        parseRecipeJsonForTarget(json, RuntimeTarget.ANDROID_ARM64_BIONIC).toSdk()

    /**
     * Loads previously synced OTA fixes from [fixesDir].
     *
     * Full-snapshot semantics:
     * - Returns `null` when no verified OTA snapshot newer than [minChannelSeq] is cached
     *   (or was purged after app upgrade / tamper).
     * - Returns a non-null list (including `emptyList()`) when a verified OTA snapshot is present on disk.
     */
    internal fun loadCachedFixes(
        fixesDir: File,
        trustedPublicKeys: Map<String, ByteArray> = ShaderCacheSync.TRUSTED_PUBLIC_KEYS,
        minChannelSeq: Int = 0,
    ): List<GameFix>? = coreLoadCachedFixes(
        fixesDir = fixesDir.path,
        target = RuntimeTarget.ANDROID_ARM64_BIONIC,
        trustedKeys = trustedPublicKeys.toCoreKeys(),
        minChannelSeq = minChannelSeq.coerceAtLeast(0).toUInt(),
    )?.fixes?.map { it.toSdk() }

    /**
     * Drives `amphora-core`'s Sans-I/O `FixesChannelSession` over [httpGet].
     * Returns non-null [FixesSyncOutcome.fixes] only when a fresh verified snapshot newer
     * than [minChannelSeq] was persisted.
     */
    internal fun syncFixes(
        baseUrl: String?,
        fixesDir: File,
        nowMs: Long = System.currentTimeMillis(),
        trustedPublicKeys: Map<String, ByteArray> = ShaderCacheSync.TRUSTED_PUBLIC_KEYS,
        minChannelSeq: Int = 0,
        force: Boolean = false,
        httpGet: (url: String, maxBytes: Int) -> CoreRuntimeBridge.HttpResponse = CoreRuntimeBridge::httpGet,
    ): FixesSyncOutcome {
        val session = FixesChannelSession(
            FixesSyncConfig(
                baseUrl = baseUrl,
                fixesDir = fixesDir.path,
                target = RuntimeTarget.ANDROID_ARM64_BIONIC,
                trustedKeys = trustedPublicKeys.toCoreKeys(),
                minChannelSeq = minChannelSeq.coerceAtLeast(0).toUInt(),
                force = force,
            ),
        )
        return session.use { s ->
            var step = s.begin(nowMs)
            while (step is FixesSyncStep.Fetch) {
                val req = step.request
                step = try {
                    val resp = httpGet(req.url, req.maxBytes.toInt())
                    s.advance(HttpGetResponse(resp.code.toUShort(), resp.bytes), nowMs)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AmphoraLog.w("fixes-sync: sync failed", e)
                    s.failTransport(e.message ?: e.javaClass.simpleName, nowMs)
                }
            }
            val done = step as FixesSyncStep.Done
            val statusCode = channelSyncStatusCode(done.status)
            if (done.status == ChannelSyncStatus.Updated && done.snapshot != null) {
                AmphoraLog.i(
                    "fixes-sync: updated ${done.snapshot!!.fixes.size} per-game fix(es) (${done.snapshot!!.updatedAt})",
                )
            }
            FixesSyncOutcome(statusCode, done.snapshot?.fixes?.map { it.toSdk() })
        }
    }

    internal fun sanitizeFixes(fixes: List<GameFix>): List<GameFix> =
        sanitizeFixesForTarget(fixes.map { it.toCore() }, RuntimeTarget.ANDROID_ARM64_BIONIC).map { it.toSdk() }

    internal fun resolveSettings(
        specs: List<SettingSpec>,
        components: Set<Component>,
        global: Map<String, String>,
        game: GameLayer?,
    ): ResolvedSettings {
        val specById = specs.associateBy { it.id }
        // Keep exact GameFix instances (preserving reference equality for callers/tests).
        val fixByCore = game?.fixes?.associateBy { it.toCore() }.orEmpty()
        val coreResolved = coreResolveSettings(
            specs = specs.map { it.toCore() },
            target = RuntimeTarget.ANDROID_ARM64_BIONIC,
            components = components.map { it.toCore() },
            global = global,
            game = game?.let {
                GameSettingsLayer(
                    gameId = it.gameId,
                    values = it.values,
                    fixes = it.fixes.map { f -> f.toCore() },
                )
            },
        )
        val items = coreResolved.items.map { item ->
            val spec = specById[item.specId] ?: error("unknown spec ${item.specId}")
            // Synthetic specs with custom Kotlin text validators (in unit tests) are validated
            // identically if their rule wasn't a built-in Rust rule.
            if (spec.type is SettingType.Text && textRuleFor(spec.id) == TextValidationRule.NONE) {
                resolveCustomTextSpec(spec, components, global, game)
            } else {
                ResolvedSetting(
                    spec = spec,
                    value = item.value,
                    source = item.source.toSdk(fixByCore),
                    globalValue = item.globalValue,
                    gameValue = item.gameValue,
                    fix = item.fix?.let { fixByCore[it] ?: it.toSdk() },
                    invalid = item.invalid.map { it.toSdk(fixByCore) },
                    availability = item.availability.toSdk(),
                )
            }
        }
        return ResolvedSettings(items, coreResolved.gameId)
    }

    private fun resolveCustomTextSpec(
        spec: SettingSpec,
        components: Set<Component>,
        global: Map<String, String>,
        game: GameLayer?,
    ): ResolvedSetting {
        val invalid = ArrayList<ValueSource>()
        fun accept(raw: String?, source: ValueSource): String? {
            if (raw == null) return null
            if (spec.type.validate(raw) != null) {
                invalid += source
                return null
            }
            return raw
        }
        val g = if (spec.scope.global) accept(global[spec.id], ValueSource.Global) else null
        val fix = if (game != null && spec.scope.game) game.fixes.lastOrNull { spec.id in it.values } else null
        val fixValue = fix?.let { accept(it.values[spec.id], ValueSource.Fix(it)) }
        val gv = if (game != null && spec.scope.game) accept(game.values[spec.id], ValueSource.Game) else null
        val (value, source) = when {
            gv != null -> gv to ValueSource.Game
            fix != null && fixValue != null -> fixValue to ValueSource.Fix(fix)
            g != null -> g to ValueSource.Global
            else -> spec.default to ValueSource.Default
        }
        return ResolvedSetting(
            spec = spec,
            value = value,
            source = source,
            globalValue = g,
            gameValue = gv,
            fix = fix,
            invalid = invalid,
            availability = availability(spec, components),
        )
    }

    internal fun availability(spec: SettingSpec, components: Set<Component>): Availability = coreSettingAvailability(
        spec = spec.toCore(),
        target = RuntimeTarget.ANDROID_ARM64_BIONIC,
        components = components.map { it.toCore() },
    ).toSdk()

    internal fun formatError(context: Context?, settingId: String, error: SettingValidationError): String {
        val wrapped = context?.let { LocaleWrap.wrap(it) }
        val spec = SettingsCatalog[settingId]
        val title = spec?.let { s -> wrapped?.let { s.doc.title(it) } ?: s.doc.title } ?: settingId
        return when (error.code) {
            SettingErrorCode.UNKNOWN_SETTING ->
                context.sdkString(R.string.amphora_err_unknown_setting, "Unknown setting: $settingId", settingId)
            SettingErrorCode.GAME_ONLY ->
                context.sdkString(R.string.amphora_err_setting_game_only, "\"$title\" can only be set per game", title)
            SettingErrorCode.GLOBAL_ONLY ->
                context.sdkString(
                    R.string.amphora_err_setting_global_only,
                    "\"$title\" can only be set globally",
                    title,
                )
            SettingErrorCode.UNSUPPORTED_PLATFORM ->
                context.sdkString(
                    R.string.amphora_err_setting_unsupported_platform,
                    "\"$title\" is not supported on this platform",
                    title,
                )
            SettingErrorCode.INVALID_OPTION -> {
                val bad = error.detail.removePrefix("Invalid option: ")
                wrapped?.getString(R.string.amphora_val_invalid_option, bad) ?: error.detail
            }
            SettingErrorCode.UNAVAILABLE_OPTION -> {
                val bad = error.detail.removePrefix("Option not available yet: ")
                wrapped?.getString(R.string.amphora_val_unavailable_option, bad) ?: error.detail
            }
            SettingErrorCode.INVALID_TOGGLE ->
                wrapped?.getString(R.string.amphora_val_toggle) ?: error.detail
            SettingErrorCode.INVALID_RESOLUTION ->
                wrapped?.getString(R.string.amphora_val_resolution) ?: error.detail
            SettingErrorCode.INVALID_GL_VERSION ->
                wrapped?.getString(R.string.amphora_val_gl_version) ?: error.detail
            SettingErrorCode.INVALID_STEAM_APP_ID ->
                wrapped?.getString(R.string.amphora_val_steam_appid) ?: error.detail
            SettingErrorCode.INVALID_DLL_OVERRIDES ->
                wrapped?.getString(R.string.amphora_val_dll_overrides) ?: error.detail
            SettingErrorCode.UNBALANCED_QUOTES ->
                wrapped?.getString(R.string.amphora_val_unbalanced_quotes) ?: error.detail
            SettingErrorCode.INVALID_ENV ->
                wrapped?.getString(R.string.amphora_val_env) ?: error.detail
            SettingErrorCode.CONTAINS_WHITESPACE ->
                wrapped?.getString(R.string.amphora_val_no_whitespace) ?: error.detail
        }
    }

    internal fun Game.toCoreIdentity(): GameIdentity = GameIdentity(
        gameId = id,
        exeSha256 = exeSha256,
        exeName = exeName,
        detectedAppId = detectedAppId?.takeIf { it > 0L }?.toULong(),
    )

    internal fun Component.toCore(): CoreComponent = when (this) {
        Component.Wine -> CoreComponent.WINE
        Component.Fex -> CoreComponent.FEX
        Component.Dxvk -> CoreComponent.DXVK
        Component.Vkd3d -> CoreComponent.VKD3D
        Component.Mesa -> CoreComponent.MESA
        Component.OpenGl -> CoreComponent.OPEN_GL
        Component.Audio -> CoreComponent.AUDIO
        Component.Media -> CoreComponent.MEDIA
        Component.KosmicKrisp -> CoreComponent.KOSMIC_KRISP
        Component.Dxmt -> CoreComponent.DXMT
        Component.Mullion -> CoreComponent.MULLION
    }

    internal fun CoreComponent.toSdk(): Component = when (this) {
        CoreComponent.WINE -> Component.Wine
        CoreComponent.FEX -> Component.Fex
        CoreComponent.DXVK -> Component.Dxvk
        CoreComponent.VKD3D -> Component.Vkd3d
        CoreComponent.MESA -> Component.Mesa
        CoreComponent.OPEN_GL -> Component.OpenGl
        CoreComponent.AUDIO -> Component.Audio
        CoreComponent.MEDIA -> Component.Media
        CoreComponent.KOSMIC_KRISP -> Component.KosmicKrisp
        CoreComponent.DXMT -> Component.Dxmt
        CoreComponent.MULLION -> Component.Mullion
    }

    internal fun RuntimeTarget.toSlug(): String = when (this) {
        RuntimeTarget.ANDROID_ARM64_BIONIC -> RuntimeManifest.TARGET_ANDROID
        RuntimeTarget.MACOS_ARM64_DARWIN -> "macos-arm64-darwin"
    }

    internal fun targetFromSlug(slug: String): RuntimeTarget = when (slug) {
        RuntimeManifest.TARGET_ANDROID -> RuntimeTarget.ANDROID_ARM64_BIONIC
        "macos-arm64-darwin" -> RuntimeTarget.MACOS_ARM64_DARWIN
        else -> throw IllegalArgumentException("Unknown runtime target: $slug")
    }

    internal fun Recipe.toCore(): CoreRecipe = CoreRecipe(
        target = targetFromSlug(target),
        id = id,
        channelSeq = channelSeq.coerceAtLeast(0).toUInt(),
        fixesSeq = fixesSeq.coerceAtLeast(0).toUInt(),
        shaderCacheUrl = shaderCacheUrl,
        runtime = runtime.toCore(),
        mono = mono?.toCoreAddon(),
        components = components.map { it.toCore() },
        fixes = fixes.map { it.toCore() },
    )

    internal fun CoreRecipe.toSdk(): Recipe = Recipe(
        id = id,
        runtime = runtime.toSdk(),
        components = components.map { it.toSdk() }.toSet(),
        fixes = fixes.map { it.toSdk() },
        shaderCacheUrl = shaderCacheUrl,
        mono = mono?.toSdk(),
        channelSeq = channelSeq.toInt(),
        fixesSeq = fixesSeq.toInt(),
        target = target.toSlug(),
    )

    private fun AddonArtifact.toCoreAddon(): CoreAddonArtifact = CoreAddonArtifact(
        name = name,
        version = version,
        url = url,
        sha256 = sha256,
        size = size.toULong(),
        files = files.toULong(),
        bytes = bytes.toULong(),
    )

    internal fun FixMatch.toCore(): CoreFixMatch = CoreFixMatch(
        exeSha256 = exeSha256,
        exeName = exeName,
        steamAppId = steamAppId?.takeIf { it > 0L }?.toULong(),
    )

    internal fun CoreFixMatch.toSdk(): FixMatch = FixMatch(
        exeSha256 = exeSha256,
        exeName = exeName,
        steamAppId = steamAppId?.toLong(),
    )

    internal fun RegistryHive.toCore(): CoreRegistryHive = when (this) {
        RegistryHive.HKCU -> CoreRegistryHive.HKCU
        RegistryHive.HKLM -> CoreRegistryHive.HKLM
    }

    internal fun CoreRegistryHive.toSdk(): RegistryHive = when (this) {
        CoreRegistryHive.HKCU -> RegistryHive.HKCU
        CoreRegistryHive.HKLM -> RegistryHive.HKLM
    }

    internal fun FixIniPatch.toCore(): CoreFixIniPatch = CoreFixIniPatch(
        path = path,
        section = section,
        key = key,
        value = value,
        onlyIfMissing = onlyIfMissing,
    )

    internal fun CoreFixIniPatch.toSdk(): FixIniPatch = FixIniPatch(
        path = path,
        section = section,
        key = key,
        value = value,
        onlyIfMissing = onlyIfMissing,
    )

    internal fun GameFix.toCore(): CoreGameFix = CoreGameFix(
        matchRule = match.toCore(),
        platforms = platforms.mapNotNull {
            when (it) {
                RuntimeManifest.TARGET_ANDROID -> RuntimeTarget.ANDROID_ARM64_BIONIC
                "macos-arm64-darwin" -> RuntimeTarget.MACOS_ARM64_DARWIN
                else -> null
            }
        },
        values = values,
        reason = reason,
        source = source,
        registry = registry.map {
            CoreFixRegistryAction(
                hive = it.hive.toCore(),
                keyPath = it.keyPath,
                valueName = it.valueName,
                stringValue = it.stringValue,
                dwordValue = it.dwordValue?.toUInt(),
            )
        },
        iniPatches = iniPatches.map { it.toCore() },
        exeRewrite = exeRewrite?.let { CoreFixExeRewrite(it.from, it.to) },
        addons = addons,
    )

    internal fun CoreGameFix.toSdk(): GameFix = GameFix(
        match = matchRule.toSdk(),
        values = values,
        reason = reason,
        source = source,
        registry = registry.map {
            FixRegistryAction(
                hive = it.hive.toSdk(),
                keyPath = it.keyPath,
                valueName = it.valueName,
                stringValue = it.stringValue,
                dwordValue = it.dwordValue?.toInt(),
            )
        },
        iniPatches = iniPatches.map { it.toSdk() },
        exeRewrite = exeRewrite?.let { FixExeRewrite(it.from, it.to) },
        addons = addons,
        platforms = platforms.map { it.toSlug() },
    )

    private fun CoreValueSource.toSdk(fixByCore: Map<CoreGameFix, GameFix>): ValueSource = when (this) {
        CoreValueSource.Default -> ValueSource.Default
        CoreValueSource.Global -> ValueSource.Global
        is CoreValueSource.Fix -> ValueSource.Fix(fixByCore[fix] ?: fix.toSdk())
        CoreValueSource.Game -> ValueSource.Game
    }

    private fun CoreSettingAvailability.toSdk(): Availability = when (this) {
        CoreSettingAvailability.Available -> Availability.Available
        CoreSettingAvailability.UnsupportedPlatform -> Availability.UnsupportedPlatform
        is CoreSettingAvailability.NeedsComponent -> Availability.NeedsComponent(component.toSdk())
        is CoreSettingAvailability.Planned -> Availability.Planned(note)
    }

    private fun textRuleFor(settingId: String): TextValidationRule = when (settingId) {
        SettingsCatalog.RESOLUTION_CUSTOM -> TextValidationRule.RESOLUTION
        "gl.versionOverride" -> TextValidationRule.GL_VERSION
        SettingsCatalog.STEAM_APP_ID -> TextValidationRule.STEAM_APP_ID
        SettingsCatalog.DLL_OVERRIDES -> TextValidationRule.DLL_OVERRIDES
        SettingsCatalog.ARGS -> TextValidationRule.LAUNCH_ARGS
        SettingsCatalog.ENV -> TextValidationRule.ENV_LINES
        SettingsCatalog.WINE_LOG_CUSTOM, "debug.turnip" -> TextValidationRule.NO_WHITESPACE
        else -> TextValidationRule.NONE
    }

    private fun SettingSpec.toCore(): CoreSettingSpec = CoreSettingSpec(
        id = id,
        group = when (group) {
            SettingGroup.Display -> CoreSettingGroup.DISPLAY
            SettingGroup.Direct3D -> CoreSettingGroup.DIRECT3D
            SettingGroup.OpenGL -> CoreSettingGroup.OPEN_GL
            SettingGroup.Translation -> CoreSettingGroup.TRANSLATION
            SettingGroup.Windows -> CoreSettingGroup.WINDOWS
            SettingGroup.AudioInput -> CoreSettingGroup.AUDIO_INPUT
            SettingGroup.Storage -> CoreSettingGroup.STORAGE
            SettingGroup.Debug -> CoreSettingGroup.DEBUG
        },
        level = when (level) {
            SettingLevel.Basic -> CoreSettingLevel.BASIC
            SettingLevel.Advanced -> CoreSettingLevel.ADVANCED
            SettingLevel.Developer -> CoreSettingLevel.DEVELOPER
        },
        kind = when (val t = type) {
            is SettingType.Choice -> SettingValueKind.Choice(
                t.options.map {
                    CoreChoiceOption(
                        key = it.key,
                        label = it.label,
                        labelKey = null,
                        detail = it.detail,
                        detailKey = null,
                        available = it.available,
                    )
                },
            )
            SettingType.Toggle -> SettingValueKind.Toggle
            is SettingType.Text -> SettingValueKind.Text(
                rule = textRuleFor(id),
                placeholder = t.placeholder,
                placeholderKey = "",
                multiline = t.multiline,
            )
        },
        defaultValue = default,
        scope = when (scope) {
            SettingScope.Global -> CoreSettingScope.GLOBAL
            SettingScope.Game -> CoreSettingScope.GAME
            SettingScope.Both -> CoreSettingScope.BOTH
        },
        platforms = listOf(RuntimeTarget.ANDROID_ARM64_BIONIC),
        doc = CoreSettingDoc(
            title = doc.title,
            titleKey = null,
            summary = doc.summary,
            summaryKey = "",
            rationale = doc.rationale,
            rationaleKey = "",
            verify = doc.verify,
            verifyKey = null,
        ),
        targets = targets,
        targetKeys = List(targets.size) { null },
        requires = requires?.toCore(),
        planned = planned,
        plannedKey = null,
        visibleWhenId = visibleWhen?.first,
        visibleWhenValue = visibleWhen?.second,
    )
}
