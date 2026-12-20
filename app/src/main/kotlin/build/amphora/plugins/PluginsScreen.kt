package build.amphora.plugins

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Storefront
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import build.amphora.LocalAppGraph
import build.amphora.R
import build.amphora.library.GameArtwork
import build.amphora.library.ShowcaseStage
import build.amphora.library.SpotlightBackdrop
import build.amphora.library.rememberStageArtwork
import build.amphora.library.rememberStageScroll
import build.amphora.plugin.host.DiscoveredPlugin
import build.amphora.plugin.host.TrustStatus
import build.amphora.plugin.host.WasmPluginBundleInfo
import build.amphora.sdk.engine.RuntimeState
import build.amphora.sdk.library.Game
import build.amphora.sdk.session.LaunchTarget
import build.amphora.sdk.session.SessionState
import build.amphora.shell.Screen
import build.amphora.shell.gridItems
import build.amphora.shell.launchAnchor
import build.amphora.shell.rememberLaunchGate
import build.amphora.shell.rememberNow
import build.amphora.ui.components.AmphoraButton
import build.amphora.ui.components.AmphoraDialog
import build.amphora.ui.components.AmphoraMenu
import build.amphora.ui.components.AmphoraMenuItem
import build.amphora.ui.components.ButtonKind
import build.amphora.ui.components.ButtonSize
import build.amphora.ui.components.Callout
import build.amphora.ui.components.CodeWell
import build.amphora.ui.components.EmptyState
import build.amphora.ui.components.Hairline
import build.amphora.ui.components.IconAction
import build.amphora.ui.components.InlineDisclosure
import build.amphora.ui.components.KeyValueRow
import build.amphora.ui.components.ListRow
import build.amphora.ui.components.Panel
import build.amphora.ui.components.ProgressTrack
import build.amphora.ui.components.SectionHeader
import build.amphora.ui.components.SectionLabel
import build.amphora.ui.components.Tag
import build.amphora.ui.components.Tone
import build.amphora.ui.components.extractCoverPalette
import build.amphora.ui.components.focusableClick
import build.amphora.ui.format.formatAgo
import build.amphora.ui.theme.Amphora

/**
 * Game sources: the plugin apps found on the device, whether Amphora trusts each one, and every
 * install they are running. Nothing is bound until the user enabled a plugin here after
 * comparing its package and signing certificate (17 §5.3).
 */
/** Screen top padding + the title row and list spacing: where the hub's stage starts. */
private val HUB_HEADER_BAND = 84.dp
private val HUB_HEADER_BAND_COMPACT = 70.dp
private val HUB_STAGE = 220.dp

