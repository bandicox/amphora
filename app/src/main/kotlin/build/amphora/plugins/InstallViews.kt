package build.amphora.plugins

import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.SportsEsports
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import build.amphora.AppGraph
import build.amphora.LocalAppGraph
import build.amphora.R
import build.amphora.library.HEADER_RATIO
import build.amphora.plugin.ArtworkKind
import build.amphora.plugin.InstallAction
import build.amphora.plugin.InstallState
import build.amphora.plugin.PluginException
import build.amphora.plugin.host.ActiveInstall
import build.amphora.plugin.host.TrustStatus
import build.amphora.ui.components.AmphoraButton
import build.amphora.ui.components.AmphoraSideSheet
import build.amphora.ui.components.ButtonKind
import build.amphora.ui.components.ButtonSize
import build.amphora.ui.components.GameCover
import build.amphora.ui.components.Hairline
import build.amphora.ui.components.IconAction
import build.amphora.ui.components.Panel
import build.amphora.ui.components.ProgressTrack
import build.amphora.ui.components.Readout
import build.amphora.ui.components.SectionHeader
import build.amphora.ui.components.StatusDot
import build.amphora.ui.components.StatusPill
import build.amphora.ui.components.Tone
import build.amphora.ui.components.focusableClick
import build.amphora.ui.components.of
import build.amphora.ui.components.verticalScrollEdgeFade
import build.amphora.ui.format.Formats
import build.amphora.ui.format.formatEta
import build.amphora.ui.theme.Amphora
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@StringRes
private fun statusLabel(status: Int): Int = when (status) {
    InstallState.STATUS_QUEUED -> R.string.install_status_queued
    InstallState.STATUS_RUNNING -> R.string.install_status_running
    InstallState.STATUS_VERIFYING -> R.string.install_status_verifying
    InstallState.STATUS_PAUSED -> R.string.install_status_paused
    InstallState.STATUS_WAITING_NETWORK -> R.string.install_status_waiting_network
    InstallState.STATUS_WAITING_STORAGE -> R.string.install_status_waiting_storage
    InstallState.STATUS_WAITING_HOST -> R.string.install_status_waiting_host
    InstallState.STATUS_DONE -> R.string.pill_installed
    InstallState.STATUS_FAILED -> R.string.pill_failed
    InstallState.STATUS_CANCELLED -> R.string.install_status_cancelled
    else -> R.string.install_status_queued
}

private fun statusTone(install: ActiveInstall): Tone = when (install.status) {
    InstallState.STATUS_DONE -> Tone.Ok
    InstallState.STATUS_FAILED -> Tone.Danger
    InstallState.STATUS_CANCELLED -> Tone.Neutral
    InstallState.STATUS_PAUSED -> Tone.Neutral
    InstallState.STATUS_WAITING_NETWORK, InstallState.STATUS_WAITING_STORAGE, InstallState.STATUS_WAITING_HOST ->
        Tone.Warn
    else -> if (install.error != null) Tone.Warn else Tone.Accent
}

@Composable
fun InstallStatusPill(install: ActiveInstall) {
    val working = !install.isTerminal && install.status != InstallState.STATUS_PAUSED && install.error == null
    StatusPill(stringResource(statusLabel(install.status)), statusTone(install), pulse = working)
}

/**
 * Where a running install is, beyond its status: the phases that explain why a download slows
 * near its end. Depots fetch big files first, so the tail is a storm of small files bound by one
 * round trip each (bytes barely move while the file count climbs), then a whole-file check of the
 * last big files once every byte is in (100 %, no traffic). Without naming these the tail reads as
 * a stall.
 */
internal enum class InstallPhase { Downloading, SmallFiles, Finalizing, Verifying }

