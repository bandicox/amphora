package build.amphora.sdk.settings

import android.content.Context
import build.amphora.core.RuntimeTarget
import build.amphora.core.effectiveSteamAppId
import build.amphora.core.planReplaceGame
import build.amphora.core.planSetGame
import build.amphora.core.planSetGlobal
import build.amphora.sdk.engine.GameFix
import build.amphora.sdk.engine.Recipe
import build.amphora.sdk.internal.settings.CoreSettingsBridge
import build.amphora.sdk.internal.settings.CoreSettingsBridge.toCore
import build.amphora.sdk.internal.settings.CoreSettingsBridge.toCoreIdentity
import build.amphora.sdk.library.Game
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

/**
 * Read and change settings. Everything the settings screen shows comes from
 * [global] or [game]; launching uses the same `amphora-core` D15 resolution, so
 * what the screen says is what the game gets.
 */
public class SettingsRepository internal constructor(
    private val store: SettingsStore,
    recipe: Recipe,
    private val context: Context? = null,
    recipeFlow: StateFlow<Recipe>? = null,
    private val initialFixesReady: Deferred<Unit>? = null,
) {
    private val initialRecipe: Recipe = recipe
    private val sanitizedBundledFixes: List<GameFix> = CoreSettingsBridge.sanitizeFixes(initialRecipe.fixes)
    private val activeRecipe: StateFlow<Recipe> = recipeFlow ?: MutableStateFlow(initialRecipe)
    private val recipe: Recipe get() = activeRecipe.value
    private val fixIndex = MutableStateFlow(buildFixIndex(sanitizedBundledFixes))

    /**
     * Replaces the active maintained-fixes layer using full-snapshot semantics:
     * - `null`: no verified OTA snapshot is active (reverts to sanitized bundled [Recipe.fixes]).
     * - non-null (including `emptyList()`): verified OTA snapshot supersedes the entire
     *   bundled layer, including when all bundled rules were intentionally removed.
     */
    internal fun updateOtaFixes(fixes: List<GameFix>?) {
        fixIndex.value = buildFixIndex(fixes ?: sanitizedBundledFixes)
    }

    /** The whole catalog, in display order. */
    public val specs: List<SettingSpec> get() = SettingsCatalog.all

    /** Global context: recipe default < user global. */
    public fun global(): Flow<ResolvedSettings> = combine(store.global(), activeRecipe) { global, current ->
        SettingsResolver.resolve(specs, current.components, global, null)
    }

    /** One game: all four layers (waits for initial cached OTA fixes load on cold start). */
    public fun game(game: Game): Flow<ResolvedSettings> = flow {
        initialFixesReady?.await()
        emitAll(
            combine(store.global(), store.game(game.id), fixIndex, activeRecipe) { global, values, index, current ->
                SettingsResolver.resolve(specs, current.components, global, layer(game, values, index))
            },
        )
    }

    /** One-shot resolution, for launching. */
    public suspend fun resolve(game: Game?): ResolvedSettings = resolveWithFixes(game).first

    /**
     * Atomically resolves [game] settings and returns the matching [GameFix] list from the
     * exact same fixes snapshot (eliminating launch-time double reads across snapshot swaps).
     */
    internal suspend fun resolveWithFixes(game: Game?): Pair<ResolvedSettings, List<GameFix>> {
        initialFixesReady?.await()
        val global = store.globalNow()
        val index = fixIndex.value
        val gameLayer = game?.let { layer(it, store.gameNow(it.id), index) }
        val resolved = SettingsResolver.resolve(specs, recipe.components, global, gameLayer)
        return resolved to gameLayer?.fixes.orEmpty()
    }

    /** All active [GameFix] entries currently matching [game] (O(1) hash lookup). */
    public fun matchingFixes(game: Game, resolvedAppId: Long? = game.detectedAppId): List<GameFix> =
        fixIndex.value.matching(game, resolvedAppId)

    /** Live flow of all active [GameFix] entries matching [game]. */
    public fun fixesFor(game: Game): Flow<List<GameFix>> = flow {
        initialFixesReady?.await()
        emitAll(
            combine(store.game(game.id), fixIndex) { values, index ->
                val appId = effectiveAppId(values[SettingsCatalog.STEAM_APP_ID].orEmpty(), game.detectedAppId)
                index.matching(game, appId)
            },
        )
    }

    /**
     * Sets (or with null, clears) the user's global value. Returns why the
     * value was refused, or null. Choosing the default clears the entry, so
     * "modified" keeps meaning "differs from the recipe".
     */
    public suspend fun setGlobal(id: String, value: String?): String? {
        var rejection: String? = null
        store.updateGlobal { current ->
            val plan =
                planSetGlobal(
                    target = RuntimeTarget.ANDROID_ARM64_BIONIC,
                    currentGlobal = current,
                    id = id,
                    value = value,
                )
            val err = plan.error
            if (err != null) {
                rejection = CoreSettingsBridge.formatError(context, id, err)
                current
            } else {
                plan.values
            }
        }
        return rejection
    }

    /** Per-game counterpart of [setGlobal]; choosing what the game would get anyway clears the entry. */
    public suspend fun setGame(game: Game, id: String, value: String?): String? {
        initialFixesReady?.await()
        val global = store.globalNow()
        val activeFixes = fixIndex.value.allCore()
        val components = recipe.components.map { it.toCore() }
        var rejection: String? = null
        store.updateGame(game.id) { current ->
            val plan =
                planSetGame(
                    target = RuntimeTarget.ANDROID_ARM64_BIONIC,
                    components = components,
                    currentGlobal = global,
                    currentGame = current,
                    game = game.toCoreIdentity(),
                    fixes = activeFixes,
                    id = id,
                    value = value,
                )
            val err = plan.error
            if (err != null) {
                rejection = CoreSettingsBridge.formatError(context, id, err)
                current
            } else {
                plan.values
            }
        }
        return rejection
    }

    /**
     * Atomically replaces all per-game setting overrides for [game]. Evaluates
     * [SettingsCatalog.STEAM_APP_ID] first via `amphora-core::plan_replace_game` so
     * matching fixes reflect the restored AppID before deduplicating remaining values,
     * and commits in a single store write. Returns the number of valid per-game entries
     * applied from [values].
     */
    public suspend fun replaceGame(game: Game, values: Map<String, String>): Int {
        initialFixesReady?.await()
        val global = store.globalNow()
        val plan =
            planReplaceGame(
                target = RuntimeTarget.ANDROID_ARM64_BIONIC,
                components = recipe.components.map { it.toCore() },
                currentGlobal = global,
                game = game.toCoreIdentity(),
                fixes = fixIndex.value.allCore(),
                incomingValues = values,
            )
        store.updateGame(game.id) { plan.values }
        return plan.appliedCount.toInt()
    }

    /** Clears global values: all, or only [ids] (one setting, one group). */
    public suspend fun resetGlobal(ids: Collection<String>? = null) {
        store.updateGlobal { values -> if (ids == null) emptyMap() else values - ids.toSet() }
    }

    /** Clears per-game values: all, or only [ids] (one setting, one group). */
    public suspend fun resetGame(game: Game, ids: Collection<String>? = null) {
        store.updateGame(game.id) { values -> if (ids == null) emptyMap() else values - ids.toSet() }
    }

    internal suspend fun forget(gameId: String) {
        store.deleteGame(gameId)
    }

    private fun layer(game: Game, values: Map<String, String>, index: FixIndex): GameLayer {
        val appId = effectiveAppId(values[SettingsCatalog.STEAM_APP_ID].orEmpty(), game.detectedAppId)
        return GameLayer(game.id, values, index.matching(game, appId))
    }

    /**
     * Immutable in-memory O(1) hash index over active [GameFix] entries for Android,
     * pre-filtered by `platforms` and preserving original declaration order.
     */
    private class FixIndex(
        private val ordered: List<GameFix>,
        private val bySteamAppId: Map<Long, List<Int>>,
        private val byExeName: Map<String, List<Int>>,
        private val byExeSha256: Map<String, List<Int>>,
    ) {
        private val coreList by lazy { ordered.map { it.toCore() } }

        fun allCore(): List<build.amphora.core.GameFix> = coreList

        fun matching(game: Game, appId: Long?): List<GameFix> {
            if (ordered.isEmpty()) return emptyList()
            val shaHits = game.exeSha256.takeIf { it.isNotEmpty() }?.let { byExeSha256[asciiLower(it)] }
            val nameHits = game.exeName.takeIf { it.isNotEmpty() }?.let { byExeName[asciiLower(it)] }
            val appHits = appId?.takeIf { it > 0L }?.let { bySteamAppId[it] }
            if (shaHits == null && nameHits == null && appHits == null) return emptyList()
            val nonNullCount =
                (if (shaHits != null) 1 else 0) + (if (nameHits != null) 1 else 0) + (if (appHits != null) 1 else 0)
            if (nonNullCount == 1) {
                val single = shaHits ?: nameHits ?: appHits!!
                return single.map { ordered[it] }
            }
            val merged = LinkedHashSet<Int>()
            shaHits?.let { merged.addAll(it) }
            nameHits?.let { merged.addAll(it) }
            appHits?.let { merged.addAll(it) }
            return merged.sorted().map { ordered[it] }
        }
    }

    private fun buildFixIndex(fixes: List<GameFix>): FixIndex {
        val applicable =
            fixes.filter {
                it.platforms.isEmpty() ||
                    build.amphora.sdk.engine.RuntimeManifest.TARGET_ANDROID in it.platforms
            }
        if (applicable.isEmpty()) {
            return FixIndex(emptyList(), emptyMap(), emptyMap(), emptyMap())
        }
        val byApp = HashMap<Long, MutableList<Int>>()
        val byName = HashMap<String, MutableList<Int>>()
        val bySha = HashMap<String, MutableList<Int>>()
        applicable.forEachIndexed { idx, fix ->
            val m = fix.match
            m.steamAppId?.takeIf { it > 0L }?.let { id ->
                byApp.getOrPut(id) { ArrayList(2) } += idx
            }
            m.exeName?.trim()?.takeIf { it.isNotEmpty() }?.let { name ->
                byName.getOrPut(asciiLower(name)) { ArrayList(2) } += idx
            }
            m.exeSha256?.trim()?.takeIf { it.isNotEmpty() }?.let { sha ->
                bySha.getOrPut(asciiLower(sha)) { ArrayList(2) } += idx
            }
        }
        return FixIndex(applicable, byApp, byName, bySha)
    }

    internal companion object {
        /** ASCII-only lowercasing matching `amphora-core::eq_ignore_ascii_case`. */
        private fun asciiLower(s: String): String {
            var changed = false
            for (c in s) {
                if (c in 'A'..'Z') {
                    changed = true
                    break
                }
            }
            if (!changed) return s
            val sb = StringBuilder(s.length)
            for (c in s) sb.append(if (c in 'A'..'Z') (c.code + 32).toChar() else c)
            return sb.toString()
        }

        /** The AppID setting: empty = detected, "none" = none, digits = that. */
        fun effectiveAppId(setting: String, detected: Long?): Long? =
            effectiveSteamAppId(setting, detected?.takeIf { it > 0L }?.toULong())?.toLong()
    }
}