@Composable
fun PluginsScreen(onBack: (() -> Unit)?, onOpenCatalog: (String) -> Unit, onOpenGame: (String) -> Unit) {
    val graph = LocalAppGraph.current
    val context = LocalContext.current
    val model = viewModel { PluginsViewModel(graph) }
    val ui by model.ui.collectAsStateWithLifecycle()
    val pendingBundle by model.pendingBundle.collectAsStateWithLifecycle()
    var trusting by rememberSaveable { mutableStateOf<String?>(null) }
    var disabling by rememberSaveable { mutableStateOf<String?>(null) }
    var inspecting by rememberSaveable { mutableStateOf<String?>(null) }
    val pickBundle =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) model.inspectBundleUri(context.contentResolver, uri)
        }
    val openBundlePicker = { pickBundle.launch(arrayOf("*/*")) }
    LifecycleResumeEffect(model) {
        model.refresh()
        onPauseOrDispose {}
    }
    // The hub's stage: the store game played (or installed) last, so the storefront opens on
    // something of the player's rather than a list of plugins. A game the player hid from the
    // library is not put back on a stage here.
    val enabledIds = remember(ui.plugins) {
        ui.plugins.filter { it.trust == TrustStatus.Enabled }.map { it.pluginId }.toSet()
    }
    val showcase = remember(ui.games, ui.managed, enabledIds) {
        ui.games
            .filter { !it.hidden && ui.managed[it.id]?.pluginId in enabledIds }
            .sortedByDescending { it.lastPlayedAt ?: it.addedAt }
            .take(4)
    }
    val showcaseArt by produceState<Pair<Game, ImageBitmap>?>(null, showcase) {
        value = showcase.firstNotNullOfOrNull { game ->
            val record = ui.managed[game.id] ?: return@firstNotNullOfOrNull null
            graph.pluginArtwork.peekOrDisk(record.pluginId, record.sourceGameId)?.let { game to it }
        }
    }
    val listState = rememberLazyListState()
    val density = LocalDensity.current
    val now by rememberNow(periodMillis = 60_000)
    val gate = rememberLaunchGate()
    val runtime by graph.sdk.runtime.state.collectAsStateWithLifecycle()
    val session by graph.sdk.sessions.state.collectAsStateWithLifecycle()
    val liveGameId = (session as? SessionState.Live)?.session?.gameId
    val canLaunch = runtime is RuntimeState.Ready && session is SessionState.Idle

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 600.dp
        val headerBand = if (wide) HUB_HEADER_BAND else HUB_HEADER_BAND_COMPACT
        val artBand = maxWidth * 0.40f - 30.dp
        val stage = rememberStageScroll(listState, "showcase", with(density) { headerBand.toPx() })
        val featured = showcaseArt
        val featuredArtwork = rememberStageArtwork(featured?.second)
        if (featured != null) {
            val (game, _) = featured
            val artwork = featuredArtwork
            SpotlightBackdrop(
                seed = game.id,
                title = game.title,
                artwork = artwork,
                height = headerBand + (if (wide) HUB_STAGE else artBand + 120.dp) + 96.dp,
                headerBand = headerBand,
                stage = stage,
            )
        }
        Screen(
            title = stringResource(R.string.tab_store),
            // With a stage the hub explains itself; the plugin primer stays for the empty storefront.
            subtitle = if (featured == null) stringResource(R.string.plugins_subtitle) else null,
            onBack = onBack,
            state = listState,
            actions = {
                AmphoraButton(
                    stringResource(R.string.plugins_btn_install_bundle),
                    onClick = openBundlePicker,
                    kind = ButtonKind.Secondary,
                    size = ButtonSize.Compact,
                    icon = Icons.Outlined.Add,
                )
                IconAction(
                    Icons.Outlined.Refresh,
                    stringResource(R.string.btn_refresh),
                    onClick = model::refresh,
                    enabled = !ui.refreshing,
                )
            },
        ) { layout ->
            featured?.let { (game, _) ->
                val record = ui.managed[game.id] ?: return@let
                val store = ui.pluginName(record.pluginId)
                item(key = "showcase") {
                    val buttonSize = if (layout.wide) ButtonSize.Large else ButtonSize.Regular
                    var playBounds by remember { mutableStateOf<Rect?>(null) }
                    // The player's own latest store game: play (or resume) it here, its store one step aside.
                    ShowcaseStage(
                        eyebrow = stringResource(
                            if (game.lastPlayedAt != null) {
                                R.string.library_hero_continue
                            } else {
                                R.string.store_showcase_installed
                            },
                        ),
                        title = game.title,
                        byline = (game.lastPlayedAt ?: game.addedAt).let { formatAgo(it, now) },
                        wide = layout.wide,
                        height = HUB_STAGE,
                        artBand = artBand,
                        tags = { Tag(store, tone = Tone.Accent) },
                    ) {
                        if (liveGameId == game.id) {
                            AmphoraButton(
                                stringResource(R.string.game_btn_resume),
                                onClick = graph.launcher::resume,
                                kind = ButtonKind.Primary,
                                size = buttonSize,
                                icon = Icons.Outlined.PlayArrow,
                            )
                        } else {
                            AmphoraButton(
                                stringResource(R.string.game_btn_play),
                                onClick = { gate.request(LaunchTarget.Play(game), playBounds) },
                                modifier = Modifier.launchAnchor(graph.launcher.anchors, LaunchTarget.Play(game)) {
                                    playBounds = it
                                },
                                kind = ButtonKind.Primary,
                                size = buttonSize,
                                icon = Icons.Outlined.PlayArrow,
                                enabled = canLaunch,
                            )
                        }
                        AmphoraButton(
                            stringResource(R.string.store_showcase_open, store),
                            onClick = { onOpenCatalog(record.pluginId) },
                            kind = ButtonKind.Secondary,
                            size = buttonSize,
                            icon = Icons.Outlined.Storefront,
                        )
                        IconAction(
                            Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                            stringResource(R.string.library_hero_details),
                            onClick = { onOpenGame(game.id) },
                        )
                    }
                }
            }
            if (ui.plugins.isEmpty()) {
                item(key = "plugins-empty") {
                    Panel(Modifier.fillMaxWidth()) {
                        if (ui.refreshing) {
                            ProgressTrack(null, ticks = false, height = 4.dp)
                        } else {
                            EmptyState(
                                Icons.Outlined.Extension,
                                stringResource(R.string.plugins_empty_title),
                                detail = stringResource(R.string.plugins_empty_detail),
                                action = {
                                    AmphoraButton(
                                        stringResource(R.string.plugins_btn_install_bundle),
                                        onClick = openBundlePicker,
                                        kind = ButtonKind.Primary,
                                        icon = Icons.Outlined.Add,
                                    )
                                },
                            )
                        }
                    }
                }
            }
            // The storefront first (one tile per enabled store), then every source's trust and identity.
            val (enabled, available) = ui.plugins.partition { it.trust == TrustStatus.Enabled }
            val hueSlots = ui.plugins.map { it.packageName }.sorted()
            if (enabled.isNotEmpty()) {
                item(key = "stores-header") { SectionHeader(stringResource(R.string.plugins_section_enabled)) }
                gridItems(
                    enabled,
                    layout.columns(380.dp, 14.dp),
                    key = { "store:${it.key}" },
                    contentType = "store",
                    spacing = 14.dp,
                ) { plugin ->
                    StoreTile(
                        plugin = plugin,
                        hueSlot = hueSlots.indexOf(plugin.packageName),
                        games = ui.managedBy(plugin),
                        onBrowse = { onOpenCatalog(plugin.pluginId) },
                        onDetails = { inspecting = plugin.key },
                        onDisable = {
                            if (ui.managedBy(plugin) > 0) {
                                disabling = plugin.key
                            } else {
                                model.disable(plugin, removeInstalledFiles = false)
                            }
                        },
                    )
                }
            }
            // Enabled stores live only as tiles (their identity and Disable sit in each tile's menu);
            // this list is for sources still waiting to be trusted.
            listOf(
                R.string.plugins_section_available to available,
            ).filter { it.second.isNotEmpty() }.forEach { (titleRes, group) ->
                item(key = "plugins-$titleRes") {
                    Panel(Modifier.fillMaxWidth(), contentPadding = PaddingValues(8.dp)) {
                        SectionHeader(stringResource(titleRes), RowInset) { Tag("${group.size}") }
                        group.forEachIndexed { index, plugin ->
                            if (index > 0) Hairline()
                            PluginRow(
                                plugin = plugin,
                                hueSlot = hueSlots.indexOf(plugin.packageName),
                                games = ui.managedBy(plugin),
                                onEnable = {
                                    if (plugin.trust == TrustStatus.SignatureChanged) {
                                        trusting = plugin.key
                                    } else {
                                        plugin.certSha256.firstOrNull()?.let { cert -> model.enable(plugin, cert) }
                                    }
                                },
                                onDisable = {
                                    if (ui.managedBy(plugin) > 0) {
                                        disabling = plugin.key
                                    } else {
                                        model.disable(plugin, removeInstalledFiles = false)
                                    }
                                },
                            )
                        }
                    }
                }
            }
            item(key = "note") {
                Text(
                    stringResource(R.string.plugins_security_note),
                    style = Amphora.type.monoSmall,
                    color = Amphora.colors.textFaint,
                )
            }
        }
    }

    pendingBundle?.let { bundle ->
        val existing = ui.plugins.firstOrNull { it.isWasm && it.pluginId == bundle.info.pluginId }
        WasmBundleInstallDialog(
            info = bundle.info,
            existingPlugin = existing,
            onConfirm = model::confirmInstallBundle,
            onDismiss = model::dismissPendingBundle,
        )
    }
    ui.plugins.firstOrNull { it.key == trusting }?.let { plugin ->
        TrustDialog(plugin, onConfirm = { model.enable(plugin, it) }, onDismiss = { trusting = null })
    }
    ui.plugins.firstOrNull { it.key == inspecting }?.let { plugin ->
        PluginDetailsDialog(plugin, onDismiss = { inspecting = null })
    }
    ui.plugins.firstOrNull { it.key == disabling }?.let { plugin ->
        DisableDialog(
            plugin,
            games = ui.managedBy(plugin),
            onConfirm = { model.disable(plugin, it) },
            onDismiss = { disabling = null },
        )
    }
}

