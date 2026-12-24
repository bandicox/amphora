package build.amphora.settings

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.FilterList
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.UnfoldMore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import build.amphora.LocalAppGraph
import build.amphora.Message
import build.amphora.R
import build.amphora.sdk.library.Game
import build.amphora.sdk.session.LaunchTarget
import build.amphora.sdk.session.SessionState
import build.amphora.sdk.settings.Availability
import build.amphora.sdk.settings.ResolvedSetting
import build.amphora.sdk.settings.SettingGroup
import build.amphora.sdk.settings.SettingLevel
import build.amphora.sdk.settings.SettingType
import build.amphora.sdk.settings.SettingsCatalog
import build.amphora.sdk.settings.ValueSource
import build.amphora.shell.ConfirmDialog
import build.amphora.shell.FixedScreen
import build.amphora.shell.Screen
import build.amphora.shell.SearchShortcut
import build.amphora.shell.launchAnchor
import build.amphora.shell.rememberLaunchGate
import build.amphora.shell.screenBottomInset
import build.amphora.ui.components.AmphoraButton
import build.amphora.ui.components.AmphoraHaptics
import build.amphora.ui.components.AmphoraMenu
import build.amphora.ui.components.AmphoraMenuDivider
import build.amphora.ui.components.AmphoraMenuItem
import build.amphora.ui.components.AmphoraSwitch
import build.amphora.ui.components.ButtonKind
import build.amphora.ui.components.ButtonSize
import build.amphora.ui.components.Callout
import build.amphora.ui.components.EmptyState
import build.amphora.ui.components.Hairline
import build.amphora.ui.components.IconAction
import build.amphora.ui.components.Panel
import build.amphora.ui.components.SearchField
import build.amphora.ui.components.SearchFieldController
import build.amphora.ui.components.SectionHeader
import build.amphora.ui.components.Segmented
import build.amphora.ui.components.StatusDot
import build.amphora.ui.components.Tag
import build.amphora.ui.components.Tone
import build.amphora.ui.components.focusableClick
import build.amphora.ui.components.rememberSearchFieldController
import build.amphora.ui.components.verticalScrollEdgeFade
import build.amphora.ui.theme.Amphora
import kotlinx.coroutines.launch

/**
 * Global settings when [gameId] is null, otherwise one game's overrides; [initialRecommendedOnly]
 * opens on the game's maintained fixes (from the game page's "N recommended" badge).
 */