/** The [InstallPhase] for a running or verifying install; null for every other status. */
internal fun ActiveInstall.phase(): InstallPhase? {
    val allBytesIn = bytesTotal > 0L && bytesDone >= bytesTotal
    // A download reports VERIFYING for its own finishing pass; only a repair re-checks the files.
    if (status ==
        InstallState.STATUS_VERIFYING
    ) {
        return if (!verify &&
            allBytesIn
        ) {
            InstallPhase.Finalizing
        } else {
            InstallPhase.Verifying
        }
    }
    if (status != InstallState.STATUS_RUNNING) return null
    if (allBytesIn) return InstallPhase.Finalizing
    val filesLeft = (filesTotal - filesDone).coerceAtLeast(0)
    val bytesLeft = (bytesTotal - bytesDone).coerceAtLeast(0L)
    return if (filesTotal > 0 && filesLeft >= SMALL_FILE_TAIL_MIN && bytesLeft / filesLeft < SMALL_FILE_BYTES) {
        InstallPhase.SmallFiles
    } else {
        InstallPhase.Downloading
    }
}

/** Fewer files left than this is just the end of a download, not a small-file tail. */
private const val SMALL_FILE_TAIL_MIN = 24

/** Average bytes per remaining file under which each file costs more in round trips than bytes. */
private const val SMALL_FILE_BYTES = 512L * 1024

/**
 * One install from a game source: what it is, its live progress and the controls that apply now.
 * A finished install offers the game through [onOpenGame] (null where the row already sits on
 * that game's page, so no button leads nowhere); an ended one can be retried or dismissed.
 * [cover] shows the store art beside the title where the row stands alone (the downloads sheet).
 */