// Headers and details inside a tightly padded list panel line up with the rows' own padding.
private val RowInset = Modifier.padding(horizontal = 10.dp)

/**
 * One plugin: the row itself browses an enabled source; an untrusted one offers Enable beside it.
 * Identity (plugin id, certificate digest) and Disable wait behind "Details".
 */
@Composable
private fun PluginRow(
    plugin: DiscoveredPlugin,
    hueSlot: Int,
    games: Int,
    onEnable: () -> Unit,
    onDisable: () -> Unit,
) {
    val colors = Amphora.colors
    val enabled = plugin.trust == TrustStatus.Enabled
    var showDetails by rememberSaveable(plugin.key) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        ListRow(
            plugin.displayName.ifBlank { plugin.packageName },
            detail = listOfNotNull(
                plugin.packageName,
                games.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.plugins_games_installed, it, it) },
            ).joinToString(" · "),
            detailMono = true,
            leading = {
                PluginIcon(plugin.packageName, hueSlot, plugin.displayName.ifBlank { plugin.packageName }, enabled)
            },
            trailing = {
                when (plugin.trust) {
                    TrustStatus.Enabled -> TrustPill(plugin.trust)
                    TrustStatus.Available, TrustStatus.SignatureChanged -> {
                        if (plugin.trust == TrustStatus.SignatureChanged) TrustPill(plugin.trust)
                        AmphoraButton(
                            stringResource(R.string.btn_enable),
                            onEnable,
                            kind = if (plugin.trust ==
                                TrustStatus.SignatureChanged
                            ) {
                                ButtonKind.Danger
                            } else {
                                ButtonKind.Secondary
                            },
                            size = ButtonSize.Compact,
                            icon = Icons.Outlined.VerifiedUser,
                        )
                    }
                    else -> TrustPill(plugin.trust)
                }
            },
        )
        Column(Modifier.padding(start = 54.dp, end = 10.dp, bottom = 8.dp)) {
            trustDetail(plugin.trust)?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (plugin.trust == TrustStatus.SignatureChanged) colors.danger else colors.warn,
                    modifier = Modifier.padding(start = 6.dp, bottom = 4.dp),
                )
            }
            InlineDisclosure(
                stringResource(R.string.plugins_details_show),
                expanded = showDetails,
                onToggle = { showDetails = !showDetails },
            ) {
                Column(Modifier.padding(start = 6.dp).widthIn(max = 640.dp)) {
                    val keyWidth = 88.dp
                    KeyValueRow(stringResource(R.string.kv_package), plugin.packageName, labelWidth = keyWidth)
                    KeyValueRow(
                        stringResource(R.string.kv_plugin_id),
                        plugin.pluginId.ifEmpty { "—" },
                        labelWidth = keyWidth,
                    )
                    plugin.certSha256.forEach { cert ->
                        KeyValueRow("SHA-256", certFingerprintLines(cert, 16).joinToString("\n"), labelWidth = keyWidth)
                    }
                    if (enabled) {
                        Spacer(Modifier.height(8.dp))
                        AmphoraButton(
                            stringResource(R.string.btn_disable),
                            onDisable,
                            kind = ButtonKind.Danger,
                            size = ButtonSize.Compact,
                            icon = Icons.Outlined.Block,
                        )
                    }
                }
            }
        }
    }
}

