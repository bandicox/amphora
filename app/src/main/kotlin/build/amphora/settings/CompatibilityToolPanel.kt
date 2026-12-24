package build.amphora.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import build.amphora.LocalAppGraph
import build.amphora.Message
import build.amphora.sdk.library.Game
import build.amphora.sdk.session.SessionState
import build.amphora.ui.components.AmphoraButton
import build.amphora.ui.components.ButtonKind
import build.amphora.ui.components.ButtonSize
import build.amphora.ui.components.Panel
import build.amphora.ui.components.SectionHeader
import build.amphora.ui.theme.Amphora
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Steam-style per-game selector for complete Amphora-compatible Proton/Wine runtime builds. */
@Composable
internal fun CompatibilityToolPanel(game: Game) {
    val graph = LocalAppGraph.current
    val manager = graph.compatibilityTools
    val tools by manager.tools.collectAsStateWithLifecycle()
    val selections by manager.selections.collectAsStateWithLifecycle()
    val session by graph.sdk.sessions.state.collectAsStateWithLifecycle()
    val selectedId = selections[game.id]
    val canMutate = session is SessionState.Idle
    val scope = rememberCoroutineScope()
    LaunchedEffect(manager) { withContext(Dispatchers.IO) { manager.refresh() } }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                try {
                    val imported = manager.importTool(uri)
                    check(manager.selectForGame(game.id, imported.id)) {
                        "Could not save this game's compatibility tool selection"
                    }
                    graph.messages.show(
                        "Imported " + imported.name + " (" + imported.version + ") and selected it for this game.",
                        Message.Tone.Ok,
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    graph.messages.show(
                        "Compatibility tool import failed: " + (error.message ?: error.javaClass.simpleName),
                        Message.Tone.Error,
                    )
                }
            }
        }
    }

    Panel(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SectionHeader(title = "Compatibility Tools")
            Text(
                "Import a complete Amphora Android ARM64/Bionic runtime as .tar.xz or .txz. Both extensions use the same XZ-compressed tar format and must contain a root amphora-runtime.json manifest. GameNative/Winlator .wcp packages use profile.json and a different layout, so they are detected and rejected with an explanation rather than being installed as an incomplete runtime. Standard desktop Steam Proton/Proton-GE builds are not directly compatible with Android.",
                style = MaterialTheme.typography.bodySmall,
                color = Amphora.colors.textMuted,
            )
            AmphoraButton(
                text = "Import compatibility tool (.tar.xz / .txz)",
                onClick = {
                    picker.launch(arrayOf("application/x-xz", "application/octet-stream", "*/*"))
                },
                size = ButtonSize.Compact,
                kind = ButtonKind.Primary,
                enabled = canMutate,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Built-in Amphora", style = MaterialTheme.typography.bodyMedium, color = Amphora.colors.text)
                    Text(
                        "Use the runtime bundled or installed by Amphora.",
                        style = MaterialTheme.typography.labelSmall,
                        color = Amphora.colors.textMuted,
                    )
                }
                AmphoraButton(
                    text = if (selectedId == null) "Selected" else "Use",
                    onClick = { manager.selectForGame(game.id, null) },
                    enabled = canMutate && selectedId != null,
                    size = ButtonSize.Compact,
                    kind = if (selectedId == null) ButtonKind.Primary else ButtonKind.Secondary,
                )
            }

            if (tools.isEmpty()) {
                Text(
                    "No additional compatibility tools imported.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Amphora.colors.textMuted,
                )
            } else {
                tools.forEach { tool ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(tool.name, style = MaterialTheme.typography.bodyMedium, color = Amphora.colors.text)
                            Text(
                                tool.version + " · " + tool.abi + " · min Android " + tool.minSdk,
                                style = MaterialTheme.typography.labelSmall,
                                color = Amphora.colors.textMuted,
                            )
                            Text(
                                "SHA-256 " + tool.sha256.take(12) + "…",
                                style = MaterialTheme.typography.labelSmall,
                                color = Amphora.colors.textMuted,
                            )
                        }
                        AmphoraButton(
                            text = if (selectedId == tool.id) "Selected" else "Use",
                            onClick = { manager.selectForGame(game.id, tool.id) },
                            enabled = canMutate && selectedId != tool.id,
                            size = ButtonSize.Compact,
                            kind = if (selectedId == tool.id) ButtonKind.Primary else ButtonKind.Secondary,
                        )
                        AmphoraButton(
                            text = "Remove",
                            onClick = {
                                scope.launch {
                                    val removed = manager.removeTool(tool.id)
                                    graph.messages.show(
                                        if (removed) {
                                            "Removed " + tool.name + "."
                                        } else {
                                            "Could not remove " + tool.name + "."
                                        },
                                        if (removed) Message.Tone.Ok else Message.Tone.Error,
                                    )
                                }
                            },
                            enabled = canMutate,
                            size = ButtonSize.Compact,
                            kind = ButtonKind.Danger,
                        )
                    }
                }
            }
            Text(
                "An imported tool replaces the complete runtime for the next launch of this game. Vulkan driver selection remains separate. SHA-256 identifies the archive but does not verify its publisher; import validation does not prove game compatibility or device performance.",
                style = MaterialTheme.typography.labelSmall,
                color = Amphora.colors.textMuted,
            )
        }
    }
}