@Composable
fun InstallRow(
    install: ActiveInstall,
    title: String,
    source: String,
    onControl: (Int) -> Unit,
    onRetry: () -> Unit,
    onOpenGame: ((String) -> Unit)?,
    modifier: Modifier = Modifier,
    showCover: Boolean = false,
    cover: ImageBitmap? = null,
) {
    val colors = Amphora.colors
    Column(modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (showCover) {
                GameCover(
                    seed = install.sourceGameId,
                    title = title,
                    cover = cover,
                    aspectRatio = HEADER_RATIO,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.width(96.dp),
                )
                Spacer(Modifier.width(12.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = colors.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "$source · ${install.variantId}",
                    style = Amphora.type.monoSmall,
                    color = colors.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.padding(start = 12.dp))
            InstallStatusPill(install)
        }
        if (!install.isTerminal) {
            install.phase()?.let { phase ->
                Spacer(Modifier.height(10.dp))
                PhaseLine(install, phase)
            }
            Spacer(Modifier.height(10.dp))
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val finalizing = install.phase() == InstallPhase.Finalizing || install.phase() == InstallPhase.Verifying
                ProgressTrack(
                    install.fraction.takeUnless { install.phase() == InstallPhase.Verifying },
                    ticks = false,
                    height = 5.dp,
                    color = if (finalizing) colors.info else colors.accent,
                    modifier = Modifier.weight(1f),
                )
                install.fraction?.let { frac ->
                    Text(
                        "${(frac * 100).toInt()}%",
                        style = Amphora.type.monoSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = if (finalizing) colors.info else colors.accent,
                        maxLines = 1,
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Readout(
                    stringResource(R.string.runtime_readout_progress),
                    if (install.bytesTotal > 0) {
                        "${Formats.bytes(install.bytesDone)} / ${Formats.bytes(install.bytesTotal)}"
                    } else {
                        Formats.bytes(install.bytesDone)
                    },
                )
                if (install.filesTotal > 0) {
                    Readout(stringResource(R.string.readout_files), "${install.filesDone} / ${install.filesTotal}")
                }
                if (install.speedBps > 0) {
                    Readout(stringResource(R.string.runtime_readout_speed), Formats.rate(install.speedBps))
                }
                formatEta(install.bytesTotal - install.bytesDone, install.speedBps)?.let {
                    Readout(stringResource(R.string.runtime_readout_eta), it)
                }
            }
        }
        install.error?.userMessage?.takeIf { it.isNotBlank() }?.let { message ->
            Spacer(Modifier.height(8.dp))
            Text(
                "✗ $message",
                style = Amphora.type.mono,
                color = if (install.isTerminal) colors.danger else colors.warn,
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val gameId = install.gameId
            when {
                install.status == InstallState.STATUS_DONE && gameId != null && onOpenGame != null ->
                    AmphoraButton(
                        stringResource(R.string.btn_open_game),
                        { onOpenGame(gameId) },
                        kind = ButtonKind.Secondary,
                        size = ButtonSize.Compact,
                        icon = Icons.Outlined.SportsEsports,
                    )
                install.status == InstallState.STATUS_FAILED || install.status == InstallState.STATUS_CANCELLED ->
                    AmphoraButton(
                        stringResource(R.string.btn_retry),
                        onRetry,
                        kind = ButtonKind.Secondary,
                        size = ButtonSize.Compact,
                        icon = Icons.Outlined.Refresh,
                    )
                install.canResume ->
                    AmphoraButton(
                        stringResource(R.string.btn_resume),
                        { onControl(InstallAction.RESUME) },
                        kind = ButtonKind.Secondary,
                        size = ButtonSize.Compact,
                        icon = Icons.Outlined.PlayArrow,
                    )
                install.canPause ->
                    AmphoraButton(
                        stringResource(R.string.runtime_btn_pause),
                        { onControl(InstallAction.PAUSE) },
                        kind = ButtonKind.Secondary,
                        size = ButtonSize.Compact,
                        icon = Icons.Outlined.Pause,
                    )
            }
            if (install.isTerminal) {
                AmphoraButton(
                    stringResource(R.string.btn_dismiss),
                    { onControl(InstallAction.FORGET) },
                    kind = ButtonKind.Ghost,
                    size = ButtonSize.Compact,
                )
            } else {
                AmphoraButton(
                    stringResource(R.string.btn_cancel_install),
                    { onControl(InstallAction.CANCEL) },
                    kind = ButtonKind.Danger,
                    size = ButtonSize.Compact,
                    icon = Icons.Outlined.Close,
                )
            }
        }
    }
}

/**
 * The phase as a three-step track (download · check · add to library) and a line that says what is
 * happening now and, for the slow phases, why it is slow, so a crawling tail never reads as a stall.
 */
@Composable
private fun PhaseLine(install: ActiveInstall, phase: InstallPhase) {
    val colors = Amphora.colors
    val step = when (phase) {
        InstallPhase.Downloading, InstallPhase.SmallFiles -> 0
        InstallPhase.Finalizing, InstallPhase.Verifying -> 1
    }
    val steps = listOf(
        stringResource(R.string.install_step_download),
        stringResource(R.string.install_step_check),
        stringResource(R.string.install_step_library),
    )
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            steps.forEachIndexed { index, label ->
                if (index > 0) {
                    Box(
                        Modifier
                            .width(14.dp)
                            .height(1.dp)
                            .background(if (index <= step) colors.hairlineStrong else colors.hairline),
                    )
                }
                val tone = when {
                    index < step -> colors.ok
                    index == step -> if (step == 0) colors.accent else colors.info
                    else -> colors.textFaint
                }
                Box(Modifier.size(6.dp).clip(CircleShape).background(tone))
                Text(
                    label,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (index == step) colors.text else colors.textMuted,
                    maxLines = 1,
                )
            }
        }
        val (line, hint) = when (phase) {
            InstallPhase.Downloading -> null to null
            InstallPhase.SmallFiles -> pluralStringResource(
                R.plurals.install_phase_small_files,
                (install.filesTotal - install.filesDone).coerceAtLeast(0),
                (install.filesTotal - install.filesDone).coerceAtLeast(0),
            ) to stringResource(R.string.install_phase_small_files_hint)
            InstallPhase.Finalizing ->
                stringResource(R.string.install_phase_finalizing) to
                    stringResource(R.string.install_phase_finalizing_hint)
            InstallPhase.Verifying ->
                stringResource(R.string.install_phase_verifying) to
                    stringResource(R.string.install_phase_verifying_hint)
        }
        if (line != null) {
            Text(line, style = MaterialTheme.typography.bodySmall, color = colors.text)
        }
        if (hint != null) {
            Text(hint, style = MaterialTheme.typography.labelSmall, color = colors.textMuted)
        }
    }
}

/** Pulsing while bytes are moving: not ended, not paused, no transient problem. */
private val ActiveInstall.working: Boolean
    get() = !isTerminal && status != InstallState.STATUS_PAUSED && error == null

/**
 * The downloads entry every page shows at the right end of its header (the same place on every
 * screen, so a download is always one press away), while something needs the player: running,
 * paused or failed (a finished install is told by its toast). It names the game that leads the
 * queue with a ring for its progress, never a bare count, and opens the shell's one downloads
 * sheet. It collects the installs itself, so live progress recomposes this pill, never the page.
 */
@Composable
fun DownloadsEntry(modifier: Modifier = Modifier) {
    val graph = LocalAppGraph.current
    val installs by graph.plugins.installs.collectAsStateWithLifecycle()
    val shown = installs.filter { !it.isTerminal || it.status == InstallState.STATUS_FAILED }
    if (shown.isEmpty()) return
    val lead = shown.firstOrNull { it.working } ?: shown.firstOrNull { !it.isTerminal } ?: shown.first()
    val colors = Amphora.colors
    val shape = MaterialTheme.shapes.small
    val tone = statusTone(lead)
    val ink = if (tone == Tone.Neutral) colors.textMuted else colors.of(tone)
    val phase = lead.phase()
    val meta = when {
        lead.status == InstallState.STATUS_FAILED -> stringResource(R.string.downloads_pill_failed)
        phase == InstallPhase.Finalizing || phase == InstallPhase.Verifying ->
            stringResource(R.string.install_step_check)
        lead.status == InstallState.STATUS_RUNNING -> lead.fraction?.let { "${(it * 100).toInt()}%" }
        else -> stringResource(statusLabel(lead.status))
    }
    Row(
        modifier
            // One header band: the same 36dp as the search pill, `IconAction` and compact buttons.
            .height(36.dp)
            .clip(shape)
            .background(colors.surfaceRaised)
            .border(1.dp, colors.hairlineStrong, shape)
            .focusableClick(shape, onClickLabel = stringResource(R.string.downloads_sheet_title)) {
                graph.openDownloads()
            }
            .padding(start = 6.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(26.dp), contentAlignment = Alignment.Center) {
            val fraction = lead.fraction?.takeIf { lead.status == InstallState.STATUS_RUNNING }
            Canvas(Modifier.size(26.dp)) {
                val stroke = 2.5.dp.toPx()
                val inset = stroke / 2
                val arcSize = Size(size.width - stroke, size.height - stroke)
                drawArc(colors.hairlineStrong, 0f, 360f, false, Offset(inset, inset), arcSize, style = Stroke(stroke))
                if (fraction != null) {
                    drawArc(
                        ink,
                        -90f,
                        360f * fraction,
                        false,
                        Offset(inset, inset),
                        arcSize,
                        style = Stroke(stroke, cap = StrokeCap.Round),
                    )
                }
            }
            Icon(
                when {
                    lead.status == InstallState.STATUS_FAILED -> Icons.Outlined.ErrorOutline
                    lead.status == InstallState.STATUS_PAUSED -> Icons.Outlined.Pause
                    else -> Icons.Outlined.Download
                },
                contentDescription = null,
                tint = ink,
                modifier = Modifier.size(14.dp),
            )
        }
        Text(
            graph.installTitle(lead),
            style = MaterialTheme.typography.labelLarge,
            color = colors.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 168.dp),
        )
        if (meta != null) {
            Text(meta, style = Amphora.type.monoSmall.copy(fontWeight = FontWeight.Medium), color = ink, maxLines = 1)
        }
        if (shown.size > 1) {
            Text(
                "+${shown.size - 1}",
                style = Amphora.type.monoSmall,
                color = colors.textMuted,
                maxLines = 1,
            )
        }
    }
}