/**
 * One enabled store as a storefront door: a neutral tile (the store's icon, or its hued monogram,
 * is the only color, so a row of stores never reads as a row of paint swatches), the name and what it
 * already put in the library. The whole tile opens the catalog.
 */
@Composable
private fun StoreTile(
    plugin: DiscoveredPlugin,
    hueSlot: Int,
    games: Int,
    onBrowse: () -> Unit,
    onDetails: () -> Unit,
    onDisable: () -> Unit,
) {
    val colors = Amphora.colors
    val shape = MaterialTheme.shapes.large
    val hue = pluginHue(hueSlot)
    val name = plugin.displayName.ifBlank { plugin.packageName }
    Row(
        Modifier
            .fillMaxWidth()
            .height(112.dp)
            .clip(shape)
            .background(colors.surface)
            .border(1.dp, colors.hairline, shape)
            .focusableClick(shape, onClickLabel = name, onClick = onBrowse)
            .padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        PluginMark(plugin.packageName, name, size = 56.dp, tint = hue, shape = MaterialTheme.shapes.medium)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(name, style = MaterialTheme.typography.titleLarge, color = colors.text, maxLines = 1)
            Text(
                if (games > 0) {
                    pluralStringResource(R.plurals.plugins_games_installed, games, games)
                } else {
                    stringResource(R.string.plugins_store_browse)
                },
                style = MaterialTheme.typography.bodySmall,
                color = colors.textMuted,
                maxLines = 1,
            )
            Text(
                if (plugin.isWasm) {
                    listOfNotNull(plugin.version?.let { "v$it" }, plugin.pluginId).joinToString(" · ")
                } else {
                    plugin.packageName
                },
                style = Amphora.type.monoSmall,
                color = colors.textFaint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        StoreTileMenu(isWasm = plugin.isWasm, onDetails = onDetails, onDisable = onDisable)
        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, tint = colors.textMuted)
    }
}

