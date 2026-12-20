package build.amphora.plugins

import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import build.amphora.AppGraph
import build.amphora.Message
import build.amphora.R
import build.amphora.game.SourceAction
import build.amphora.plugin.ArtworkKind
import build.amphora.plugin.Capability
import build.amphora.plugin.CatalogFeed
import build.amphora.plugin.InstallState
import build.amphora.plugin.PluginContract
import build.amphora.plugin.PluginException
import build.amphora.plugin.SourceGame
import build.amphora.plugin.host.ActiveInstall
import build.amphora.plugin.host.DiscoveredPlugin
import build.amphora.plugin.host.HandshakeResult
import build.amphora.plugin.host.ManagedGameRecord
import build.amphora.plugin.host.PluginSession
import build.amphora.sdk.library.Game
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The link to the plugin: binding, gone, failed, or handshaken. */
sealed interface CatalogConnection {
    data object Connecting : CatalogConnection

    /** Not enabled any more, or Android could not bind it. */
    data object Unavailable : CatalogConnection

    data class Failed(val message: String) : CatalogConnection

    data class Connected(val handshake: HandshakeResult) : CatalogConnection {
        val canInstall: Boolean get() = handshake.info.capabilities and Capability.INSTALL != 0
        val canSearch: Boolean get() = handshake.info.capabilities and Capability.SEARCH != 0
        val canFeeds: Boolean get() = handshake.info.capabilities and Capability.FEEDS != 0
        val feeds: List<CatalogFeed>
            get() = if (canFeeds) {
                handshake.info.feeds.orEmpty().filterNotNull().filter { !it.id.isNullOrBlank() }
            } else {
                emptyList()
            }
    }
}

data class CatalogUi(
    val connection: CatalogConnection = CatalogConnection.Connecting,
    /** Null = user's own library (`listGames`); non-null = plugin feed (`listFeedGames`). */
    val selectedFeedId: String? = null,
    /** When false (default), hides non-installable/paid items unless the user toggles them on. */
    val showUnsupported: Boolean = false,
    val games: List<SourceGame> = emptyList(),
    /** Null once the last page is in. */
    val nextPageToken: String? = null,
    /** At least one page arrived since the catalog/feed was (re)loaded. */
    val loaded: Boolean = false,
    val loading: Boolean = false,
    val pageError: String? = null,
    val query: String = "",
    val searchResults: List<SourceGame> = emptyList(),
    val searchNextPageToken: String? = null,
    val searching: Boolean = false,
    val searchLoaded: Boolean = false,
    val searchError: String? = null,
) {
    val trimmedQuery: String get() = query.trim()

    val isRemoteSearch: Boolean
        get() = (connection as? CatalogConnection.Connected)?.canSearch == true && trimmedQuery.length >= 2

    private val baseGames: List<SourceGame>
        get() = when {
            isRemoteSearch -> searchResults
            trimmedQuery.isEmpty() -> games
            else -> games.filter { it.matchesQuery(trimmedQuery) }
        }

    val unsupportedCount: Int get() = baseGames.count { it.unsupportedReason != null }

    val visibleGames: List<SourceGame>
        get() = if (showUnsupported) baseGames else baseGames.filter { it.unsupportedReason == null }

    private fun SourceGame.matchesQuery(q: String): Boolean = title.orEmpty().contains(q, ignoreCase = true) ||
        developer.orEmpty().contains(q, ignoreCase = true) ||
        summary.orEmpty().contains(q, ignoreCase = true)
}

/** The game whose details and variants the user is inspecting. */
sealed interface GameDetail {
    val sourceGameId: String
    val preview: SourceGame?

    data class Loading(override val sourceGameId: String, override val preview: SourceGame? = null) : GameDetail

    data class Failed(
        override val sourceGameId: String,
        val message: String,
        override val preview: SourceGame? = null,
    ) : GameDetail

    data class Ready(val game: SourceGame) : GameDetail {
        override val sourceGameId: String get() = game.sourceGameId
        override val preview: SourceGame get() = game
    }
}