/**
 * The shell's one downloads sheet, opened by any page's [DownloadsEntry]: Steam-style throughput
 * chart (network and disk), free space, and every install with its cover, phase and controls.
 */
@Composable
fun GlobalDownloadsSheet(onOpenGame: (String) -> Unit) {
    val graph = LocalAppGraph.current
    val open by graph.downloadsOpen.collectAsStateWithLifecycle()
    val installs by graph.plugins.installs.collectAsStateWithLifecycle()
    val plugins by graph.plugins.plugins.collectAsStateWithLifecycle()
    DownloadsSideSheet(
        visible = open,
        installs = installs,
        titleOf = graph::installTitle,
        sourceOf = { install ->
            plugins.firstOrNull { it.pluginId == install.pluginId }?.displayName?.ifBlank { null } ?: install.pluginId
        },
        onControl = { install, action -> graph.controlInstall(install, action) },
        onRetry = { install -> graph.retryInstall(install) },
        onOpenGame = onOpenGame,
        onDismiss = graph::closeDownloads,
        width = if (Amphora.compact) null else 460.dp,
        onClearFinished = { graph.clearFinishedInstalls() },
    )
}

/** The store cover of an install's game: memory and disk first, then the plugin, once per game. */
@Composable
private fun rememberInstallCover(install: ActiveInstall): ImageBitmap? {
    val graph = LocalAppGraph.current
    val cache = graph.pluginArtwork
    return produceState(cache.peek(install.pluginId, install.sourceGameId), install.pluginId, install.sourceGameId) {
        if (value == null) {
            value = cache.getOrLoad(install.pluginId, install.sourceGameId) {
                graph.fetchStoreCover(install.pluginId, install.sourceGameId)
            }
        }
    }.value
}