@Composable
private fun StoreTileMenu(isWasm: Boolean, onDetails: () -> Unit, onDisable: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconAction(Icons.Outlined.MoreHoriz, stringResource(R.string.plugins_store_more), { open = true })
        AmphoraMenu(expanded = open, onDismiss = { open = false }) {
            AmphoraMenuItem(
                stringResource(R.string.plugins_details_show),
                {
                    open = false
                    onDetails()
                },
                icon = Icons.Outlined.VerifiedUser,
            )
            AmphoraMenuItem(
                stringResource(if (isWasm) R.string.btn_remove else R.string.btn_disable),
                {
                    open = false
                    onDisable()
                },
                icon = if (isWasm) Icons.Outlined.DeleteOutline else Icons.Outlined.Block,
                danger = true,
            )
        }
    }
}

/** An enabled store's identity: package, plugin id and the signing certificate it was trusted with. */
@Composable
private fun PluginDetailsDialog(plugin: DiscoveredPlugin, onDismiss: () -> Unit) {
    AmphoraDialog(
        title = plugin.displayName.ifBlank { plugin.packageName },
        onDismiss = onDismiss,
        icon = Icons.Outlined.VerifiedUser,
        maxWidth = 560.dp,
        actions = { AmphoraButton(stringResource(R.string.btn_done), onDismiss, kind = ButtonKind.Secondary) },
    ) {
        val keyWidth = 88.dp
        if (!plugin.isWasm) {
            KeyValueRow(stringResource(R.string.kv_package), plugin.packageName, labelWidth = keyWidth)
        }
        KeyValueRow(stringResource(R.string.kv_plugin_id), plugin.pluginId.ifEmpty { "—" }, labelWidth = keyWidth)
        plugin.version?.let { ver ->
            KeyValueRow(stringResource(R.string.kv_version), ver, labelWidth = keyWidth)
        }
        if (plugin.allowedDomains.isNotEmpty()) {
            KeyValueRow(
                stringResource(R.string.kv_domains),
                plugin.allowedDomains.joinToString(", "),
                labelWidth = keyWidth,
            )
        }
        val keyLabel = if (plugin.isWasm) "Ed25519" else "SHA-256"
        plugin.certSha256.forEach { cert ->
            KeyValueRow(keyLabel, certFingerprintLines(cert, 16).joinToString("\n"), labelWidth = keyWidth)
        }
    }
}

