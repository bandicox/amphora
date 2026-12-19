package build.amphora.sdk.settings

import build.amphora.core.parseDllOverrides as coreParseDllOverrides
import build.amphora.core.parseEnvLines as coreParseEnvLines
import build.amphora.core.parseResolution as coreParseResolution
import build.amphora.core.resolveResolution as coreResolveResolution
import build.amphora.core.splitLaunchArgs as coreSplitLaunchArgs
import build.amphora.sdk.R

/** Width and height of a Wine desktop. */
public data class Resolution(val width: Int, val height: Int) {
    override fun toString(): String = "${width}x$height"

    /** Parsing and the `"screen"`/`"custom"` resolution modes (delegated to `amphora-core`). */
    public companion object {
        /** `"1280x720"` → a [Resolution], or null for text that is not a sane size. */
        public fun parse(text: String): Resolution? =
            coreParseResolution(text)?.let { Resolution(it.width.toInt(), it.height.toInt()) }

        /**
         * The desktop for a resolution setting. "screen" keeps the 720p height
         * and takes the width from the screen's aspect ratio, rounded down to a
         * multiple of 8.
         */
        public fun resolve(choice: String, custom: String, screenWidth: Int, screenHeight: Int): Resolution {
            val r =
                coreResolveResolution(
                    choice = choice,
                    custom = custom,
                    screenWidth = screenWidth.coerceAtLeast(0).toUInt(),
                    screenHeight = screenHeight.coerceAtLeast(0).toUInt(),
                )
            return Resolution(r.width.toInt(), r.height.toInt())
        }
    }
}

internal fun checkResolution(value: String): TextValidationError? =
    if (value.isEmpty() || Resolution.parse(value) != null) {
        null
    } else {
        TextValidationError(
            R.string.amphora_val_resolution,
            "Use WxH (e.g. 1280x800); width 640–3840 (multiple of 8), height 360–2160",
        )
    }

/** "a,b=n,b;c=" → [(a, n,b), (b, n,b), (c, "")]. Null when malformed. */
internal fun parseDllOverridesOrNull(text: String): List<Pair<String, String>>? =
    coreParseDllOverrides(text)?.map { it.key to it.value }

internal fun parseDllOverrides(text: String): List<Pair<String, String>> = parseDllOverridesOrNull(text).orEmpty()

internal fun checkDllOverrides(value: String): TextValidationError? = if (parseDllOverridesOrNull(value) != null) {
    null
} else {
    TextValidationError(
        R.string.amphora_val_dll_overrides,
        "Use format like d3dx9_43=n,b;xinput1_3=b (modes: n, b, n,b, b,n, or empty)",
    )
}

/** Splits a command line: whitespace separates, single or double quotes group. Null on unbalanced quotes. */
public fun splitArgs(text: String): List<String>? = coreSplitLaunchArgs(text)

/** NAME=value lines; blank lines and # comments ignored. Null when a line is malformed. */
internal fun parseEnvOrNull(text: String): List<Pair<String, String>>? =
    coreParseEnvLines(text)?.map { it.key to it.value }

internal fun parseEnv(text: String): List<Pair<String, String>> = parseEnvOrNull(text).orEmpty()

internal fun checkEnv(value: String): TextValidationError? = if (parseEnvOrNull(value) != null) {
    null
} else {
    TextValidationError(
        R.string.amphora_val_env,
        "One NAME=value per line; names may contain letters, digits, and underscores",
    )
}