private suspend fun AppGraph.fetchStoreCover(pluginId: String, sourceGameId: String): ByteArray? = try {
    plugins.connect(pluginId)?.fetchArtworkBytes(sourceGameId, ArtworkKind.COVER)
} catch (e: CancellationException) {
    throw e
} catch (_: PluginException) {
    null
} catch (_: IOException) {
    null
}

/**
 * Steam-style Downloads side sheet with live throughput chart, peak/current readouts, and per-task
 * controls. Renders as an overlay via [AmphoraSideSheet] so expanding never shifts the underlying
 * page. The throughput telemetry is collected only while the sheet's content is composed.
 */
@Composable
private fun DownloadsSideSheet(
    visible: Boolean,
    installs: List<ActiveInstall>,
    titleOf: (ActiveInstall) -> String,
    sourceOf: (ActiveInstall) -> String,
    onControl: (ActiveInstall, Int) -> Unit,
    onRetry: (ActiveInstall) -> Unit,
    onOpenGame: (String) -> Unit,
    onDismiss: () -> Unit,
    width: Dp? = 440.dp,
    onClearFinished: (() -> Unit)? = null,
) {
    LaunchedEffect(installs.isEmpty(), visible) {
        if (visible && installs.isEmpty()) onDismiss()
    }
    AmphoraSideSheet(visible = visible && installs.isNotEmpty(), onDismiss = onDismiss, width = width) {
        val colors = Amphora.colors
        val telemetry by LocalAppGraph.current.downloadTelemetry.collectAsStateWithLifecycle()
        val activeList = installs.filter { !it.isTerminal }
        val finishedList = installs.filter { it.isTerminal }
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.downloads_sheet_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.text,
                )
                if (telemetry.activeCount > 0) {
                    Text(
                        pluralStringResource(
                            R.plurals.catalog_installs_active,
                            telemetry.activeCount,
                            telemetry.activeCount,
                        ),
                        style = Amphora.type.monoSmall,
                        color = colors.accent,
                    )
                }
            }
            if (finishedList.isNotEmpty() && onClearFinished != null) {
                AmphoraButton(
                    stringResource(R.string.downloads_clear_finished),
                    onClearFinished,
                    kind = ButtonKind.Ghost,
                    size = ButtonSize.Compact,
                )
            }
            IconAction(Icons.Outlined.Close, stringResource(R.string.btn_close), onClick = onDismiss)
        }

        Spacer(Modifier.height(12.dp))
        Hairline()
        Spacer(Modifier.height(12.dp))

        if (telemetry.activeCount > 0 || telemetry.samplesBps.any { it > 0L }) {
            DownloadSpeedGraph(telemetry)
            Spacer(Modifier.height(14.dp))
        }

        val listScroll = rememberScrollState()
        Column(
            Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScrollEdgeFade(listScroll)
                .verticalScroll(listScroll)
                .padding(bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            listOf(
                R.string.downloads_section_active to activeList,
                R.string.downloads_section_finished to finishedList,
            ).forEach { (label, list) ->
                if (list.isEmpty()) return@forEach
                SectionHeader(stringResource(label), tag = "${list.size}")
                Panel(Modifier.fillMaxWidth(), contentPadding = PaddingValues(4.dp)) {
                    list.forEachIndexed { idx, install ->
                        if (idx > 0) Hairline()
                        InstallRow(
                            install = install,
                            title = titleOf(install),
                            source = sourceOf(install),
                            onControl = { onControl(install, it) },
                            onRetry = { onRetry(install) },
                            onOpenGame = {
                                onDismiss()
                                onOpenGame(it)
                            },
                            showCover = true,
                            cover = rememberInstallCover(install),
                        )
                    }
                }
            }
        }
    }
}