/** Displays a verified `.apkg` bundle's publisher key, network domains, and secret permissions before install. */
@Composable
private fun WasmBundleInstallDialog(
    info: WasmPluginBundleInfo,
    existingPlugin: DiscoveredPlugin?,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = Amphora.colors
    val existingKey = existingPlugin?.pinnedCertSha256
    val keyMismatch =
        existingKey != null && !existingKey.equals(info.publisherPublicKeyHex, ignoreCase = true)
    val secretSet = remember(info.secretDomains) { info.secretDomains.map { it.lowercase() }.toSet() }
    val allDomains =
        remember(info.allowedDomains, info.secretDomains) {
            val seen = LinkedHashSet<String>()
            val out = ArrayList<String>()
            for (d in info.allowedDomains) {
                if (seen.add(d.lowercase())) out += d
            }
            for (d in info.secretDomains) {
                if (seen.add(d.lowercase())) out += d
            }
            out
        }
    AmphoraDialog(
        title = stringResource(R.string.plugins_bundle_title, info.displayName),
        onDismiss = onDismiss,
        icon = Icons.Outlined.VerifiedUser,
        maxWidth = 560.dp,
        actions = {
            AmphoraButton(stringResource(R.string.btn_cancel), onDismiss, kind = ButtonKind.Ghost)
            AmphoraButton(
                stringResource(R.string.btn_trust_install),
                onClick = onConfirm,
                enabled = !keyMismatch,
                kind = if (info.allowSecretRead || keyMismatch) ButtonKind.Danger else ButtonKind.Primary,
            )
        },
    ) {
        Column(
            Modifier
                .heightIn(max = 420.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Text(
                stringResource(R.string.plugins_bundle_body),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.textMuted,
            )
            Spacer(Modifier.height(10.dp))
            KeyValueRow(stringResource(R.string.kv_plugin_id), info.pluginId)
            KeyValueRow(stringResource(R.string.kv_version), info.version)
            info.homepage?.let { KeyValueRow(stringResource(R.string.kv_homepage), it) }
            if (keyMismatch) {
                Spacer(Modifier.height(10.dp))
                Callout(
                    title = stringResource(R.string.plugins_bundle_key_mismatch_title),
                    detail = stringResource(R.string.plugins_bundle_key_mismatch_detail),
                    tone = Tone.Danger,
                    icon = Icons.Outlined.WarningAmber,
                )
            }
            if (info.allowSecretRead) {
                Spacer(Modifier.height(10.dp))
                Callout(
                    title = stringResource(R.string.plugins_bundle_secret_read_title),
                    detail = stringResource(R.string.plugins_bundle_secret_read_detail),
                    tone = Tone.Warn,
                    icon = Icons.Outlined.WarningAmber,
                )
            }
            if (allDomains.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                SectionLabel(stringResource(R.string.plugins_bundle_domains))
                Spacer(Modifier.height(6.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    allDomains.forEach { domain ->
                        Tag(domain, tone = if (domain.lowercase() in secretSet) Tone.Warn else Tone.Neutral)
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            SectionLabel(stringResource(R.string.plugins_bundle_key))
            Spacer(Modifier.height(6.dp))
            CodeWell(certFingerprintLines(info.publisherPublicKeyHex), colorize = false)
        }
    }
}

@Composable
private fun pluginHue(hueSlot: Int): Color {
    val colors = Amphora.colors
    val hues = listOf(colors.accent, colors.info, colors.ok, colors.warn, colors.danger)
    return hues[hueSlot.coerceAtLeast(0) % hues.size]
}

/**
 * The plugin APK's own icon, or a monogram in a per-package hue when it ships none ([hueSlot] is
 * the package's place among installed plugins, so neighbours never share a color and two
 * icon-less "Steam" sources still tell apart).
 */
@Composable
private fun PluginIcon(packageName: String, hueSlot: Int, title: String, enabled: Boolean) {
    PluginMark(packageName, title, tint = pluginHue(hueSlot), enabled = enabled)
}

/** Shows exactly what is being trusted: the package and its full signing certificate digest. */
@Composable
private fun TrustDialog(plugin: DiscoveredPlugin, onConfirm: (String) -> Unit, onDismiss: () -> Unit) {
    val colors = Amphora.colors
    val cert = plugin.certSha256.firstOrNull() ?: return
    val changed = plugin.trust == TrustStatus.SignatureChanged
    AmphoraDialog(
        title = stringResource(R.string.plugins_trust_title, plugin.displayName.ifBlank { plugin.packageName }),
        onDismiss = onDismiss,
        actions = {
            AmphoraButton(stringResource(R.string.btn_cancel), onDismiss, kind = ButtonKind.Ghost)
            AmphoraButton(
                stringResource(R.string.btn_trust_enable),
                onClick = {
                    onDismiss()
                    onConfirm(cert)
                },
                kind = if (changed) ButtonKind.Danger else ButtonKind.Primary,
            )
        },
    ) {
        Column {
            Text(
                stringResource(R.string.plugins_trust_body),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.textMuted,
            )
            Spacer(Modifier.height(8.dp))
            KeyValueRow(stringResource(R.string.kv_package), plugin.packageName)
            KeyValueRow(stringResource(R.string.kv_plugin_id), plugin.pluginId)
            plugin.homepage?.let { KeyValueRow(stringResource(R.string.kv_homepage), it) }
            Spacer(Modifier.height(8.dp))
            SectionLabel(stringResource(R.string.plugins_trust_cert))
            Spacer(Modifier.height(6.dp))
            CodeWell(certFingerprintLines(cert), colorize = false)
            if (plugin.certSha256.size > 1) {
                Spacer(Modifier.height(6.dp))
                Text(
                    stringResource(R.string.plugins_trust_multiple_certs),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textMuted,
                )
            }
            val pinned = plugin.pinnedCertSha256
            if (changed && pinned != null) {
                Spacer(Modifier.height(10.dp))
                Text(
                    stringResource(R.string.plugins_trust_changed_warning),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.danger,
                )
                Spacer(Modifier.height(6.dp))
                SectionLabel(stringResource(R.string.plugins_trust_previous_cert))
                Spacer(Modifier.height(6.dp))
                CodeWell(certFingerprintLines(pinned), colorize = false)
            }
        }
    }
}

/** Disabling keeps installed games playable unless the user asks for their files to go too. */
@Composable
private fun DisableDialog(
    plugin: DiscoveredPlugin,
    games: Int,
    onConfirm: (removeInstalledFiles: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val decide = { remove: Boolean ->
        onDismiss()
        onConfirm(remove)
    }
    AmphoraDialog(
        title = stringResource(
            if (plugin.isWasm) R.string.plugins_remove_title else R.string.plugins_disable_title,
            plugin.displayName.ifBlank { plugin.packageName },
        ),
        onDismiss = onDismiss,
        actions = {
            AmphoraButton(stringResource(R.string.btn_cancel), onDismiss, kind = ButtonKind.Ghost)
            if (games > 0) {
                AmphoraButton(stringResource(R.string.btn_keep_games), { decide(false) }, kind = ButtonKind.Secondary)
                AmphoraButton(stringResource(R.string.btn_delete_games), { decide(true) }, kind = ButtonKind.Danger)
            } else {
                AmphoraButton(
                    stringResource(if (plugin.isWasm) R.string.btn_remove else R.string.btn_disable),
                    { decide(false) },
                    kind = ButtonKind.Danger,
                )
            }
        },
    ) {
        Column {
            Text(
                stringResource(if (plugin.isWasm) R.string.plugins_remove_body else R.string.plugins_disable_body),
                style = MaterialTheme.typography.bodyMedium,
                color = Amphora.colors.textMuted,
            )
            if (games > 0) {
                Spacer(Modifier.height(8.dp))
                Text(
                    pluralStringResource(R.plurals.plugins_disable_games, games, games),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Amphora.colors.text,
                )
            }
        }
    }
}
