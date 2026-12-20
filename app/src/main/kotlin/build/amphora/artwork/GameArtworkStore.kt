package build.amphora.artwork

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import android.util.LruCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import build.amphora.library.GameArtwork
import build.amphora.library.StoreCoverRef
import build.amphora.plugin.ArtworkKind
import build.amphora.plugin.PluginException
import build.amphora.plugin.host.PluginHost
import build.amphora.plugins.PluginArtworkCache
import build.amphora.sdk.library.Game
import build.amphora.ui.components.CoverPalette
import build.amphora.ui.components.LocalArtKind
import build.amphora.ui.components.blurredFill
import build.amphora.ui.components.decodeArtFile
import build.amphora.ui.components.extractCoverPalette
import build.amphora.ui.components.findLocalArtFile
import build.amphora.ui.components.fitWithin
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal enum class ArtworkSlot(val customFile: String, val autoFile: String, val maxDim: Int) {
    Cover("custom_cover.img", "auto_cover.img", 1024),
    Hero("custom_hero.img", "auto_hero.img", 1920),
    Logo("custom_logo.img", "auto_logo.img", 960),
}

@Serializable
internal data class GameArtworkMeta(
    val source: String? = null,
    val matchedTitle: String? = null,
    val steamAppId: Long? = null,
    val sgdbId: Long? = null,
    val vndbId: String? = null,
    val bangumiId: Long? = null,
    val autoFetchedAtMs: Long = 0L,
    val negativeUntilMs: Long = 0L,
    val pluginStageFetchedAtMs: Long = 0L,
    val pluginCoverFetchedAtMs: Long = 0L,
)

/**
 * Multi-slot persistent artwork store (`cover`, `hero`, `logo`) with non-destructive merge:
 *
 * Priority per slot:
 *   1. User custom override (`custom_*.img`, via manual search or system Photo Picker — never overwritten)
 *   2. Plugin-provided art (`cover` from [PluginArtworkCache], plus `hero` & `logo` streamed via `openArtwork`)
 *   3. Silent background auto-scraped art (`auto_*.img`, via `artwork.amphora.build` + L0 local fingerprints)
 *   4. Offline files next to the `.exe` (`cover`/`hero`/`logo`)
 *   5. PE icon fallback
 */
