package build.amphora.sdk.settings

import androidx.annotation.StringRes
import build.amphora.sdk.R
import build.amphora.sdk.engine.Component
import build.amphora.sdk.engine.GameFix
import build.amphora.sdk.internal.settings.CoreSettingsBridge

/** Which layer a value came from (13 §2, D15), lowest first. */
public sealed interface ValueSource {
    /** Canonical English name, for logs and tests; host UIs use [labelRes]. */
    public val label: String

    /** The localized form of [label]. */
    @get:StringRes
    public val labelRes: Int

    /** The recipe's default; the user did not change it. */
    public data object Default : ValueSource {
        override val label: String = "Recipe default"
        override val labelRes: Int = R.string.amphora_source_default
    }

    /** The user's global value. */
    public data object Global : ValueSource {
        override val label: String = "Global setting"
        override val labelRes: Int = R.string.amphora_source_global
    }

    /** A maintained per-game fix; [fix] says why and where it comes from. */
    public data class Fix(val fix: GameFix) : ValueSource {
        override val label: String = "Built-in game fix"
        override val labelRes: Int = R.string.amphora_source_fix
    }

    /** The user's per-game value. */
    public data object Game : ValueSource {
        override val label: String = "Per-game override"
        override val labelRes: Int = R.string.amphora_source_game
    }
}

/** Whether a setting can do anything with the installed recipe. */
public sealed interface Availability {
    public data object Available : Availability

    /** The setting does not apply to the current platform target. */
    public data object UnsupportedPlatform : Availability

    /** The recipe lacks a component; the value is kept but has no effect yet. */
    public data class NeedsComponent(val component: Component) : Availability

    /** The SDK side is not built yet. */
    public data class Planned(val note: String) : Availability
}

/** A setting with its final value and how it got there. */
public data class ResolvedSetting(
    val spec: SettingSpec,
    val value: String,
    val source: ValueSource,
    /** The user's raw values, when set (and valid for the scope). */
    val globalValue: String?,
    val gameValue: String?,
    /** A maintained fix that applies to this game, even if the user's game value wins. */
    val fix: GameFix?,
    /** Stored values that failed validation and were ignored, by layer. */
    val invalid: List<ValueSource>,
    val availability: Availability,
) {
    /** Differs from the recipe default because of any layer. */
    val modified: Boolean get() = source != ValueSource.Default

    /**
     * True when our fix overrides the user's global value: the UI must say so,
     * with the fix's reason (D15).
     */
    val fixOverridesGlobal: Boolean get() = source is ValueSource.Fix && globalValue != null && globalValue != value
}

/** Every setting resolved for one context: global, or one game. */
public data class ResolvedSettings(
    val items: List<ResolvedSetting>,
    /** Null for the global context. */
    val gameId: String?,
) {
    private val byId = items.associateBy { it.spec.id }

    /** The resolved setting with [id]; every catalog id is present. */
    public operator fun get(id: String): ResolvedSetting = byId[id] ?: error("unknown setting $id")

    /** The final value of setting [id]. */
    public fun value(id: String): String = get(id).value

    /** Whether [spec] should be shown, given visibleWhen conditions. */
    public fun visible(spec: SettingSpec): Boolean = spec.visibleWhen?.let { (id, v) -> byId[id]?.value == v } ?: true
}

/**
 * D15: recipe default < user global < our per-game fix < user per-game.
 * Delegated to `amphora-core` so Android and macOS share one resolver.
 */
internal object SettingsResolver {
    fun resolve(
        specs: List<SettingSpec>,
        components: Set<Component>,
        global: Map<String, String>,
        game: GameLayer?,
    ): ResolvedSettings = CoreSettingsBridge.resolveSettings(specs, components, global, game)

    fun availability(spec: SettingSpec, components: Set<Component>): Availability =
        CoreSettingsBridge.availability(spec, components)
}

/** The per-game layers: the user's values and the fixes that match the game. */
internal data class GameLayer(val gameId: String, val values: Map<String, String>, val fixes: List<GameFix>)
