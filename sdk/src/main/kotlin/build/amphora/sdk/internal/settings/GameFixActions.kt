package build.amphora.sdk.internal.settings

import build.amphora.core.IniBytesMergeStatus
import build.amphora.core.fixMatchesGame
import build.amphora.core.isSafeRelativePath as coreIsSafeRelativePath
import build.amphora.core.isValidScopedIniPath as coreIsValidScopedIniPath
import build.amphora.core.mergeIniBytes
import build.amphora.core.mergeIniText
import build.amphora.core.sanitizeFixActions
import build.amphora.sdk.engine.FixExeRewrite
import build.amphora.sdk.engine.FixIniPatch
import build.amphora.sdk.engine.FixMatch
import build.amphora.sdk.engine.GameFix
import build.amphora.sdk.internal.io.writeAtomically
import build.amphora.sdk.internal.settings.CoreSettingsBridge.toCore
import build.amphora.sdk.internal.settings.CoreSettingsBridge.toSdk
import build.amphora.sdk.library.Game
import build.amphora.sdk.session.LaunchRegistryEntry
import java.io.File
import java.io.IOException

internal object GameFixActions {
    /** Matches a [FixMatch] against [game] and [resolvedAppId] via `amphora-core`. */
    fun matches(match: FixMatch, game: Game, resolvedAppId: Long?): Boolean = fixMatchesGame(
        matchRule = match.toCore(),
        exeSha256 = game.exeSha256,
        exeName = game.exeName,
        resolvedAppId = resolvedAppId?.takeIf { it > 0L }?.toULong(),
    )

    /** Validates and sanitizes declarative action fields on [fix] via `amphora-core`. */
    fun sanitizeActions(fix: GameFix): GameFix = sanitizeFixActions(fix.toCore()).toSdk()

    /**
     * Resolves a [FixExeRewrite] against [gameExe]. Returns the rewritten [File] and matching rule
     * only when the current executable matches [FixExeRewrite.from] and the target file exists inside
     * the game's directory tree.
     */
    fun resolveExeRewrite(
        gameExe: File,
        fixes: List<GameFix>,
        gameRootDir: File? = gameExe.parentFile,
    ): Pair<File, FixExeRewrite>? {
        val canonicalBase = runCatching { gameRootDir?.canonicalFile }.getOrNull() ?: return null
        val source = runCatching { gameExe.canonicalFile }.getOrNull() ?: return null
        if (!isInside(canonicalBase, source)) return null
        for (fix in fixes.asReversed()) {
            val rw = fix.exeRewrite ?: continue
            if (!isSafeRelativePath(rw.from) || !isSafeRelativePath(rw.to)) continue
            val from = rw.from.replace('\\', '/')
            val actual = if ('/' in from) source.relativeTo(canonicalBase).invariantSeparatorsPath else gameExe.name
            if (!actual.equals(from, ignoreCase = true)) continue
            val target = File(canonicalBase, rw.to.replace('\\', '/'))
            val canonicalTarget = runCatching { target.canonicalFile }.getOrNull() ?: continue
            if (!isInside(canonicalBase, canonicalTarget)) continue
            if (canonicalTarget.isFile) return canonicalTarget to rw
        }
        return null
    }

    fun toLaunchRegistryEntries(fixes: List<GameFix>): List<LaunchRegistryEntry> =
        fixes.flatMap { fix -> fix.registry.map { it.toLaunchEntry() } }

    /**
     * Applies [patches] idempotently under their sandboxed roots (`game:`, `prefix:`, `users:`).
     * Returns `(appliedCount, warnings)` and never throws on I/O failures.
     */
    fun applyIniPatches(gameDir: File, prefixDir: File, patches: List<FixIniPatch>): Pair<Int, List<String>> {
        if (patches.isEmpty()) return 0 to emptyList()
        val warnings = ArrayList<String>()
        var applied = 0
        val byFile = LinkedHashMap<File, MutableList<FixIniPatch>>()

        for (patch in patches) {
            val target = resolveScopedIniFile(gameDir, prefixDir, patch.path)
            if (target == null) {
                warnings += "Skipped unsafe INI patch path: ${patch.path}"
                continue
            }
            byFile.getOrPut(target) { ArrayList() } += patch
        }

        for ((file, filePatches) in byFile) {
            try {
                val originalBytes = if (file.isFile) file.readBytes() else ByteArray(0)
                when (val status = mergeIniBytes(originalBytes, filePatches.map { it.toCore() })) {
                    is IniBytesMergeStatus.Merged -> {
                        file.parentFile?.mkdirs()
                        writeAtomically(file, status.bytes)
                        applied += status.changes.toInt()
                    }
                    IniBytesMergeStatus.Unchanged -> Unit
                    IniBytesMergeStatus.SkippedUnsupportedEncoding -> {
                        warnings += "Skipped INI patch for ${file.name}: unsupported text encoding"
                    }
                }
            } catch (e: IOException) {
                warnings += "Failed to apply INI patch to ${file.name}: ${e.message}"
            }
        }
        return applied to warnings
    }

    /** Pure section-aware INI merger delegated to `amphora-core`. */
    internal fun mergeIni(original: String, patches: List<FixIniPatch>): Pair<String, Int> {
        val result = mergeIniText(original, patches.map { it.toCore() })
        return result.content to result.changes.toInt()
    }

    internal fun isValidScopedIniPath(scopedPath: String): Boolean = coreIsValidScopedIniPath(scopedPath)

    internal fun isSafeRelativePath(raw: String): Boolean = coreIsSafeRelativePath(raw)

    private fun resolveScopedIniFile(gameDir: File, prefixDir: File, scopedPath: String): File? {
        if (!isValidScopedIniPath(scopedPath)) return null
        val colon = scopedPath.indexOf(':')
        val scope = scopedPath.substring(0, colon)
        val rel = scopedPath.substring(colon + 1).replace('\\', '/')
        val root =
            when (scope) {
                "game" -> gameDir
                "prefix" -> File(prefixDir, "drive_c")
                "users" -> File(prefixDir, "drive_c/users/steamuser")
                else -> return null
            }
        val canonicalRoot = runCatching { root.canonicalFile }.getOrNull() ?: root.absoluteFile
        val target = File(canonicalRoot, rel)
        val canonicalTarget = runCatching { target.canonicalFile }.getOrNull() ?: target.absoluteFile
        return canonicalTarget.takeIf { isInside(canonicalRoot, it) }
    }

    private fun isInside(root: File, candidate: File): Boolean =
        candidate.toPath().normalize().startsWith(root.toPath().normalize())
}