internal class GameArtworkStore(
    private val rootDir: File,
    private val scope: CoroutineScope,
    private val pluginArtwork: PluginArtworkCache,
    private val plugins: () -> PluginHost,
    private val ensureIcon: suspend (Game) -> File?,
    private val autoFetchEnabled: () -> Boolean,
    val api: ArtworkApiClient = ArtworkApiClient(),
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val bgDispatcher = Dispatchers.IO.limitedParallelism(2)

    /** Decodes for the UI: a first Home frame with 30 cards never runs 30 bitmap decodes at once. */
    private val decodeDispatcher = Dispatchers.IO.limitedParallelism(DECODE_PARALLELISM)
    private val inflight = ConcurrentHashMap<String, Job>()

    /** One decode per (game, tier, revision): a shelf capsule, its grid card and the stage share it. */
    private val loads = ConcurrentHashMap<String, Deferred<GameArtwork>>()
    private val transientBackoffUntil = ConcurrentHashMap<String, Long>()

    /** Card tier: icon, a <=640px cover, palette and a 48px blurred fill; byte-budgeted. */
    private val cardCache = object : LruCache<String, CachedArtwork>(CARD_CACHE_BYTES) {
        override fun sizeOf(key: String, value: CachedArtwork): Int = value.bytes
    }

    /**
     * Stage tier: hero, logo, full-size cover and a 96px blurred fill. Byte-budgeted, so browsing
     * the Recent shelf back and forth keeps its neighbours' heroes instead of re-decoding them.
     */
    private val stageCache = object : LruCache<String, CachedArtwork>(STAGE_CACHE_BYTES) {
        override fun sizeOf(key: String, value: CachedArtwork): Int = value.bytes
    }

    /** Which offline files sit next to each game's exe, so a reload never re-stats 36 paths. */
    private val localProbes = ConcurrentHashMap<String, LocalProbe>()

    private val _revisions = MutableStateFlow<Map<String, Long>>(emptyMap())
    val revisions: StateFlow<Map<String, Long>> = _revisions.asStateFlow()

    /** [gameId]'s revision alone: invalidating one game recomposes only that game's art. */
    fun revisionFlow(gameId: String): Flow<Long> = _revisions.map { it[gameId] ?: 0L }.distinctUntilChanged()

    fun revisionOf(gameId: String): Long = _revisions.value[gameId] ?: 0L

    /** The cached art for [game] when it is still current: the same instances, so no re-upload. */
    fun peek(game: Game, store: StoreCoverRef?, stage: Boolean): GameArtwork? {
        val cache = if (stage) stageCache else cardCache
        return cache.get(game.id)?.takeIf { it.matches(game, store, revisionOf(game.id)) }?.artwork
    }

    fun hasCustomArtwork(gameId: String): Boolean {
        val dir = gameDir(gameId)
        return ArtworkSlot.entries.any { File(dir, it.customFile).isFile }
    }

    fun readMeta(gameId: String): GameArtworkMeta? {
        val file = File(gameDir(gameId), META_FILE)
        if (!file.isFile) return null
        return runCatching { json.decodeFromString<GameArtworkMeta>(file.readText(Charsets.UTF_8)) }.getOrNull()
    }

    /**
     * Loads [game]'s art off the main thread without blocking on network: the card tier (icon,
     * cover capped at [CARD_COVER_MAX], palette, blurred fill), or with [stage] also hero and logo.
     * A cache hit returns the cached instance itself; concurrent callers share one decode, which
     * finishes (and fills the cache) even if the caller that started it leaves.
     */
    suspend fun load(game: Game, store: StoreCoverRef?, stage: Boolean = false): GameArtwork {
        peek(game, store, stage)?.let { return it }
        val revision = revisionOf(game.id)
        val tier = if (stage) "stage" else "card"
        val storeKey = "${store?.pluginId.orEmpty()}/${store?.sourceGameId.orEmpty()}"
        val key = "${game.id}:$tier:$revision:${game.exePath}:$storeKey"
        val decode =
            loads.computeIfAbsent(key) {
                scope.async(decodeDispatcher, start = CoroutineStart.LAZY) {
                    val artwork = if (stage) decodeStage(game, store) else decodeCard(game, store)
                    val entry = CachedArtwork(artwork, game.exePath, game.exeSha256, store, revision)
                    (if (stage) stageCache else cardCache).put(game.id, entry)
                    artwork
                }.also { created -> created.invokeOnCompletion { loads.remove(key, created) } }
            }
        decode.start()
        return decode.await()
    }

    /** Warms [game]'s stage art in the background (a Recent shelf neighbour), unless it is cached. */
    fun prefetchStage(game: Game, store: StoreCoverRef?) {
        if (peek(game, store, stage = true) != null) return
        scope.launch {
            try {
                load(game, store, stage = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "stage prefetch failed for ${game.id}", e)
            }
        }
    }

    private suspend fun decodeCard(game: Game, store: StoreCoverRef?): GameArtwork {
        val dir = gameDir(game.id)
        val icon = decodeIcon(game)
        val probe = probe(game)
        val pluginCover = if (!File(dir, ArtworkSlot.Cover.customFile).isFile && store != null) {
            pluginArtwork.peekOrDisk(store.pluginId, store.sourceGameId)
        } else {
            null
        }
        val coverFile = coverFile(dir, probe, pluginCover != null)
        val cover = coverFile?.let { decodeArtFile(it, CARD_COVER_MAX) }?.asImageBitmap()
            ?: pluginCover?.let { fitCard(it) }
        val palette = palette(game, dir, probe, coverFile, pluginCover, store, icon)
        val fill = cover?.let { blurredFill(it.asAndroidBitmap(), CARD_FILL_PX).asImageBitmap() }
        return GameArtwork(icon = icon, cover = cover, palette = palette, fill = fill)
    }

    private suspend fun decodeStage(game: Game, store: StoreCoverRef?): GameArtwork {
        val dir = gameDir(game.id)
        val card = peek(game, store, stage = false) ?: load(game, store, stage = false)
        val probe = probe(game)
        val hero = slotFile(dir, ArtworkSlot.Hero, probe.hero)?.let { decodeArtFile(it, ArtworkSlot.Hero.maxDim) }
        val logo = slotFile(dir, ArtworkSlot.Logo, probe.logo)?.let { decodeArtFile(it, ArtworkSlot.Logo.maxDim) }
        // Without a hero the cover itself fills the stage: decode it at full size rather than the card's.
        val cover = if (hero == null) {
            val pluginCover = if (!File(dir, ArtworkSlot.Cover.customFile).isFile && store != null) {
                pluginArtwork.peekOrDisk(store.pluginId, store.sourceGameId)
            } else {
                null
            }
            coverFile(dir, probe, pluginCover != null)?.let { decodeArtFile(it, ArtworkSlot.Cover.maxDim) }
                ?.asImageBitmap() ?: pluginCover ?: card.cover
        } else {
            card.cover
        }
        val heroImg = hero?.asImageBitmap()
        val fill = (heroImg ?: cover)?.let { blurredFill(it.asAndroidBitmap(), STAGE_FILL_PX).asImageBitmap() }
        return card.copy(cover = cover, hero = heroImg, logo = logo?.asImageBitmap(), fill = fill)
    }

    private suspend fun decodeIcon(game: Game): ImageBitmap? =
        runCatching { ensureIcon(game) }.getOrNull()?.let { BitmapFactory.decodeFile(it.path) }?.asImageBitmap()

    private fun probe(game: Game): LocalProbe = localProbes[game.id]?.takeIf { it.exePath == game.exePath }
        ?: LocalProbe(
            game.exePath,
            findLocalArtFile(game.exePath, LocalArtKind.Cover),
            findLocalArtFile(game.exePath, LocalArtKind.Hero),
            findLocalArtFile(game.exePath, LocalArtKind.Logo),
        ).also { localProbes[game.id] = it }

    /** A slot's winning file: custom, then auto-fetched, then the offline file next to the exe. */
    private fun slotFile(dir: File, slot: ArtworkSlot, local: File?): File? =
        File(dir, slot.customFile).takeIf { it.isFile }
            ?: File(dir, slot.autoFile).takeIf { it.isFile }
            ?: local

    /** The cover's file, unless plugin art outranks the auto-fetched and offline ones. */
    private fun coverFile(dir: File, probe: LocalProbe, hasPluginCover: Boolean): File? = if (hasPluginCover) {
        File(dir, ArtworkSlot.Cover.customFile).takeIf { it.isFile }
    } else {
        slotFile(dir, ArtworkSlot.Cover, probe.cover)
    }

    private fun fitCard(image: ImageBitmap): ImageBitmap {
        val bitmap = image.asAndroidBitmap()
        return if (maxOf(bitmap.width, bitmap.height) > CARD_COVER_MAX * 5 / 4) {
            bitmap.fitWithin(CARD_COVER_MAX).asImageBitmap()
        } else {
            image
        }
    }

    /**
     * The matte palette, from the stage's art first (hero, cover, plugin cover, icon) so card and
     * stage agree. Cached in `palette.json` keyed by its source, so neither tier decodes a full
     * image just for a hue.
     */
    private fun palette(
        game: Game,
        dir: File,
        probe: LocalProbe,
        coverFile: File?,
        pluginCover: ImageBitmap?,
        store: StoreCoverRef?,
        icon: ImageBitmap?,
    ): CoverPalette? {
        val heroFile = slotFile(dir, ArtworkSlot.Hero, probe.hero)
        val sourceFile = heroFile ?: coverFile
        val key = when {
            sourceFile != null -> "file:${sourceFile.path}:${sourceFile.length()}:${sourceFile.lastModified()}"
            pluginCover != null && store != null -> "plugin:${store.pluginId}/${store.sourceGameId}"
            icon != null -> "icon:${game.exeSha256 ?: game.exePath}"
            else -> return null
        }
        val cacheFile = File(dir, PALETTE_FILE)
        runCatching { json.decodeFromString<CachedPalette>(cacheFile.readText(Charsets.UTF_8)) }.getOrNull()
            ?.takeIf { it.key == key }
            ?.let { cached ->
                return if (cached.from == null ||
                    cached.to == null
                ) {
                    null
                } else {
                    CoverPalette(Color(cached.from), Color(cached.to))
                }
            }
        val source = sourceFile?.let { decodeArtFile(it, PALETTE_SOURCE_PX) }
            ?: pluginCover?.asAndroidBitmap()
            ?: icon?.asAndroidBitmap()
        val palette = source?.let(::extractCoverPalette)
        dir.mkdirs()
        atomicWrite(
            cacheFile,
            json.encodeToString(CachedPalette(key, palette?.from?.toArgb(), palette?.to?.toArgb()))
                .toByteArray(Charsets.UTF_8),
        )
        return palette
    }

    /**
     * Triggers silent background enrichment for missing `cover` / `hero` / `logo` slots:
     * - Plugin-managed games keep a copy of the store `"cover"` and fetch `"hero"` and `"logo"` via
     *   plugin IPC (and fill any still-missing slots via `artwork.amphora.build` when enabled).
     * - Local games extract L0 directory/PE fingerprints and query `artwork.amphora.build` silently,
     *   persisting a 14-day negative cache on miss and never overwriting custom artwork.
     */
    fun scheduleEnrichment(game: Game, store: StoreCoverRef?) {
        if (inflight[game.id]?.isActive == true) return
        val now = nowMs()
        if ((transientBackoffUntil[game.id] ?: 0L) > now) return

        val job = scope.launch(bgDispatcher) {
            try {
                if (store != null) {
                    enrichPluginGame(game, store)
                } else if (autoFetchEnabled()) {
                    enrichLocalGame(game)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "artwork enrichment failed for ${game.id}", e)
                transientBackoffUntil[game.id] = nowMs() + TRANSIENT_BACKOFF_MS
            } finally {
                // A re-match may already have replaced this job; only clear our own entry.
                inflight.remove(game.id, coroutineContext[Job])
            }
        }
        inflight[game.id] = job
    }

    /** Downloads and saves a user-chosen online candidate as custom artwork (replaces previous custom set). */
    suspend fun applyCandidate(game: Game, candidate: ArtworkSearchCandidate): Boolean = withContext(Dispatchers.IO) {
        val resolved = api.lookup(
            appId = candidate.steamAppId,
            sgdbId = candidate.sgdbId,
            vndbId = candidate.vndbId,
            bgmId = candidate.bangumiId,
            title = if (candidate.steamAppId == null && candidate.sgdbId == null && candidate.vndbId == null &&
                candidate.bangumiId == null
            ) {
                candidate.title
            } else {
                null
            },
        )
        val coverUrl = resolved?.coverUrl ?: candidate.coverUrl
        val heroUrl = resolved?.heroUrl ?: candidate.heroUrl
        val logoUrl = resolved?.logoUrl ?: candidate.logoUrl

        val coverBytes = coverUrl?.let { api.downloadImage(it) }?.takeIf { isDecodable(it) }
        val heroBytes = heroUrl?.let { api.downloadImage(it) }?.takeIf { isDecodable(it) }
        val logoBytes = logoUrl?.let { api.downloadImage(it) }?.takeIf { isDecodable(it) }

        if (coverBytes == null && heroBytes == null && logoBytes == null) return@withContext false

        val dir = gameDir(game.id).apply { mkdirs() }
        // Clear previous custom slots cleanly when picking a new game identity.
        ArtworkSlot.entries.forEach { File(dir, it.customFile).delete() }
        if (coverBytes != null) atomicWrite(File(dir, ArtworkSlot.Cover.customFile), coverBytes)
        if (heroBytes != null) atomicWrite(File(dir, ArtworkSlot.Hero.customFile), heroBytes)
        if (logoBytes != null) atomicWrite(File(dir, ArtworkSlot.Logo.customFile), logoBytes)

        val prev = readMeta(game.id) ?: GameArtworkMeta()
        writeMeta(
            game.id,
            prev.copy(
                source = resolved?.source ?: candidate.source,
                matchedTitle = resolved?.title ?: candidate.title,
                steamAppId = resolved?.steamAppId ?: candidate.steamAppId,
                sgdbId = resolved?.sgdbId ?: candidate.sgdbId,
                vndbId = resolved?.vndbId ?: candidate.vndbId,
                bangumiId = resolved?.bangumiId ?: candidate.bangumiId,
                negativeUntilMs = 0L,
            ),
        )
        invalidate(game.id)
        true
    }

    /** Copies & downsamples a user-picked image from Android Photo Picker into a custom slot. */
    suspend fun applyCustomUri(game: Game, slot: ArtworkSlot, resolver: ContentResolver, uri: Uri): Boolean =
        withContext(Dispatchers.IO) {
            val raw = runCatching {
                resolver.openInputStream(uri)?.use { input ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        if (out.size() > MAX_PICKER_BYTES) return@use null
                    }
                    out.toByteArray()
                }
            }.getOrNull() ?: return@withContext false
            val encoded = normalizePickedImage(raw, slot.maxDim) ?: return@withContext false
            val dir = gameDir(game.id).apply { mkdirs() }
            atomicWrite(File(dir, slot.customFile), encoded)
            invalidate(game.id)
            true
        }

    /** Clears user custom overrides and negative cache so default plugin/auto artwork takes over. */
    suspend fun resetCustomArtwork(game: Game, store: StoreCoverRef?) = reset(game, store, dropAuto = false)

    /**
     * Re-match: also drops the auto-fetched art (`auto_*.img`) so enrichment matches from scratch
     * instead of finding every slot already filled. Auto art is kept when nothing could fetch it
     * again (a local game with automatic artwork turned off).
     */
    suspend fun rematchArtwork(game: Game, store: StoreCoverRef?) =
        reset(game, store, dropAuto = store != null || autoFetchEnabled())

    private suspend fun reset(game: Game, store: StoreCoverRef?, dropAuto: Boolean) = withContext(Dispatchers.IO) {
        // An enrichment still running would write its (old) match after the files are gone.
        inflight[game.id]?.cancelAndJoin()
        val dir = gameDir(game.id)
        ArtworkSlot.entries.forEach {
            File(dir, it.customFile).delete()
            if (dropAuto) File(dir, it.autoFile).delete()
        }
        val prev = readMeta(game.id)
        if (prev != null) {
            writeMeta(game.id, prev.copy(negativeUntilMs = 0L, autoFetchedAtMs = 0L, pluginStageFetchedAtMs = 0L))
        }
        transientBackoffUntil.remove(game.id)
        invalidate(game.id)
        scheduleEnrichment(game, store)
    }

    private suspend fun enrichPluginGame(game: Game, store: StoreCoverRef) {
        val dir = gameDir(game.id)
        val meta = readMeta(game.id) ?: GameArtworkMeta()
        val hasHero = File(dir, ArtworkSlot.Hero.customFile).isFile || File(dir, ArtworkSlot.Hero.autoFile).isFile
        val hasLogo = File(dir, ArtworkSlot.Logo.customFile).isFile || File(dir, ArtworkSlot.Logo.autoFile).isFile
        val hasCover = File(dir, ArtworkSlot.Cover.customFile).isFile || File(dir, ArtworkSlot.Cover.autoFile).isFile
        val now = nowMs()
        // The catalog's cover cache expires, so the card keeps its own copy of the store cover.
        val wantsCover = !hasCover &&
            (meta.pluginCoverFetchedAtMs == 0L || now - meta.pluginCoverFetchedAtMs >= PLUGIN_STAGE_RETRY_MS)
        val wantsStage = !(hasHero && hasLogo) &&
            (meta.pluginStageFetchedAtMs == 0L || now - meta.pluginStageFetchedAtMs >= PLUGIN_STAGE_RETRY_MS)
        if (!wantsCover && !wantsStage) return

        var changed = false
        val session = runCatching { plugins().connect(store.pluginId) }.getOrNull()
        if (session != null && wantsCover) {
            val bytes = pluginArtwork.peekOrDiskBytes(store.pluginId, store.sourceGameId)?.takeIf(::isDecodable)
                ?: fetchPluginArtBytes(session, store.sourceGameId, ArtworkKind.COVER)
            bytes?.let {
                dir.mkdirs()
                atomicWrite(File(dir, ArtworkSlot.Cover.autoFile), it)
                changed = true
            }
        }
        if (!wantsStage) {
            writeMeta(game.id, meta.copy(pluginCoverFetchedAtMs = now))
            if (changed) invalidate(game.id)
            return
        }
        if (session != null) {
            if (!hasHero) {
                fetchPluginArtBytes(session, store.sourceGameId, ArtworkKind.HERO)?.let { bytes ->
                    dir.mkdirs()
                    atomicWrite(File(dir, ArtworkSlot.Hero.autoFile), bytes)
                    changed = true
                }
            }
            if (!hasLogo) {
                fetchPluginArtBytes(session, store.sourceGameId, KIND_LOGO)?.let { bytes ->
                    dir.mkdirs()
                    atomicWrite(File(dir, ArtworkSlot.Logo.autoFile), bytes)
                    changed = true
                }
            }
        }

        // If plugin didn't supply hero or logo, optionally top up from artwork.amphora.build when Steam AppID is known.
        val stillNeedsHero =
            !File(dir, ArtworkSlot.Hero.customFile).isFile && !File(dir, ArtworkSlot.Hero.autoFile).isFile
        val stillNeedsLogo =
            !File(dir, ArtworkSlot.Logo.customFile).isFile && !File(dir, ArtworkSlot.Logo.autoFile).isFile
        if ((stillNeedsHero || stillNeedsLogo) && autoFetchEnabled()) {
            val steamId = game.detectedAppId ?: store.sourceGameId.toLongOrNull()
            val hit = if (steamId != null) {
                api.lookup(appId = steamId, title = game.title)
            } else {
                api.lookup(title = game.title, exe = game.exeName)
            }
            if (hit != null && hit.matched) {
                if (stillNeedsHero && hit.heroUrl != null) {
                    api.downloadImage(hit.heroUrl)?.takeIf(::isDecodable)?.let {
                        dir.mkdirs()
                        atomicWrite(File(dir, ArtworkSlot.Hero.autoFile), it)
                        changed = true
                    }
                }
                if (stillNeedsLogo && hit.logoUrl != null) {
                    api.downloadImage(hit.logoUrl)?.takeIf(::isDecodable)?.let {
                        dir.mkdirs()
                        atomicWrite(File(dir, ArtworkSlot.Logo.autoFile), it)
                        changed = true
                    }
                }
            }
        }

        writeMeta(
            game.id,
            meta.copy(
                pluginStageFetchedAtMs = now,
                pluginCoverFetchedAtMs = if (wantsCover) now else meta.pluginCoverFetchedAtMs,
            ),
        )
        if (changed) invalidate(game.id)
    }

    private suspend fun enrichLocalGame(game: Game) {
        val dir = gameDir(game.id)
        val meta = readMeta(game.id) ?: GameArtworkMeta()
        val now = nowMs()
        if (meta.autoFetchedAtMs > 0L) return
        if (meta.negativeUntilMs > now) return

        val needCover = !File(dir, ArtworkSlot.Cover.customFile).isFile && !File(dir, ArtworkSlot.Cover.autoFile).isFile
        val needHero = !File(dir, ArtworkSlot.Hero.customFile).isFile && !File(dir, ArtworkSlot.Hero.autoFile).isFile
        val needLogo = !File(dir, ArtworkSlot.Logo.customFile).isFile && !File(dir, ArtworkSlot.Logo.autoFile).isFile
        if (!needCover && !needHero && !needLogo) return

        val fp = LocalGameFingerprint.inspect(game)
        var result: ArtworkLookupResponse? = null
        if (fp.steamAppId != null) {
            result = api.lookup(appId = fp.steamAppId, title = fp.primaryQuery)
        }
        if (result == null || !result.matched) {
            for (candidateTitle in fp.titleCandidates.take(2)) {
                val attempt = api.lookup(title = candidateTitle, exe = fp.exeName)
                if (attempt == null) {
                    // Transient network / 429 error: back off in memory without poisoning 14-day negative cache.
                    transientBackoffUntil[game.id] = nowMs() + TRANSIENT_BACKOFF_MS
                    return
                }
                result = attempt
                if (attempt.matched) break
            }
        }

        if (result == null) {
            transientBackoffUntil[game.id] = nowMs() + TRANSIENT_BACKOFF_MS
            return
        }
        if (!result.matched) {
            writeMeta(game.id, meta.copy(negativeUntilMs = now + NEGATIVE_CACHE_MS))
            return
        }

        var changed = false
        if (needCover && result.coverUrl != null) {
            api.downloadImage(result.coverUrl)?.takeIf(::isDecodable)?.let {
                dir.mkdirs()
                atomicWrite(File(dir, ArtworkSlot.Cover.autoFile), it)
                changed = true
            }
        }
        if (needHero && result.heroUrl != null) {
            api.downloadImage(result.heroUrl)?.takeIf(::isDecodable)?.let {
                dir.mkdirs()
                atomicWrite(File(dir, ArtworkSlot.Hero.autoFile), it)
                changed = true
            }
        }
        if (needLogo && result.logoUrl != null) {
            api.downloadImage(result.logoUrl)?.takeIf(::isDecodable)?.let {
                dir.mkdirs()
                atomicWrite(File(dir, ArtworkSlot.Logo.autoFile), it)
                changed = true
            }
        }

        if (!changed) {
            transientBackoffUntil[game.id] = nowMs() + TRANSIENT_BACKOFF_MS
            return
        }
        writeMeta(
            game.id,
            meta.copy(
                source = result.source,
                matchedTitle = result.title,
                steamAppId = result.steamAppId,
                sgdbId = result.sgdbId,
                vndbId = result.vndbId,
                bangumiId = result.bangumiId,
                autoFetchedAtMs = nowMs(),
                negativeUntilMs = 0L,
            ),
        )
        invalidate(game.id)
    }

    private suspend fun fetchPluginArtBytes(
        session: build.amphora.plugin.host.PluginSession,
        sourceGameId: String,
        kind: String,
    ): ByteArray? = try {
        session.fetchArtworkBytes(sourceGameId, kind)?.takeIf(::isDecodable)
    } catch (e: CancellationException) {
        throw e
    } catch (_: PluginException) {
        null
    } catch (_: IOException) {
        null
    }

    /** Cancels in-flight work and removes cached + persisted artwork for a deleted game. */
    suspend fun deleteGame(gameId: String) {
        inflight.remove(gameId)?.cancel()
        loads.keys.filter { it.startsWith("$gameId:") }.forEach { loads.remove(it)?.cancel() }
        transientBackoffUntil.remove(gameId)
        cardCache.remove(gameId)
        stageCache.remove(gameId)
        localProbes.remove(gameId)
        _revisions.update { it - gameId }
        withContext(Dispatchers.IO) {
            runCatching { gameDir(gameId).deleteRecursively() }
                .onFailure { Log.w(TAG, "could not delete artwork dir for $gameId", it) }
        }
    }

    /** Removes persisted `game-artwork/<dir>/` folders whose game is no longer in [liveGameIds]. */
    suspend fun pruneOrphans(liveGameIds: Set<String>) {
        val liveDirNames = liveGameIds.mapTo(HashSet(liveGameIds.size)) { gameDir(it).name }
        withContext(Dispatchers.IO) {
            val children = rootDir.listFiles() ?: return@withContext
            for (child in children) {
                if (!child.isDirectory || child.name in liveDirNames) continue
                runCatching { child.deleteRecursively() }
                    .onFailure { Log.w(TAG, "could not prune orphan artwork dir ${child.name}", it) }
            }
        }
    }

    private fun invalidate(gameId: String) {
        cardCache.remove(gameId)
        stageCache.remove(gameId)
        localProbes.remove(gameId)
        _revisions.update { map -> map + (gameId to ((map[gameId] ?: 0L) + 1L)) }
    }

    private fun gameDir(gameId: String): File =
        File(rootDir, gameId.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "game" })

    private fun writeMeta(gameId: String, meta: GameArtworkMeta) {
        val dir = gameDir(gameId).apply { mkdirs() }
        atomicWrite(File(dir, META_FILE), json.encodeToString(meta).toByteArray(Charsets.UTF_8))
    }

    private fun atomicWrite(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        runCatching {
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(target)) {
                target.writeBytes(bytes)
                tmp.delete()
            }
        }
    }

    private fun isDecodable(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        return opts.outWidth > 0 && opts.outHeight > 0
    }

    private fun normalizePickedImage(raw: ByteArray, maxDim: Int): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        val largest = maxOf(bounds.outWidth, bounds.outHeight)
        while (largest / (sample * 2) >= maxDim) sample *= 2
        val bmp =
            BitmapFactory.decodeByteArray(raw, 0, raw.size, BitmapFactory.Options().apply { inSampleSize = sample })
                ?: return null
        return try {
            val out = ByteArrayOutputStream()
            val format = if (bmp.hasAlpha()) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
            bmp.compress(format, 90, out)
            out.toByteArray().takeIf { it.isNotEmpty() }
        } finally {
            bmp.recycle()
        }
    }

    companion object {
        private const val TAG = "GameArtworkStore"
        private const val KIND_LOGO = "logo"
        private const val META_FILE = "meta.json"
        private const val NEGATIVE_CACHE_MS = 14L * 24 * 60 * 60 * 1000
        private const val TRANSIENT_BACKOFF_MS = 10L * 60 * 1000
        private const val PLUGIN_STAGE_RETRY_MS = 7L * 24 * 60 * 60 * 1000
        private const val MAX_PICKER_BYTES = 24 * 1024 * 1024
        private const val PALETTE_FILE = "palette.json"
        private const val CARD_COVER_MAX = 640
        private const val CARD_FILL_PX = 48
        private const val STAGE_FILL_PX = 96
        private const val PALETTE_SOURCE_PX = 96
        private const val CARD_CACHE_BYTES = 56 * 1024 * 1024
        private const val STAGE_CACHE_BYTES = 48 * 1024 * 1024
        private const val DECODE_PARALLELISM = 3
    }
}

/** One tier's decoded art for a game, valid while its exe, store ref and revision are unchanged. */
private class CachedArtwork(
    val artwork: GameArtwork,
    val exePath: String,
    val exeSha256: String?,
    val store: StoreCoverRef?,
    val revision: Long,
) {
    val bytes: Int = listOfNotNull(artwork.icon, artwork.cover, artwork.hero, artwork.logo, artwork.fill)
        .distinct()
        .sumOf { it.asAndroidBitmap().allocationByteCount }
        .coerceAtLeast(1)

    fun matches(game: Game, store: StoreCoverRef?, revision: Long): Boolean =
        exePath == game.exePath && exeSha256 == game.exeSha256 && this.store == store && this.revision == revision
}

private class LocalProbe(val exePath: String, val cover: File?, val hero: File?, val logo: File?)

@Serializable
private data class CachedPalette(val key: String, val from: Int? = null, val to: Int? = null)
