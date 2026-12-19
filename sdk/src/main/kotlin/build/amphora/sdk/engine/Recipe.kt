package build.amphora.sdk.engine

import androidx.annotation.StringRes
import build.amphora.sdk.R
import build.amphora.sdk.internal.settings.CoreSettingsBridge
import build.amphora.sdk.session.LaunchRegistryEntry
import build.amphora.sdk.session.RegistryHive
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The one fixed combination the SDK runs (12 §2.1): which runtime build, what
 * it contains, and the per-game fixes we maintain. Versioned as a whole; a new
 * recipe id means prefixes are rebuilt rather than migrated (D11).
 *
 * Shipped as an asset (`assets/amphora/recipe.json`), parsed by `amphora-core`.
 */
@Serializable
public data class Recipe(
    val id: String,
    val runtime: RuntimeArtifact,
    /** What the runtime provides; settings that need anything else are shown as unavailable. */
    val components: Set<Component>,
    /** Layer 3 of the settings resolution (13 §2). */
    val fixes: List<GameFix> = emptyList(),
    /** Optional shared Fossilize shader cache base URL (e.g. Cloudflare Worker + R2). */
    val shaderCacheUrl: String? = null,
    /**
     * Wine Mono, the .NET Framework replacement: pinned to the version the
     * runtime's Wine expects but kept out of the runtime archive and installed
     * only on demand ([MonoManager]). Null when the recipe offers none.
     */
    val mono: AddonArtifact? = null,
    /**
     * Strictly monotonic sequence number used by the signed runtime OTA channel
     * to guarantee a lagging remote manifest can never downgrade a newer APK.
     */
    val channelSeq: Int = 0,
    /**
     * Strictly monotonic sequence number for bundled per-game fixes (`fixesSeq`):
     * OTA snapshots are accepted only when their `channelSeq > fixesSeq`.
     */
    val fixesSeq: Int = 0,
    /** Target runtime slug (e.g. `android-arm64-bionic` / `macos-arm64-darwin`). */
    val target: String = RuntimeManifest.TARGET_ANDROID,
) {
    /** Unified `amphora-core` JSON parser (single schema across Android and macOS). */
    public companion object {
        public fun parse(json: String): Recipe = CoreSettingsBridge.parseRecipe(json)
    }
}

/** A runtime build published by amphora-engine. */
@Serializable
public data class RuntimeArtifact(
    val name: String,
    val url: String,
    val sha256: String,
    /** Archive size in bytes. */
    val size: Long,
    /** Files and bytes once extracted, excluding the manifest itself. */
    val files: Int,
    val bytes: Long,
) {
    /** Expected archive filename for downloads and side-loading. */
    public val archiveName: String get() = "$name.tar.xz"
}

/**
 * An upstream archive the SDK downloads on demand and verifies only by its
 * checksum, e.g. WineHQ's `wine-mono-<version>-x86.tar.xz`. Everything in it
 * sits under one top-level directory, [root], which is stripped on extraction.
 */
@Serializable
public data class AddonArtifact(
    val name: String,
    val version: String,
    val url: String,
    val sha256: String,
    /** Archive size in bytes. */
    val size: Long,
    /** Regular files and their bytes once extracted. */
    val files: Int,
    val bytes: Long,
) {
    /** The archive's single top-level directory: `wine-mono-10.4.1`. */
    public val root: String get() = "$name-$version"
}