/** What the screen shows besides the catalog: this plugin's installs and installed games. */
data class CatalogInstalls(
    val installs: List<ActiveInstall> = emptyList(),
    /** Managed games of this plugin keyed by `sourceGameId`, paired with their SDK `Game.id`. */
    val managed: Map<String, ManagedGameRecord> = emptyMap(),
    val gameIdBySource: Map<String, String> = emptyMap(),
    val games: List<Game> = emptyList(),
) {
    fun activeFor(sourceGameId: String): ActiveInstall? =
        installs.firstOrNull { it.sourceGameId == sourceGameId && !it.isTerminal }

    fun sdkGameFor(sourceGameId: String): Game? {
        val id = gameIdBySource[sourceGameId] ?: return null
        return games.firstOrNull { it.id == id }
    }
}

class CatalogViewModel(private val graph: AppGraph, val pluginId: String) : ViewModel() {
    private val host = graph.plugins
    private var session: PluginSession? = null
    private var connectJob: Job? = null
    private var pageJob: Job? = null
    private var searchJob: Job? = null
    private var userPickedFeed = false
    private val artwork = graph.pluginArtwork

    private val _ui = MutableStateFlow(CatalogUi())
    val ui: StateFlow<CatalogUi> = _ui.asStateFlow()

    private val _detail = MutableStateFlow<GameDetail?>(null)
    val detail: StateFlow<GameDetail?> = _detail.asStateFlow()