@Composable
fun SettingsScreen(gameId: String?, onBack: (() -> Unit)?, initialRecommendedOnly: Boolean = false) {
    val graph = LocalAppGraph.current
    val model = viewModel { SettingsViewModel(graph, gameId) }
    val ui by model.state.collectAsStateWithLifecycle()
    val liveSession by model.liveSession.collectAsStateWithLifecycle()
    val session by model.session.collectAsStateWithLifecycle()
    val runtimeReady by model.runtimeReady.collectAsStateWithLifecycle()
    val updating by model.updating.collectAsStateWithLifecycle()
    val restarting by graph.launcher.restarting.collectAsStateWithLifecycle()
    val gate = rememberLaunchGate()
    val floodColor = Amphora.colors.canvas
    var playBounds by remember { mutableStateOf<Rect?>(null) }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmReset by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var selectedGroupName by rememberSaveable { mutableStateOf<String?>(null) }
    var modifiedOnly by rememberSaveable { mutableStateOf(false) }
    var recommendedOnly by rememberSaveable { mutableStateOf(initialRecommendedOnly) }
    // Compact layouts swap the toolbar for the search field while searching.
    var searching by rememberSaveable { mutableStateOf(false) }
    val searchController = rememberSearchFieldController()
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    // Back closes the search (clearing its filter) before it leaves the page.
    BackHandler(enabled = searching || query.isNotEmpty()) {
        query = ""
        searching = false
        focusManager.clearFocus()
    }
    val listState = rememberLazyListState()
    // A user drag ends a search edit (never the field's own bring-into-view scroll).
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { if (it is DragInteraction.Start) focusManager.clearFocus() }
    }

    when (val state = ui) {
        SettingsUi.Loading -> Screen(
            title = if (gameId == null) stringResource(R.string.settings_title) else " ",
            onBack = onBack,
        ) {}
        SettingsUi.GameMissing ->
            Screen(
                title = stringResource(R.string.settings_game_title),
                overline = stringResource(R.string.settings_overline_game),
                onBack = onBack,
            ) {
                item {
                    Panel(Modifier.fillMaxWidth()) {
                        EmptyState(Icons.Outlined.ErrorOutline, stringResource(R.string.game_missing_title))
                    }
                }
            }
        is SettingsUi.Ready -> {
            val game = (state.context as? SettingsContext.ForGame)?.game
            val androidContext = LocalContext.current
            val title = game?.title ?: stringResource(R.string.settings_title)
            val overline = stringResource(
                if (game != null) R.string.settings_overline_game else R.string.settings_overline_global,
            )
            val subtitle = stringResource(
                if (game != null) R.string.settings_subtitle_game else R.string.settings_subtitle_global,
            )
            val trimmedQuery = query.trim()
            val visibleGroups = remember(state.groups, trimmedQuery, androidContext) {
                val nonEmpty = state.groups.filter { it.items.isNotEmpty() || it.hidden > 0 }
                if (trimmedQuery.isEmpty()) {
                    nonEmpty
                } else {
                    nonEmpty.mapNotNull { g ->
                        val matched = g.items.filter { item ->
                            item.spec.doc.title(androidContext).contains(trimmedQuery, ignoreCase = true) ||
                                item.spec.doc.summary(androidContext).contains(trimmedQuery, ignoreCase = true) ||
                                item.spec.id.contains(trimmedQuery, ignoreCase = true)
                        }
                        if (matched.isEmpty()) null else g.copy(items = matched, hidden = 0)
                    }
                }
            }
            val selectedGroup = selectedGroupName?.let { name ->
                visibleGroups.firstOrNull { it.group.name == name }?.group
            }
            LaunchedEffect(state.setHere) {
                if (state.setHere == 0 && modifiedOnly) modifiedOnly = false
            }
            LaunchedEffect(state.recommendedItems.size) {
                if (state.recommendedItems.isEmpty() && recommendedOnly) recommendedOnly = false
            }
            val displayedGroups =
                when {
                    trimmedQuery.isNotEmpty() -> visibleGroups
                    recommendedOnly ->
                        visibleGroups.mapNotNull { g ->
                            val recs = g.items.filter { it.fix != null }
                            if (recs.isEmpty()) null else g.copy(items = recs, hidden = 0)
                        }
                    modifiedOnly ->
                        visibleGroups.mapNotNull { g ->
                            val changed = g.items.filter { state.context.setHere(it) }
                            if (changed.isEmpty()) null else g.copy(items = changed, hidden = 0)
                        }
                    selectedGroup == null -> visibleGroups
                    else -> visibleGroups.filter { it.group == selectedGroup }
                }

            val onInlineSet: (String, String?) -> Unit = { id, value ->
                if (id == "graphics.vulkanDriver" && value != "imported" && game != null) {
                    graph.sdk.vulkanDrivers.selectForGame(game.id, null)
                }
                val opensCustomSheet = id == SettingsCatalog.RESOLUTION && value == "custom"
                model.set(id, value, showUndo = !opensCustomSheet)
                if (opensCustomSheet) {
                    editing = SettingsCatalog.RESOLUTION_CUSTOM
                }
            }

            val inspecting = editing?.let(state::item)
            LaunchedEffect(editing, inspecting) {
                if (editing != null && inspecting == null) editing = null
            }
            // Never let a bottom snackbar collide with an open Inspector side sheet.
            LaunchedEffect(inspecting != null) {
                if (inspecting != null) graph.messages.dismiss()
            }
            val displayedCount = displayedGroups.sumOf { it.items.size }

            BoxWithConstraints(Modifier.fillMaxSize()) {
                val wide = maxWidth >= 780.dp
                // Gamepad Y filters the settings. The wide toolbar always shows the field; a compact
                // one swaps it in, and its toolbar row may have scrolled away.
                SearchShortcut {
                    if (wide) {
                        searchController.activate()
                    } else {
                        searching = true
                        scope.launch {
                            listState.scrollToItem(0)
                            searchController.activate()
                        }
                    }
                }
                if (wide) {
                    // Both columns run edge to edge under the gesture bar: they pad past it and
                    // fade into it, as every `Screen` list does.
                    val bottomInset = screenBottomInset()
                    FixedScreen(
                        title = title,
                        overline = overline,
                        edgeToEdgeBottom = true,
                        onBack = onBack,
                        actions = {
                            if (state.setHere > 0) {
                                IconAction(
                                    Icons.Outlined.RestartAlt,
                                    stringResource(R.string.settings_reset_all_desc),
                                    { confirmReset = ALL },
                                    tint = Amphora.colors.text,
                                )
                            }
                            if (game != null && session is SessionState.Idle && runtimeReady && !updating &&
                                !restarting
                            ) {
                                AmphoraButton(
                                    stringResource(R.string.game_btn_play),
                                    onClick = { gate.request(LaunchTarget.Play(game), playBounds) },
                                    modifier = Modifier.launchAnchor(graph.launcher.anchors, LaunchTarget.Play(game)) {
                                        playBounds = it
                                    },
                                    kind = ButtonKind.Primary,
                                    size = ButtonSize.Compact,
                                    icon = Icons.Outlined.PlayArrow,
                                )
                            }
                        },
                    ) {
                        SettingsToolbar(
                            state = state,
                            shownCount = displayedCount,
                            query = query,
                            onQuery = { query = it },
                            onLevel = model::setLevel,
                            wide = true,
                            searching = false,
                            onSearching = {},
                            searchController = searchController,
                        )
                        if (game != null) {
                            CompatibilityToolPanel(game)
                            ManualVulkanDriverPanel(
                                game = game,
                                selectedPreference = state.item("graphics.vulkanDriver")?.value ?: "auto",
                                onImportedSelected = { model.set("graphics.vulkanDriver", "imported") },
                                onImportedCleared = { model.set("graphics.vulkanDriver", "auto") },
                            )
                        }
                        liveSession?.let { running ->
                            LiveSessionNotice(
                                title = running.title,
                                restarting = restarting,
                                canRestart = game != null && running.gameId == game.id && runtimeReady && !updating,
                                onResume = graph.launcher::resume,
                                onRestart = {
                                    game?.let { g ->
                                        graph.launcher.restart(
                                            target = LaunchTarget.Play(g),
                                            floodColor = floodColor,
                                            hostContext = androidContext,
                                        )
                                    }
                                },
                            )
                        }
                        if (state.context is SettingsContext.ForGame && state.recommendedItems.isNotEmpty()) {
                            RecommendedFixesBanner(
                                items = state.recommendedItems,
                                activeCount = state.activeFixCount,
                                onOpenItem = { editing = it },
                            )
                        }
                        Row(
                            Modifier.fillMaxWidth().weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(20.dp),
                        ) {
                            GroupSidebar(
                                groups = state.groups.filter { it.items.isNotEmpty() || it.hidden > 0 },
                                selected =
                                if (trimmedQuery.isNotEmpty() || modifiedOnly || recommendedOnly) {
                                    null
                                } else {
                                    selectedGroup
                                },
                                modifiedOnly = trimmedQuery.isEmpty() && modifiedOnly,
                                recommendedOnly = trimmedQuery.isEmpty() && recommendedOnly,
                                totalModified = state.setHere,
                                totalRecommended = state.recommendedItems.size,
                                onSelect = {
                                    query = ""
                                    modifiedOnly = false
                                    recommendedOnly = false
                                    selectedGroupName = it?.name
                                },
                                onSelectModified = {
                                    query = ""
                                    modifiedOnly = true
                                    recommendedOnly = false
                                    selectedGroupName = null
                                },
                                onSelectRecommended = {
                                    query = ""
                                    modifiedOnly = false
                                    recommendedOnly = true
                                    selectedGroupName = null
                                },
                                footnote = subtitle,
                                bottomInset = bottomInset,
                                modifier = Modifier.width(SETTINGS_RAIL_WIDTH).fillMaxHeight(),
                            )
                            LazyColumn(
                                state = listState,
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .verticalScrollEdgeFade(listState, bottomFadeHeight = bottomInset + EDGE_FADE),
                                contentPadding = PaddingValues(bottom = bottomInset + EDGE_BOTTOM_ROOM),
                                verticalArrangement = Arrangement.spacedBy(16.dp),
                            ) {
                                if (displayedGroups.isEmpty()) {
                                    item(key = "search-empty") {
                                        Panel(Modifier.fillMaxWidth()) {
                                            EmptyState(
                                                Icons.Outlined.Search,
                                                stringResource(R.string.settings_search_empty, trimmedQuery),
                                            )
                                        }
                                    }
                                } else {
                                    displayedGroups.forEach { group ->
                                        item(key = "group:${group.group.name}", contentType = "group") {
                                            GroupPanel(
                                                group = group,
                                                context = state.context,
                                                level = state.level,
                                                wide = true,
                                                onOpen = { editing = it },
                                                onSet = onInlineSet,
                                                onReset = { confirmReset = group.group.name },
                                                onShowMore = { model.setLevel(nextLevel(state.level)) },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    Screen(
                        title = title,
                        overline = overline,
                        onBack = onBack,
                        state = listState,
                        actions = {
                            if (state.setHere > 0) {
                                IconAction(
                                    Icons.Outlined.RestartAlt,
                                    stringResource(R.string.settings_reset_all_desc),
                                    { confirmReset = ALL },
                                    tint = Amphora.colors.text,
                                )
                            }
                            if (game != null && session is SessionState.Idle && runtimeReady && !updating &&
                                !restarting
                            ) {
                                AmphoraButton(
                                    stringResource(R.string.game_btn_play),
                                    onClick = { gate.request(LaunchTarget.Play(game), playBounds) },
                                    modifier = Modifier.launchAnchor(graph.launcher.anchors, LaunchTarget.Play(game)) {
                                        playBounds = it
                                    },
                                    kind = ButtonKind.Primary,
                                    size = ButtonSize.Compact,
                                    icon = Icons.Outlined.PlayArrow,
                                )
                            }
                        },
                    ) {
                        item(key = "toolbar") {
                            SettingsToolbar(
                                state = state,
                                shownCount = displayedCount,
                                query = query,
                                onQuery = { query = it },
                                onLevel = model::setLevel,
                                wide = false,
                                searching = searching,
                                onSearching = { searching = it },
                                searchController = searchController,
                                filter = {
                                    CompactGroupFilter(
                                        groups = state.groups.filter { it.items.isNotEmpty() || it.hidden > 0 },
                                        selected = selectedGroup,
                                        modifiedOnly = modifiedOnly,
                                        recommendedOnly = recommendedOnly,
                                        totalModified = state.setHere,
                                        totalRecommended = state.recommendedItems.size,
                                        onSelect = {
                                            query = ""
                                            modifiedOnly = false
                                            recommendedOnly = false
                                            selectedGroupName = it?.name
                                        },
                                        onSelectModified = {
                                            query = ""
                                            modifiedOnly = true
                                            recommendedOnly = false
                                            selectedGroupName = null
                                        },
                                        onSelectRecommended = {
                                            query = ""
                                            modifiedOnly = false
                                            recommendedOnly = true
                                            selectedGroupName = null
                                        },
                                    )
                                },
                            )
                        }
                        if (game != null) {
                            item(key = "compatibility-tools") {
                                CompatibilityToolPanel(game)
                            }
                            item(key = "manual-vulkan-driver") {
                                ManualVulkanDriverPanel(
                                    game = game,
                                    selectedPreference = state.item("graphics.vulkanDriver")?.value ?: "auto",
                                    onImportedSelected = { model.set("graphics.vulkanDriver", "imported") },
                                    onImportedCleared = { model.set("graphics.vulkanDriver", "auto") },
                                )
                            }
                        }
                        liveSession?.let { running ->
                            item(key = "live-notice") {
                                LiveSessionNotice(
                                    title = running.title,
                                    restarting = restarting,
                                    canRestart = game != null && running.gameId == game.id && runtimeReady && !updating,
                                    onResume = graph.launcher::resume,
                                    onRestart = {
                                        game?.let { g ->
                                            graph.launcher.restart(
                                                target = LaunchTarget.Play(g),
                                                floodColor = floodColor,
                                                hostContext = androidContext,
                                            )
                                        }
                                    },
                                )
                            }
                        }
                        if (state.context is SettingsContext.ForGame && state.recommendedItems.isNotEmpty()) {
                            item(key = "recommended-banner") {
                                RecommendedFixesBanner(
                                    items = state.recommendedItems,
                                    activeCount = state.activeFixCount,
                                    onOpenItem = { editing = it },
                                )
                            }
                        }
                        if (displayedGroups.isEmpty()) {
                            item(key = "search-empty") {
                                Panel(Modifier.fillMaxWidth()) {
                                    EmptyState(
                                        Icons.Outlined.Search,
                                        stringResource(R.string.settings_search_empty, trimmedQuery),
                                    )
                                }
                            }
                        } else {
                            displayedGroups.forEach { group ->
                                item(key = "group:${group.group.name}", contentType = "group") {
                                    GroupPanel(
                                        group = group,
                                        context = state.context,
                                        level = state.level,
                                        wide = false,
                                        onOpen = { editing = it },
                                        onSet = onInlineSet,
                                        onReset = { confirmReset = group.group.name },
                                        onShowMore = { model.setLevel(nextLevel(state.level)) },
                                    )
                                }
                            }
                        }
                    }
                }

                SettingInspectorOverlay(
                    item = inspecting,
                    context = state.context,
                    showId = state.level != SettingLevel.Basic,
                    wide = wide,
                    onSet = { value ->
                        inspecting?.let { item ->
                            if (item.spec.id == "graphics.vulkanDriver" && value != "imported" && game != null) {
                                graph.sdk.vulkanDrivers.selectForGame(game.id, null)
                            }
                            model.set(item.spec.id, value)
                        }
                    },
                    onDismiss = { editing = null },
                )
            }

            confirmReset?.let { which ->
                val group = SettingGroup.entries.firstOrNull { it.name == which }
                ConfirmDialog(
                    title =
                    if (group == null) {
                        stringResource(R.string.settings_reset_all_title)
                    } else {
                        stringResource(R.string.settings_reset_group_title, stringResource(group.titleRes))
                    },
                    message =
                    stringResource(
                        when {
                            game != null && group == null -> R.string.settings_reset_game_all
                            game != null -> R.string.settings_reset_game_group
                            group == null -> R.string.settings_reset_global_all
                            else -> R.string.settings_reset_global_group
                        },
                    ),
                    confirmLabel = stringResource(R.string.btn_reset),
                    onConfirm = { model.reset(group) },
                    onDismiss = { confirmReset = null },
                )
            }
        }
    }
}

private const val ALL = "*"

private fun nextLevel(level: SettingLevel): SettingLevel = SettingLevel.entries.getOrElse(level.ordinal + 1) { level }

/**
 * One toolbar row under the header (header budget: two rows). Wide: level, counts, search.
 * Compact: level and a search button that swaps the row for the search field while searching.
 */
@Composable
private fun SettingsToolbar(
    state: SettingsUi.Ready,
    shownCount: Int,
    query: String,
    onQuery: (String) -> Unit,
    onLevel: (SettingLevel) -> Unit,
    wide: Boolean,
    searching: Boolean,
    onSearching: (Boolean) -> Unit,
    searchController: SearchFieldController,
    filter: @Composable () -> Unit = {},
) {
    val levelLabels = SettingLevel.entries.associateWith { stringResource(it.labelRes) }
    val clearDesc = stringResource(R.string.settings_inspector_close)
    if (wide) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // The tier switch spans the group rail below it: one column edge from header to footnote.
            Segmented(
                SettingLevel.entries,
                state.level,
                onLevel,
                label = { levelLabels.getValue(it) },
                modifier = Modifier.width(SETTINGS_RAIL_WIDTH),
                stretch = true,
            )
            Spacer(Modifier.weight(1f))
            ToolbarCounts(state, shownCount)
            SearchField(
                query = query,
                onQuery = onQuery,
                placeholder = stringResource(R.string.settings_search_placeholder),
                clearContentDescription = clearDesc,
                controller = searchController,
                modifier = Modifier.width(248.dp),
            )
        }
        return
    }
    if (searching || query.isNotEmpty()) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SearchField(
                query = query,
                onQuery = onQuery,
                placeholder = stringResource(R.string.settings_search_placeholder),
                clearContentDescription = clearDesc,
                controller = searchController,
                modifier = Modifier.weight(1f),
            )
            IconAction(Icons.Outlined.Close, stringResource(R.string.settings_search_close), {
                onQuery("")
                onSearching(false)
            })
        }
    } else {
        // A 360dp phone cannot fit the level switch, counts and two buttons on one line: the
        // counts drop to a quiet subline and the switch takes whatever width is left.
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Box(Modifier.weight(1f)) {
                    Segmented(SettingLevel.entries, state.level, onLevel, label = { levelLabels.getValue(it) })
                }
                filter()
                // One-shot: the field takes focus and the keyboard when opened, never on scrolling back.
                IconAction(Icons.Outlined.Search, stringResource(R.string.settings_search_open), {
                    onSearching(true)
                    searchController.activate()
                })
            }
            if (state.setHere > 0 || state.activeFixCount > 0) {
                ToolbarCounts(state, shownCount = null, Modifier.padding(start = 2.dp))
            }
        }
    }
}