/** Parts of the stack a recipe can contain. */
@Serializable
public enum class Component(
    /** Canonical English name, for logs and tests; host UIs use [labelRes]. */
    public val label: String,
    /** The localized form of [label]. */
    @get:StringRes public val labelRes: Int,
    /** Milestone that brings it, for "not in this recipe yet" hints. */
    public val milestone: String,
) {
    @SerialName("wine")
    Wine("Wine", R.string.amphora_component_wine, "M1"),

    @SerialName("fex")
    Fex("FEX", R.string.amphora_component_fex, "M2"),

    @SerialName("dxvk")
    Dxvk("DXVK", R.string.amphora_component_dxvk, "M3"),

    @SerialName("vkd3d")
    Vkd3d("vkd3d-proton", R.string.amphora_component_vkd3d, "M3"),

    @SerialName("mesa")
    Mesa("Mesa (Turnip)", R.string.amphora_component_mesa, "M3"),

    @SerialName("opengl")
    OpenGl("OpenGL (Zink)", R.string.amphora_component_opengl, "M3"),

    @SerialName("audio")
    Audio("Audio", R.string.amphora_component_audio, "M3"),

    @SerialName("media")
    Media("Media", R.string.amphora_component_media, "M3"),

    @SerialName("kosmickrisp")
    KosmicKrisp("KosmicKrisp", R.string.amphora_component_kosmickrisp, "macOS"),

    @SerialName("dxmt")
    Dxmt("DXMT", R.string.amphora_component_dxmt, "macOS"),

    @SerialName("mullion")
    Mullion("Mullion", R.string.amphora_component_mullion, "macOS"),
}

/** Declarative registry entry inside a maintained per-game fix (applied before launch). */
@Serializable
public data class FixRegistryAction(
    val hive: RegistryHive,
    val keyPath: String,
    val valueName: String? = null,
    val stringValue: String? = null,
    val dwordValue: Int? = null,
) {
    /** Converts this fix action into a [LaunchRegistryEntry] for the pre-launch registry patcher. */
    public fun toLaunchEntry(): LaunchRegistryEntry = LaunchRegistryEntry(
        hive = hive,
        keyPath = keyPath,
        valueName = valueName,
        stringValue = stringValue,
        dwordValue = dwordValue,
    )
}

/**
 * Declarative INI patch inside a maintained per-game fix.
 *
 * [path] uses a sandboxed scope prefix:
 * - `game:<rel>` relative to the game's executable directory
 * - `prefix:<rel>` relative to `<prefix>/drive_c`
 * - `users:<rel>` relative to `<prefix>/drive_c/users/steamuser`
 */
@Serializable
public data class FixIniPatch(
    val path: String,
    val section: String,
    val key: String,
    val value: String,
    val onlyIfMissing: Boolean = true,
)

/** Declarative launcher bypass: when launching [from], run relative [to] instead if present on disk. */
@Serializable
public data class FixExeRewrite(val from: String, val to: String)

/** A per-game compatibility fix we maintain (13 §2, layer 3). */
@Serializable
public data class GameFix(
    val match: FixMatch,
    /** Setting id → value. May be empty when the fix only carries declarative actions. */
    val values: Map<String, String> = emptyMap(),
    /** Shown to the user when the fix overrides their global setting or applies actions. */
    val reason: String,
    /** Where the fix comes from: a Proton table, an issue, a test run. */
    val source: String,
    /** Optional registry entries written to the prefix before launch. */
    val registry: List<FixRegistryAction> = emptyList(),
    /** Optional INI patches applied idempotently before launch. */
    val iniPatches: List<FixIniPatch> = emptyList(),
    /** Optional launcher bypass rewriting the launched `.exe` inside the game directory. */
    val exeRewrite: FixExeRewrite? = null,
    /** Optional recommended Windows redistributable slugs (e.g. `vcrun2022`, `directx_jun2010`). */
    val addons: List<String> = emptyList(),
    /** Optional platform slugs restricting where this fix applies; empty means all platforms. */
    val platforms: List<String> = emptyList(),
) {
    /** True when this fix carries any declarative compatibility action beyond settings [values]. */
    public val hasActions: Boolean
        get() = registry.isNotEmpty() || iniPatches.isNotEmpty() || exeRewrite != null || addons.isNotEmpty()
}

/** Matches when any given field matches. */
@Serializable
public data class FixMatch(val exeSha256: String? = null, val exeName: String? = null, val steamAppId: Long? = null)