    val plugin: StateFlow<DiscoveredPlugin?> =
        host.plugins
            .map { list -> list.firstOrNull { it.pluginId == pluginId } }
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(5_000),
                host.plugins.value.firstOrNull { it.pluginId == pluginId },
            )

    val installs: StateFlow<CatalogInstalls> =
        combine(host.installs, host.managedGames, graph.sdk.library.games) { installs, managed, games ->
            val mine = managed.entries.filter { it.value.pluginId == pluginId }
            CatalogInstalls(
                installs = installs.filter { it.pluginId == pluginId },
                managed = mine.associate { it.value.sourceGameId to it.value },
                gameIdBySource = mine.associate { it.value.sourceGameId to it.key },
                games = games.orEmpty(),
            )
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CatalogInstalls())

    init {
        connect()
    }

    /** Binds (or re-binds) the plugin and loads the first page once it is ready. */
    fun connect() {
        connectJob?.cancel()
        pageJob?.cancel()
        searchJob?.cancel()
        val preservedQuery = _ui.value.query
        val preservedFeed = _ui.value.selectedFeedId
        val preservedUnsupported = _ui.value.showUnsupported
        _ui.value = CatalogUi(
            query = preservedQuery,
            selectedFeedId = preservedFeed,
            showUnsupported = preservedUnsupported,
        )
        connectJob =
            viewModelScope.launch {
                val connected =
                    try {
                        host.connect(pluginId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        _ui.update { it.copy(connection = CatalogConnection.Failed(pluginErrorText(e))) }
                        return@launch
                    }
                session = connected
                if (connected == null) {
                    _ui.update { it.copy(connection = CatalogConnection.Unavailable) }
                    return@launch
                }
                onHandshake(connected.state.value)
            }
    }

    /** The plugin's setup activity returned (whatever its result): ask the plugin where things stand now. */
    fun onSetupReturned() {
        val current = session?.takeIf { it.isAlive } ?: return connect()
        connectJob?.cancel()
        connectJob =
            viewModelScope.launch {
                try {
                    onHandshake(current.handshake())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _ui.update { it.copy(connection = CatalogConnection.Failed(pluginErrorText(e))) }
                }
            }
    }

    private fun onHandshake(handshake: HandshakeResult) {
        val conn = CatalogConnection.Connected(handshake)
        val validFeed = _ui.value.selectedFeedId?.takeIf { id -> conn.feeds.any { it.id == id } }
        _ui.update { it.copy(connection = conn, selectedFeedId = validFeed) }
        if (!handshake.needsSetup && !_ui.value.loaded) loadPage(validFeed, null)
    }

    /** Switches between the user's own library (`null`) and a plugin-declared feed. */
    fun selectFeed(feedId: String?) {
        userPickedFeed = true
        if (_ui.value.selectedFeedId == feedId && _ui.value.loaded) return
        pageJob?.cancel()
        _ui.update {
            it.copy(
                selectedFeedId = feedId,
                games = emptyList(),
                nextPageToken = null,
                loaded = false,
                loading = false,
                pageError = null,
            )
        }
        loadPage(feedId, null)
    }

    fun toggleShowUnsupported() {
        _ui.update { it.copy(showUnsupported = !it.showUnsupported) }
    }

    /** Drops the loaded pages and starts again from the first (preserving the cover LruCache). */
    fun reload() {
        val current = session
        if (current == null || !current.isAlive) return connect()
        pageJob?.cancel()
        if (_ui.value.isRemoteSearch) {
            runSearch(_ui.value.trimmedQuery, token = null, immediate = true)
            return
        }
        val feed = _ui.value.selectedFeedId
        _ui.update {
            it.copy(games = emptyList(), nextPageToken = null, loaded = false, loading = false, pageError = null)
        }
        loadPage(feed, null)
    }

    fun setQuery(value: String) {
        _ui.update { it.copy(query = value, searchError = null) }
        val state = _ui.value
        val canSearch = (state.connection as? CatalogConnection.Connected)?.canSearch == true
        val trimmed = value.trim()
        if (!canSearch) {
            searchJob?.cancel()
            if (trimmed.isNotEmpty() && state.nextPageToken != null && !state.loading) {
                drainRemainingPages()
            }
            return
        }
        if (trimmed.length < 2) {
            searchJob?.cancel()
            _ui.update {
                it.copy(
                    searchResults = emptyList(),
                    searchNextPageToken = null,
                    searching = false,
                    searchLoaded = false,
                    searchError = null,
                )
            }
            return
        }
        runSearch(trimmed, token = null, immediate = false)
    }

    fun submitSearch() {
        val state = _ui.value
        if (state.isRemoteSearch) {
            runSearch(state.trimmedQuery, token = null, immediate = true)
        }
    }

    fun loadMore() {
        val state = _ui.value
        if (state.isRemoteSearch) {
            if (state.searching || !state.searchLoaded || state.searchNextPageToken == null) return
            runSearch(state.trimmedQuery, token = state.searchNextPageToken, immediate = true)
            return
        }
        if (state.loading || !state.loaded || state.nextPageToken == null) return
        loadPage(state.selectedFeedId, state.nextPageToken)
    }

    /** Retries the page that failed: search or catalog/feed. */
    fun retryPage() {
        val current = session
        if (current == null || !current.isAlive) return connect()
        val state = _ui.value
        if (state.isRemoteSearch) {
            runSearch(
                state.trimmedQuery,
                token = if (state.searchLoaded) state.searchNextPageToken else null,
                immediate = true,
            )
        } else {
            loadPage(state.selectedFeedId, if (state.loaded) state.nextPageToken else null)
        }
    }

    /** For plugins without `Capability.SEARCH`, finishes pulling remaining pages so local filtering is complete. */
    private fun drainRemainingPages() {
        val current = session ?: return
        pageJob?.cancel()
        val feedId = _ui.value.selectedFeedId
        pageJob =
            viewModelScope.launch {
                var hops = 0
                while (hops < MAX_DRAIN_PAGES) {
                    val state = _ui.value
                    val token = state.nextPageToken ?: break
                    if (state.selectedFeedId != feedId || state.trimmedQuery.isEmpty()) break
                    _ui.update { it.copy(loading = true, pageError = null) }
                    try {
                        val page = fetchPage(current, feedId, token)
                        _ui.update { s ->
                            val known = s.games.mapTo(HashSet()) { it.sourceGameId }
                            val fresh = page.games.orEmpty().filterNotNull().filter { it.sourceGameId !in known }
                            s.copy(
                                games = s.games + fresh,
                                nextPageToken = page.nextPageToken?.takeIf { it != token },
                                loaded = true,
                                loading = false,
                            )
                        }
                        hops++
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        _ui.update { it.copy(loading = false, pageError = pluginErrorText(e)) }
                        break
                    }
                }
            }
    }

    private fun runSearch(query: String, token: String?, immediate: Boolean) {
        val current = session ?: return
        searchJob?.cancel()
        searchJob =
            viewModelScope.launch {
                if (!immediate) delay(SEARCH_DEBOUNCE_MS)
                _ui.update {
                    if (token == null) {
                        it.copy(
                            searchResults = emptyList(),
                            searchNextPageToken = null,
                            searchLoaded = false,
                            searching = true,
                            searchError = null,
                        )
                    } else {
                        it.copy(searching = true, searchError = null)
                    }
                }
                try {
                    val page = current.searchGames(query, token, PluginContract.DEFAULT_PAGE_SIZE)
                    _ui.update { state ->
                        if (state.trimmedQuery != query) return@update state
                        val base = if (token == null) emptyList() else state.searchResults
                        val known = base.mapTo(HashSet()) { it.sourceGameId }
                        val fresh = page.games.orEmpty().filterNotNull().filter { it.sourceGameId !in known }
                        state.copy(
                            searchResults = base + fresh,
                            searchNextPageToken = page.nextPageToken?.takeIf { it != token },
                            searchLoaded = true,
                            searching = false,
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _ui.update { it.copy(searching = false, searchError = pluginErrorText(e)) }
                }
            }
    }

    private fun loadPage(feedId: String?, token: String?) {
        val current = session ?: return
        _ui.update { it.copy(loading = true, pageError = null) }
        pageJob =
            viewModelScope.launch {
                try {
                    val page = fetchPage(current, feedId, token)
                    val freshRaw = page.games.orEmpty().filterNotNull()
                    // Empty personal library on initial open: automatically switch to the plugin's first feed
                    // so brand-new accounts immediately browse real playable games instead of an empty screen.
                    val conn = _ui.value.connection as? CatalogConnection.Connected
                    if (feedId == null && token == null && freshRaw.isEmpty() &&
                        !userPickedFeed && conn != null && conn.feeds.isNotEmpty()
                    ) {
                        val firstFeed = conn.feeds.first().id
                        _ui.update {
                            it.copy(
                                selectedFeedId = firstFeed,
                                games = emptyList(),
                                nextPageToken = null,
                                loaded = false,
                                loading = false,
                            )
                        }
                        loadPage(firstFeed, null)
                        return@launch
                    }
                    _ui.update { state ->
                        if (state.selectedFeedId != feedId) return@update state
                        val known = state.games.mapTo(HashSet()) { it.sourceGameId }
                        val fresh = freshRaw.filter { it.sourceGameId !in known }
                        state.copy(
                            games = state.games + fresh,
                            nextPageToken = page.nextPageToken?.takeIf { it != token },
                            loaded = true,
                            loading = false,
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _ui.update { it.copy(loading = false, pageError = pluginErrorText(e)) }
                }
            }
    }

    private suspend fun fetchPage(session: PluginSession, feedId: String?, token: String?) = if (feedId == null) {
        session.listGames(token, PluginContract.DEFAULT_PAGE_SIZE)
    } else {
        session.listFeedGames(feedId, token, PluginContract.DEFAULT_PAGE_SIZE)
    }

    /** Fetches [game]'s details with all its variants; preserves [game] as preview while loading. */
    fun openGame(game: SourceGame) {
        val sourceGameId = game.sourceGameId
        val current = session ?: return
        _detail.value = GameDetail.Loading(sourceGameId, preview = game)
        viewModelScope.launch {
            val result =
                try {
                    current.getGame(sourceGameId)?.let { GameDetail.Ready(it) }
                        ?: GameDetail.Failed(sourceGameId, graph.string(R.string.catalog_game_gone), preview = game)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    GameDetail.Failed(sourceGameId, pluginErrorText(e), preview = game)
                }
            if (_detail.value?.sourceGameId == sourceGameId) _detail.value = result
        }
    }

    fun retryDetail() {
        val d = _detail.value ?: return
        val preview = d.preview ?: SourceGame().apply { sourceGameId = d.sourceGameId }
        openGame(preview)
    }

    fun closeGame() {
        _detail.value = null
    }

    private val _starting = MutableStateFlow<Map<String, SourceAction>>(emptyMap())

    /**
     * Installs asked for but not yet started by the plugin, by source game: set the moment the
     * button is pressed, so the first tap answers while the plugin binds and handshakes.
     */
    val starting: StateFlow<Map<String, SourceAction>> = _starting.asStateFlow()

    /** Installs, updates or (with [verify]) repairs [game] at [variantId], preserving the store title. */
    fun install(game: SourceGame, variantId: String, verify: Boolean) {
        if (game.sourceGameId in _starting.value) return
        val title = game.title?.trim()?.ifEmpty { null }
        val existingEntry =
            host.managedGames.value.entries.firstOrNull { (_, record) ->
                record.pluginId == pluginId && record.sourceGameId == game.sourceGameId
            }
        val liveGameId =
            (graph.sdk.sessions.state.value as? build.amphora.sdk.session.SessionState.Live)
                ?.session
                ?.gameId
        if (existingEntry != null && liveGameId == existingEntry.key) {
            graph.messages.show(
                graph.string(R.string.msg_update_blocked_running, title ?: game.sourceGameId),
                Message.Tone.Warn,
            )
            return
        }
        val alreadyInstalled = game.sourceGameId in installs.value.managed || existingEntry != null
        val variantBytes =
            game.variants
                .orEmpty()
                .filterNotNull()
                .firstOrNull { it.id == variantId }
                ?.sizeBytes
                ?.takeIf { it > 0L }
                ?: game.sizeBytes.takeIf { it > 0L }
        // Only pre-check full archive size for fresh installs; repairs and delta updates reuse existing files.
        if (!verify && !alreadyInstalled && variantBytes != null) {
            val available =
                runCatching { android.os.StatFs(graph.sdk.dataDir.path).availableBytes }.getOrNull()
            if (available != null && available < variantBytes) {
                graph.messages.show(
                    graph.string(
                        R.string.msg_install_low_storage,
                        build.amphora.ui.format.Formats.bytes(variantBytes),
                        build.amphora.ui.format.Formats.bytes(available),
                    ),
                    Message.Tone.Error,
                )
                return
            }
        }
        val id = game.sourceGameId
        _starting.update { it + (id to if (verify) SourceAction.Verify else SourceAction.Update) }
        graph.scope.launch {
            try {
                host.install(pluginId, id, variantId, verify = verify, title = title, sourceGame = game)
                graph.messages.show(
                    graph.string(
                        if (verify) R.string.msg_verify_started else R.string.msg_install_started,
                        title ?: id,
                    ),
                    Message.Tone.Ok,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                graph.showPluginError(e)
            } finally {
                _starting.update { it - id }
            }
        }
    }

    fun control(install: ActiveInstall, action: Int) = graph.controlInstall(install, action)

    fun retry(install: ActiveInstall) = graph.retryInstall(install)

    /** Synchronous cover cache hit (null on miss), preventing placeholder flicker during scroll. */
    fun cachedCover(sourceGameId: String): ImageBitmap? = artwork.peek(pluginId, sourceGameId)

    /**
     * The cover of [sourceGameId], downsampled for a grid card, or null when the plugin has none.
     * Uses the process-wide memory LRU + disk cache under `cacheDir/plugin-artwork`.
     */
    suspend fun cover(sourceGameId: String): ImageBitmap? {
        artwork.peek(pluginId, sourceGameId)?.let { return it }
        val current = session ?: return null
        return artwork.getOrLoad(pluginId, sourceGameId) {
            try {
                current.fetchArtworkBytes(sourceGameId, ArtworkKind.COVER)
            } catch (e: CancellationException) {
                throw e
            } catch (_: PluginException) {
                null
            } catch (_: IOException) {
                null
            }
        }
    }

    private companion object {
        const val SEARCH_DEBOUNCE_MS = 350L
        const val MAX_DRAIN_PAGES = 15
    }
}