/** "20 shown · ● 3 changed · ● 2 recommended", one quiet mono line. */
@Composable
private fun ToolbarCounts(state: SettingsUi.Ready, shownCount: Int?, modifier: Modifier = Modifier) {
    val colors = Amphora.colors
    Row(
        modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (shownCount != null) {
            Text(
                stringResource(R.string.settings_showing, shownCount),
                style = Amphora.type.monoSmall,
                color = colors.textFaint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (state.setHere > 0) {
            if (shownCount != null) Spacer(Modifier.width(4.dp))
            StatusDot(Tone.Accent, size = 6.dp)
            Text(
                stringResource(R.string.settings_modified, state.setHere),
                style = Amphora.type.monoSmall,
                color = colors.accent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (state.activeFixCount > 0) {
            Spacer(Modifier.width(4.dp))
            StatusDot(Tone.Ok, size = 6.dp)
            Text(
                stringResource(R.string.settings_recommended_count, state.activeFixCount),
                style = Amphora.type.monoSmall,
                color = colors.ok,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun LiveSessionNotice(
    title: String,
    restarting: Boolean,
    canRestart: Boolean,
    onResume: () -> Unit,
    onRestart: () -> Unit,
) {
    Callout(
        title = stringResource(R.string.settings_live_session_notice, title),
        tone = Tone.Ok,
        pulse = true,
        actions = {
            AmphoraButton(
                stringResource(R.string.game_btn_resume),
                onResume,
                kind = ButtonKind.Secondary,
                size = ButtonSize.Compact,
                icon = Icons.Outlined.PlayArrow,
                enabled = !restarting,
            )
            if (canRestart) {
                AmphoraButton(
                    stringResource(
                        if (restarting) R.string.settings_btn_restarting else R.string.settings_btn_restart_game,
                    ),
                    onRestart,
                    kind = ButtonKind.Primary,
                    size = ButtonSize.Compact,
                    icon = Icons.Outlined.Refresh,
                    enabled = !restarting,
                )
            }
        },
    )
}

@Composable
private fun RecommendedFixesBanner(items: List<ResolvedSetting>, activeCount: Int, onOpenItem: (String) -> Unit) {
    val androidContext = LocalContext.current
    val sources = remember(items) {
        items.mapNotNull { it.fix?.source }.distinct().joinToString(" · ")
    }
    val headline =
        if (activeCount > 0) {
            pluralStringResource(R.plurals.settings_recommended_banner_applied, activeCount, activeCount)
        } else {
            pluralStringResource(R.plurals.settings_recommended_banner_overridden, items.size, items.size)
        }
    Callout(
        headline,
        tone = if (activeCount > 0) Tone.Ok else Tone.Info,
        detail = sources.ifEmpty { null },
        detailMono = true,
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items.forEach { item ->
                val active = item.source is ValueSource.Fix
                // A fix the player overrides still names what it recommends, next to what runs.
                val recommended = item.fix?.values?.get(item.spec.id) ?: item.value
                val value = if (active) {
                    display(item, recommended)
                } else {
                    stringResource(
                        R.string.settings_fix_chip_overridden,
                        display(item, recommended),
                        display(item, item.value),
                    )
                }
                val label = "${item.spec.doc.title(androidContext)}: $value"
                val shape = MaterialTheme.shapes.extraSmall
                Box(Modifier.clip(shape).focusableClick(shape) { onOpenItem(item.spec.id) }) {
                    Tag(label, tone = if (active) Tone.Ok else Tone.Neutral)
                }
            }
        }
    }
}

/** Compact stand-in for the sidebar: the same All / Modified / Recommended / group jumps, in a menu. */
@Composable
private fun CompactGroupFilter(
    groups: List<SettingsGroupUi>,
    selected: SettingGroup?,
    modifiedOnly: Boolean,
    recommendedOnly: Boolean,
    totalModified: Int,
    totalRecommended: Int,
    onSelect: (SettingGroup?) -> Unit,
    onSelectModified: () -> Unit,
    onSelectRecommended: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val filtered = modifiedOnly || recommendedOnly || selected != null
    Box {
        IconAction(
            Icons.Outlined.FilterList,
            stringResource(R.string.settings_filter_desc),
            { open = true },
            tint = if (filtered) Amphora.colors.accent else Amphora.colors.textMuted,
        )
        AmphoraMenu(expanded = open, onDismiss = { open = false }) {
            fun pick(action: () -> Unit) {
                open = false
                action()
            }
            AmphoraMenuItem(
                stringResource(R.string.settings_group_all),
                { pick { onSelect(null) } },
                selected = !filtered,
            )
            AmphoraMenuItem(
                stringResource(R.string.settings_group_modified),
                { pick(onSelectModified) },
                selected = modifiedOnly,
                enabled = totalModified > 0,
                trailing = { if (totalModified > 0) Tag("$totalModified", tone = Tone.Accent) },
            )
            if (totalRecommended > 0) {
                AmphoraMenuItem(
                    stringResource(R.string.settings_group_recommended),
                    { pick(onSelectRecommended) },
                    selected = recommendedOnly,
                    trailing = { Tag("$totalRecommended", tone = Tone.Ok) },
                )
            }
            AmphoraMenuDivider()
            groups.forEach { g ->
                AmphoraMenuItem(
                    stringResource(g.group.titleRes),
                    { pick { onSelect(g.group) } },
                    selected = !modifiedOnly && !recommendedOnly && selected == g.group,
                    trailing = { if (g.setHere > 0) Tag("${g.setHere}", tone = Tone.Accent) },
                )
            }
        }
    }
}

@Composable
private fun GroupSidebar(
    groups: List<SettingsGroupUi>,
    selected: SettingGroup?,
    modifiedOnly: Boolean,
    recommendedOnly: Boolean,
    totalModified: Int,
    totalRecommended: Int,
    onSelect: (SettingGroup?) -> Unit,
    onSelectModified: () -> Unit,
    onSelectRecommended: () -> Unit,
    modifier: Modifier = Modifier,
    footnote: String? = null,
    bottomInset: Dp = 0.dp,
) {
    val scroll = rememberScrollState()
    Column(
        modifier = modifier
            .verticalScrollEdgeFade(scroll, bottomFadeHeight = bottomInset + EDGE_FADE)
            .verticalScroll(scroll)
            .padding(bottom = bottomInset + EDGE_BOTTOM_ROOM),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        SidebarRow(
            title = stringResource(R.string.settings_group_all),
            modifiedCount = 0,
            selected = selected == null && !modifiedOnly && !recommendedOnly,
            onClick = { onSelect(null) },
        )
        // Always mounted in a fixed slot so modifying the first setting never shifts categories below.
        SidebarRow(
            title = stringResource(R.string.settings_group_modified),
            modifiedCount = totalModified,
            selected = modifiedOnly && totalModified > 0,
            enabled = totalModified > 0,
            onClick = onSelectModified,
        )
        if (totalRecommended > 0) {
            SidebarRow(
                title = stringResource(R.string.settings_group_recommended),
                modifiedCount = totalRecommended,
                countTone = Tone.Ok,
                selected = recommendedOnly,
                onClick = onSelectRecommended,
            )
        }
        Spacer(Modifier.height(4.dp))
        Hairline()
        Spacer(Modifier.height(4.dp))
        groups.forEach { g ->
            SidebarRow(
                title = stringResource(g.group.titleRes),
                modifiedCount = g.setHere,
                selected = !modifiedOnly && !recommendedOnly && selected == g.group,
                onClick = { onSelect(g.group) },
            )
        }
        if (footnote != null) {
            Spacer(Modifier.height(10.dp))
            Hairline()
            Spacer(Modifier.height(10.dp))
            Text(
                footnote,
                style = MaterialTheme.typography.labelSmall,
                color = Amphora.colors.textFaint,
                modifier = Modifier.padding(horizontal = 10.dp),
            )
        }
    }
}

@Composable
private fun SidebarRow(
    title: String,
    modifiedCount: Int,
    selected: Boolean,
    enabled: Boolean = true,
    countTone: Tone = Tone.Accent,
    onClick: () -> Unit,
) {
    val colors = Amphora.colors
    val view = LocalView.current
    val shape = MaterialTheme.shapes.small
    val bg by animateColorAsState(if (selected) colors.surfaceRaised else Color.Transparent, label = "sideBg")
    val border by animateColorAsState(if (selected) colors.hairlineStrong else Color.Transparent, label = "sideBorder")
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 38.dp)
            .alpha(if (enabled) 1f else 0.42f)
            .clip(shape)
            .background(bg)
            .border(1.dp, border, shape)
            .focusableClick(shape, enabled = enabled, role = Role.Tab) {
                if (!selected) AmphoraHaptics.tick(view)
                onClick()
            }
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier
                .width(3.dp)
                .height(16.dp)
                .clip(CircleShape)
                .background(if (selected) colors.accent else Color.Transparent),
        )
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            color = if (selected) colors.text else colors.textMuted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (modifiedCount > 0) Tag("$modifiedCount", tone = countTone)
    }
}

@Composable
private fun GroupPanel(
    group: SettingsGroupUi,
    context: SettingsContext,
    level: SettingLevel,
    wide: Boolean,
    onOpen: (String) -> Unit,
    onSet: (String, String?) -> Unit,
    onReset: () -> Unit,
    onShowMore: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = Amphora.colors
    Panel(
        modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 6.dp, end = 6.dp, top = 16.dp, bottom = 6.dp),
    ) {
        Column(Modifier.padding(horizontal = 12.dp)) {
            SectionHeader(stringResource(group.group.titleRes)) {
                if (group.setHere > 0) {
                    Tag(stringResource(R.string.settings_modified, group.setHere), tone = Tone.Accent)
                    IconAction(Icons.Outlined.RestartAlt, stringResource(R.string.settings_reset_group_desc), onReset)
                }
            }
            Text(
                stringResource(group.group.summaryRes),
                style = MaterialTheme.typography.bodySmall,
                color = colors.textMuted,
            )
        }
        Spacer(Modifier.height(8.dp))
        group.items.forEachIndexed { index, item ->
            if (index > 0) Hairline(Modifier.padding(horizontal = 12.dp))
            SettingRow(
                item = item,
                context = context,
                showId = level != SettingLevel.Basic,
                wide = wide,
                onOpen = { onOpen(item.spec.id) },
                onSet = { onSet(item.spec.id, it) },
            )
        }
        if (group.hidden > 0) {
            Hairline(Modifier.padding(horizontal = 12.dp))
            Row(
                Modifier
                    .fillMaxWidth()
                    .focusableClick(MaterialTheme.shapes.medium, onClick = onShowMore)
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Outlined.UnfoldMore, null, tint = colors.textFaint, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    pluralStringResource(
                        R.plurals.settings_more_hidden,
                        group.hidden,
                        group.hidden,
                        stringResource(nextLevel(level).labelRes),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textMuted,
                )
            }
        }
    }
}

@Composable
private fun SettingRow(
    item: ResolvedSetting,
    context: SettingsContext,
    showId: Boolean,
    wide: Boolean,
    onOpen: () -> Unit,
    onSet: (String?) -> Unit,
) {
    val colors = Amphora.colors
    val androidContext = LocalContext.current
    val spec = item.spec
    val setHere = context.setHere(item)
    val available = item.availability == Availability.Available
    val title = spec.doc.title(androidContext)
    val editDesc = stringResource(R.string.settings_edit_desc, title)
    Row(
        Modifier
            .fillMaxWidth()
            .focusableClick(MaterialTheme.shapes.medium, onClickLabel = editDesc, onClick = onOpen)
            .padding(start = 6.dp, end = 12.dp, top = 11.dp, bottom = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Dedicated left margin indicator so modified/recommended rows never shift title alignment.
        Box(
            Modifier
                .width(3.dp)
                .height(22.dp)
                .clip(CircleShape)
                .background(
                    when {
                        setHere -> colors.accent
                        item.source is ValueSource.Fix -> colors.ok
                        else -> Color.Transparent
                    },
                ),
        )
        Spacer(Modifier.width(9.dp))
        Column(Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (available) colors.text else colors.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                SourceTag(item, context)
                if (spec.level == SettingLevel.Developer) {
                    Tag("dev", tone = Tone.Dev)
                }
            }
            Text(
                spec.doc.summary(androidContext),
                style = MaterialTheme.typography.bodySmall,
                color = colors.textMuted,
                maxLines = if (wide) 2 else Int.MAX_VALUE,
                overflow = TextOverflow.Ellipsis,
            )
            val hasMetaTags = showId || item.availability != Availability.Available || item.invalid.isNotEmpty()
            if (hasMetaTags) {
                Spacer(Modifier.height(4.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (showId) {
                        Text(spec.id, style = Amphora.type.monoSmall, color = colors.textFaint)
                    }
                    when (val a = item.availability) {
                        is Availability.NeedsComponent -> Tag(
                            stringResource(
                                R.string.tag_needs_component,
                                stringResource(a.component.labelRes),
                                a.component.milestone,
                            ),
                            tone = Tone.Warn,
                        )
                        is Availability.Planned -> Tag(stringResource(R.string.tag_planned), tone = Tone.Info)
                        Availability.UnsupportedPlatform ->
                            Tag(stringResource(R.string.tag_unsupported_platform), tone = Tone.Warn)
                        Availability.Available -> Unit
                    }
                    if (item.invalid.isNotEmpty()) {
                        Tag(stringResource(R.string.settings_tag_invalid), tone = Tone.Danger)
                    }
                }
            }
            if (item.fixOverridesGlobal) {
                Spacer(Modifier.height(4.dp))
                Text(
                    stringResource(
                        R.string.settings_fix_overrides_global,
                        display(item, item.globalValue.orEmpty()),
                        item.fix?.reason.orEmpty(),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.info,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            } else if (item.source is ValueSource.Fix && item.fix != null) {
                Spacer(Modifier.height(4.dp))
                Text(
                    stringResource(R.string.settings_fix_reason, item.fix!!.reason),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.ok,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(if (wide) 14.dp else 10.dp))
        Box(contentAlignment = Alignment.CenterEnd) {
            when (val type = spec.type) {
                SettingType.Toggle ->
                    AmphoraSwitch(
                        checked = item.value == SettingType.Toggle.ON,
                        onCheckedChange = { on -> onSet(if (on) SettingType.Toggle.ON else SettingType.Toggle.OFF) },
                    )
                is SettingType.Choice -> {
                    val inlineSegmented =
                        wide &&
                            type.options.size in 2..3 &&
                            type.options.all { it.available && it.label(androidContext).length <= 14 }
                    if (inlineSegmented) {
                        val labels = type.options.associate { it.key to it.label(androidContext) }
                        Segmented(
                            options = type.options.map { it.key },
                            selected = item.value,
                            onSelect = { onSet(it) },
                            label = { labels.getValue(it) },
                        )
                    } else {
                        InlineChoiceChip(
                            item = item,
                            type = type,
                            context = context,
                            setHere = setHere,
                            onPick = onSet,
                        )
                    }
                }
                is SettingType.Text ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            display(item, item.value),
                            style = Amphora.type.mono,
                            color = if (setHere) colors.accent else colors.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = 168.dp),
                        )
                        Icon(
                            Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                            contentDescription = null,
                            tint = colors.textFaint,
                            modifier = Modifier.size(18.dp),
                        )
                    }
            }
        }
    }
}

/** 1-tap inline value chip with anchored dropdown menu — zero modal tax for multi-option enums. */
@Composable
private fun InlineChoiceChip(
    item: ResolvedSetting,
    type: SettingType.Choice,
    context: SettingsContext,
    setHere: Boolean,
    onPick: (String) -> Unit,
) {
    val colors = Amphora.colors
    val androidContext = LocalContext.current
    val view = LocalView.current
    var expanded by remember { mutableStateOf(false) }
    val shape = MaterialTheme.shapes.small
    val inheritedKey = context.inherited(item)
    val recommendedKey = context.recommendedValue(item)
    val valueText = display(item, item.value)
    Box {
        Row(
            modifier = Modifier
                .clip(shape)
                .background(if (expanded) colors.surfaceRaised else colors.surfaceSunken)
                .border(
                    1.dp,
                    if (expanded || setHere) colors.accent.copy(alpha = 0.45f) else colors.hairlineStrong,
                    shape,
                )
                .focusableClick(shape, role = Role.DropdownList) {
                    AmphoraHaptics.tick(view)
                    expanded = true
                }
                .padding(horizontal = 11.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                valueText,
                style = MaterialTheme.typography.labelLarge,
                color = if (setHere) colors.accent else colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 160.dp),
            )
            Icon(
                Icons.Outlined.KeyboardArrowDown,
                contentDescription = null,
                tint = colors.textMuted,
                modifier = Modifier.size(16.dp),
            )
        }
        AmphoraMenu(expanded = expanded, onDismiss = { expanded = false }, modifier = Modifier.heightIn(max = 320.dp)) {
            type.options.forEach { option ->
                val isSelected = option.key == item.value
                val isRecommended = option.key == recommendedKey
                val marker = when {
                    !option.available -> stringResource(R.string.editor_marker_unavailable)
                    isRecommended -> stringResource(R.string.editor_marker_recommended)
                    option.key == inheritedKey ->
                        stringResource(
                            if (context is SettingsContext.ForGame) {
                                R.string.editor_marker_inherited
                            } else {
                                R.string.editor_marker_default
                            },
                        )
                    else -> null
                }
                AmphoraMenuItem(
                    text = option.label(androidContext),
                    detail = option.detail(androidContext),
                    selected = isSelected,
                    enabled = option.available,
                    trailing = marker?.let { { Tag(it, tone = if (isRecommended) Tone.Ok else Tone.Neutral) } },
                    onClick = {
                        expanded = false
                        if (!isSelected) onPick(option.key)
                    },
                )
            }
        }
    }
}

@Composable
private fun SourceTag(item: ResolvedSetting, context: SettingsContext) {
    when (item.source) {
        ValueSource.Default -> Unit
        ValueSource.Global ->
            if (context is SettingsContext.ForGame) {
                Tag(
                    stringResource(R.string.settings_source_global),
                    tone = Tone.Info,
                )
            }
        is ValueSource.Fix -> Tag(stringResource(R.string.settings_source_fix), tone = Tone.Ok)
        ValueSource.Game -> Tag(stringResource(R.string.settings_source_game), tone = Tone.Accent)
    }
}

/** The wide layout's group rail, and the tier switch above it. */
private val SETTINGS_RAIL_WIDTH = 216.dp

/** Room under the last row of a wide column that scrolls to the screen edge, past the system bar. */
private val EDGE_BOTTOM_ROOM = 44.dp

/** How far such a column's rows fade out above the system bar. */
private val EDGE_FADE = 18.dp

@Composable
private fun ManualVulkanDriverPanel(
    game: Game,
    selectedPreference: String,
    onImportedSelected: () -> Unit,
    onImportedCleared: () -> Unit,
) {
    val graph = LocalAppGraph.current
    val manager = graph.sdk.vulkanDrivers
    val drivers by manager.drivers.collectAsStateWithLifecycle()
    var selectedId by remember(game.id) {
        mutableStateOf(
            if (selectedPreference == "imported") manager.selectedForGame(game.id)?.id else null,
        )
    }
    LaunchedEffect(game.id, drivers, selectedPreference) {
        selectedId = if (selectedPreference == "imported") manager.selectedForGame(game.id)?.id else null
    }
    val session by graph.sdk.sessions.state.collectAsStateWithLifecycle()
    val canMutateDrivers = session is SessionState.Idle
    val scope = rememberCoroutineScope()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                try {
                    val imported = manager.importDriver(uri)
                    check(manager.selectForGame(game.id, imported.id)) {
                        "Could not save this game's imported driver selection"
                    }
                    selectedId = imported.id
                    onImportedSelected()
                    graph.messages.show(
                        "Imported ${imported.name} ${imported.version}. GPU compatibility is not verified.",
                        Message.Tone.Ok,
                    )
                } catch (error: Exception) {
                    graph.messages.show(
                        "Driver import failed: ${error.message ?: error.javaClass.simpleName}",
                        Message.Tone.Error,
                    )
                }
            }
        }
    }

    Panel(Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionHeader(title = "Manual Vulkan Driver")
            Text(
                "Import a ZIP package with driver.json or a standalone libvulkan_*.so. Files are copied into Amphora's private storage.",
                style = MaterialTheme.typography.bodySmall,
                color = Amphora.colors.textMuted,
            )
            AmphoraButton(
                text = "Import driver (.zip / .so)",
                onClick = { picker.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
                size = ButtonSize.Compact,
                kind = ButtonKind.Primary,
                enabled = canMutateDrivers,
            )
            if (drivers.isEmpty()) {
                Text(
                    "No custom drivers imported.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Amphora.colors.textMuted,
                )
            } else {
                drivers.forEach { driver ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(driver.name, style = MaterialTheme.typography.bodyMedium, color = Amphora.colors.text)
                            Text(
                                "${driver.version} · ${driver.abi} · SHA-256 ${driver.sha256.take(12)}…",
                                style = MaterialTheme.typography.labelSmall,
                                color = Amphora.colors.textMuted,
                            )
                            if (driver.supportedGpu.isNotEmpty()) {
                                Text(
                                    "Declared GPU: ${driver.supportedGpu.joinToString()}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Amphora.colors.textMuted,
                                )
                            }
                        }
                        AmphoraButton(
                            text = if (selectedId == driver.id) "Selected" else "Use",
                            onClick = {
                                if (manager.selectForGame(game.id, driver.id)) {
                                    selectedId = driver.id
                                    onImportedSelected()
                                }
                            },
                            enabled = canMutateDrivers && selectedId != driver.id,
                            size = ButtonSize.Compact,
                            kind = if (selectedId == driver.id) ButtonKind.Primary else ButtonKind.Secondary,
                        )
                        AmphoraButton(
                            text = "Remove",
                            onClick = {
                                scope.launch {
                                    val wasSelected = selectedId == driver.id
                                    if (manager.removeDriver(driver.id)) {
                                        if (wasSelected) {
                                            selectedId = null
                                            onImportedCleared()
                                        }
                                        graph.messages.show("Removed ${driver.name}.", Message.Tone.Ok)
                                    } else {
                                        graph.messages.show("Could not remove imported driver.", Message.Tone.Error)
                                    }
                                }
                            },
                            size = ButtonSize.Compact,
                            kind = ButtonKind.Danger,
                            enabled = canMutateDrivers,
                        )
                    }
                }
            }
            Text(
                "Validation checks archive safety and ELF64 AArch64 headers only. It does not prove Vulkan HAL symbols, dependencies, GPU compatibility, or runtime loading.",
                style = MaterialTheme.typography.labelSmall,
                color = Amphora.colors.textMuted,
            )
        }
    }
}