/**
 * Steam-style live throughput chart: network (accent bars and line) and disk writes (dashed info
 * line) over the last 60 samples, with current, peak, disk, free space and total progress.
 */
@Composable
private fun DownloadSpeedGraph(telemetry: DownloadTelemetry) {
    val colors = Amphora.colors
    val shape = MaterialTheme.shapes.medium
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surfaceSunken)
            .border(1.dp, colors.hairline, shape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(20.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Readout(
                stringResource(R.string.downloads_readout_current),
                if (telemetry.currentBps > 0L) Formats.rate(telemetry.currentBps) else "0 B/s",
                tone = if (telemetry.currentBps > 0L) Tone.Accent else Tone.Neutral,
            )
            Readout(
                stringResource(R.string.downloads_readout_peak),
                if (telemetry.peakBps > 0L) Formats.rate(telemetry.peakBps) else "—",
            )
            Readout(
                stringResource(R.string.downloads_readout_disk),
                if (telemetry.diskBps > 0L) Formats.rate(telemetry.diskBps) else "0 B/s",
                tone = if (telemetry.diskBps > 0L) Tone.Info else Tone.Neutral,
            )
            if (telemetry.freeBytes >= 0L) {
                Readout(
                    stringResource(R.string.downloads_readout_free),
                    Formats.bytes(telemetry.freeBytes),
                    tone = if (telemetry.freeBytes < telemetry.bytesTotal - telemetry.bytesDone) Tone.Danger else null,
                )
            }
            if (telemetry.bytesTotal > 0L) {
                Readout(
                    stringResource(R.string.downloads_readout_total),
                    "${Formats.bytes(telemetry.bytesDone)} / ${Formats.bytes(telemetry.bytesTotal)}",
                )
            }
        }

        val samples = telemetry.samplesBps
        val disk = telemetry.diskSamplesBps
        val maxScale = maxOf(samples.maxOrNull() ?: 0L, disk.maxOrNull() ?: 0L, telemetry.peakBps, 1L)
        val finished = telemetry.bytesTotal > 0L && telemetry.bytesDone >= telemetry.bytesTotal
        val tone = when {
            telemetry.currentBps > 0L -> Tone.Accent
            samples.isNotEmpty() && finished -> Tone.Ok
            else -> Tone.Neutral
        }
        val ink = if (tone == Tone.Neutral) colors.textMuted else colors.of(tone)
        val diskInk = colors.info
        Canvas(Modifier.fillMaxWidth().height(84.dp)) {
            val w = size.width
            val h = size.height
            // Subtle horizontal reference grid lines (25% / 50% / 75%).
            for (step in 1..3) {
                val y = h * (step / 4f)
                drawLine(
                    color = colors.hairline,
                    start = Offset(0f, y),
                    end = Offset(w, y),
                    strokeWidth = 1f,
                )
            }
            if (samples.isEmpty()) return@Canvas

            val slots = 60
            val barGap = 2.dp.toPx()
            val slotW = w / slots
            val barW = (slotW - barGap).coerceAtLeast(1.5f)
            fun x(i: Int, count: Int) = ((slots - count).coerceAtLeast(0) + i) * slotW + barW * 0.5f
            fun y(value: Long) = h - (value.toFloat() / maxScale.toFloat()).coerceIn(0f, 1f) * (h - 6f)
            val linePath = Path()
            val fillPath = Path()
            for (i in samples.indices) {
                val yTop = y(samples[i])
                val barH = (h - yTop).coerceAtLeast(if (samples[i] > 0L) 2f else 0f)
                if (barH > 0f) {
                    drawRoundRect(
                        color = ink.copy(alpha = 0.24f),
                        topLeft = Offset(x(i, samples.size) - barW * 0.5f, h - barH),
                        size = Size(barW, barH),
                        cornerRadius = CornerRadius(1.5f, 1.5f),
                    )
                }
                if (i == 0) {
                    linePath.moveTo(x(i, samples.size), yTop)
                    fillPath.moveTo(x(i, samples.size), h)
                }
                linePath.lineTo(x(i, samples.size), yTop)
                fillPath.lineTo(x(i, samples.size), yTop)
            }
            fillPath.lineTo(x(samples.lastIndex, samples.size), h)
            fillPath.close()
            drawPath(
                path = fillPath,
                brush = Brush.verticalGradient(colors = listOf(ink.copy(alpha = 0.22f), Color.Transparent)),
            )
            drawPath(
                path = linePath,
                color = ink,
                style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
            if (disk.any { it > 0L }) {
                val diskPath = Path()
                disk.forEachIndexed { i, value ->
                    if (i ==
                        0
                    ) {
                        diskPath.moveTo(x(i, disk.size), y(value))
                    } else {
                        diskPath.lineTo(x(i, disk.size), y(value))
                    }
                }
                drawPath(
                    path = diskPath,
                    color = diskInk,
                    style = Stroke(
                        width = 1.5.dp.toPx(),
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx())),
                    ),
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            LegendKey(ink, dashed = false, label = stringResource(R.string.downloads_legend_network))
            LegendKey(diskInk, dashed = true, label = stringResource(R.string.downloads_legend_disk))
        }
    }
}

@Composable
private fun LegendKey(color: Color, dashed: Boolean, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Canvas(Modifier.width(16.dp).height(2.dp)) {
            drawLine(
                color,
                Offset(0f, size.height / 2),
                Offset(size.width, size.height / 2),
                strokeWidth = size.height,
                pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())) else null,
            )
        }
        Text(label, style = MaterialTheme.typography.labelSmall, color = Amphora.colors.textMuted)
    }
}

/** The trust badge of a discovered plugin. */
@Composable
fun TrustPill(trust: TrustStatus) {
    when (trust) {
        TrustStatus.Enabled -> StatusPill(stringResource(R.string.pill_enabled), Tone.Ok)
        TrustStatus.Available -> StatusPill(stringResource(R.string.pill_available), Tone.Neutral)
        TrustStatus.SignatureChanged -> StatusPill(stringResource(R.string.pill_signature_changed), Tone.Danger)
        is TrustStatus.Conflict -> StatusPill(stringResource(R.string.pill_conflict), Tone.Warn)
        is TrustStatus.Unsupported -> StatusPill(stringResource(R.string.pill_unsupported), Tone.Warn)
        is TrustStatus.Invalid -> StatusPill(stringResource(R.string.pill_invalid), Tone.Danger)
    }
}

/** Why a plugin cannot be enabled as is; null when nothing needs saying. */
@Composable
fun trustDetail(trust: TrustStatus): String? = when (trust) {
    TrustStatus.Enabled, TrustStatus.Available -> null
    TrustStatus.SignatureChanged -> stringResource(R.string.plugins_trust_signature_changed)
    is TrustStatus.Conflict -> stringResource(R.string.plugins_trust_conflict, trust.otherPackage)
    is TrustStatus.Unsupported -> stringResource(R.string.plugins_trust_unsupported, trust.apiVersion)
    is TrustStatus.Invalid -> stringResource(R.string.plugins_trust_invalid, trust.reason)
}
