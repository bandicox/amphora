package build.amphora.plugins

import android.content.ContentResolver
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import build.amphora.AppGraph
import build.amphora.Message
import build.amphora.R
import build.amphora.plugin.InstallAction
import build.amphora.plugin.PluginException
import build.amphora.plugin.host.ActiveInstall
import build.amphora.plugin.host.DiscoveredPlugin
import build.amphora.plugin.host.ManagedGameRecord
import build.amphora.plugin.host.WasmPluginBundleInfo
import build.amphora.sdk.library.Game
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Verified `.apkg` Wasm bundle awaiting user confirmation on the trust dialog. */
class PendingWasmBundle(val bytes: ByteArray, val info: WasmPluginBundleInfo)

data class PluginsUi(
    val plugins: List<DiscoveredPlugin> = emptyList(),
    /** Plugin-installed games keyed by `Game.id`. */
    val managed: Map<String, ManagedGameRecord> = emptyMap(),
    val games: List<Game> = emptyList(),
    /** True until the first discovery of this screen finished. */
    val refreshing: Boolean = true,
) {
    fun managedBy(plugin: DiscoveredPlugin): Int = managed.values.count { it.pluginId == plugin.pluginId }

    fun pluginName(pluginId: String): String = plugins.firstOrNull { it.pluginId == pluginId }?.displayName ?: pluginId
}

class PluginsViewModel(private val graph: AppGraph) : ViewModel() {
    private val host = graph.plugins
    private val refreshing = MutableStateFlow(true)
    private val _pendingBundle = MutableStateFlow<PendingWasmBundle?>(null)
    val pendingBundle: StateFlow<PendingWasmBundle?> = _pendingBundle.asStateFlow()

    val ui: StateFlow<PluginsUi> =
        combine(host.plugins, host.managedGames, graph.sdk.library.games, refreshing) { plugins, managed, games, busy ->
            PluginsUi(plugins, managed, games.orEmpty(), busy)
        }.stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            PluginsUi(host.plugins.value, host.managedGames.value),
        )

    /** On entry and resume: plugins may have been installed, updated or removed meanwhile. */
    fun refresh() {
        viewModelScope.launch {
            refreshing.value = true
            try {
                host.refresh()
                host.reconnectPendingInstalls()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                graph.showPluginError(e)
            } finally {
                refreshing.value = false
            }
        }
    }

    /** Pins [certSha256] after the user compared it on the trust dialog. */
    fun enable(plugin: DiscoveredPlugin, certSha256: String) = graph.pluginAction(
        graph.string(R.string.msg_plugin_enabled, plugin.displayName),
    ) { host.enable(plugin.packageName, certSha256, plugin.pluginId) }

    fun disable(plugin: DiscoveredPlugin, removeInstalledFiles: Boolean) = graph.pluginAction(
        graph.string(
            when {
                plugin.isWasm && removeInstalledFiles -> R.string.msg_plugin_removed_games
                plugin.isWasm -> R.string.msg_plugin_removed
                removeInstalledFiles -> R.string.msg_plugin_disabled_removed
                else -> R.string.msg_plugin_disabled
            },
            plugin.displayName,
        ),
    ) { host.disable(plugin.packageName, removeInstalledFiles, plugin.pluginId) }

    /** Reads a user-selected `.apkg` bundle (bounded to 8 MiB) and verifies its signature before prompting trust. */
    fun inspectBundleUri(contentResolver: ContentResolver, uri: Uri) {
        viewModelScope.launch {
            try {
                val bytes =
                    withContext(Dispatchers.IO) {
                        contentResolver.openInputStream(uri)?.use { input ->
                            val out = ByteArrayOutputStream()
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                if (out.size() + n > MAX_BUNDLE_BYTES) {
                                    throw IOException(graph.string(R.string.plugins_bundle_too_large))
                                }
                                out.write(buf, 0, n)
                            }
                            out.toByteArray()
                        } ?: throw IOException("Cannot read selected file")
                    }
                val info = host.inspectWasmBundle(bytes)
                _pendingBundle.value = PendingWasmBundle(bytes, info)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                graph.showPluginError(e)
            }
        }
    }

    /** Confirms trust for [pendingBundle] and installs it pinned to its verified Ed25519 key. */
    fun confirmInstallBundle() {
        val pending = _pendingBundle.value ?: return
        _pendingBundle.value = null
        graph.pluginAction(graph.string(R.string.msg_plugin_installed, pending.info.displayName)) {
            host.installWasmBundle(pending.bytes, pending.info.publisherPublicKeyHex)
        }
    }

    fun dismissPendingBundle() {
        _pendingBundle.value = null
    }

    private companion object {
        const val MAX_BUNDLE_BYTES = 8 * 1024 * 1024
    }
}

/**
 * Runs a plugin-host call in the app scope (leaving the screen must not stop an enable or an
 * uninstall halfway) and reports how it ended.
 */
internal fun AppGraph.pluginAction(done: String?, block: suspend () -> Unit) {
    scope.launch {
        try {
            block()
            if (done != null) messages.show(done, Message.Tone.Ok)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            showPluginError(e)
        }
    }
}

/** A failed plugin call as a message: the plugin's own localized text when it sent one. */
internal fun AppGraph.showPluginError(e: Exception) {
    messages.show(string(R.string.msg_action_failed, pluginErrorText(e)), Message.Tone.Error)
}

internal fun pluginErrorText(e: Exception): String =
    (e as? PluginException)?.error?.userMessage?.takeIf { it.isNotBlank() }
        ?: e.message
        ?: e.javaClass.simpleName

/** Pause, resume, cancel, or (for an ended install) dismiss, which tells the plugin to forget it. */
internal fun AppGraph.controlInstall(install: ActiveInstall, action: Int) = pluginAction(
    if (action == InstallAction.CANCEL) string(R.string.msg_install_cancelled) else null,
) { plugins.controlInstall(install.installId, action) }

/** Starts [install] again as it was asked for: same variant, repair or install, title and listing. */
internal fun AppGraph.retryInstall(install: ActiveInstall) = pluginAction(null) {
    plugins.install(
        install.pluginId,
        install.sourceGameId,
        install.variantId,
        verify = install.verify,
        title = install.title,
        sourceGame = install.sourceGame,
    )
}

/** Dismisses every ended install (done, failed, cancelled) at once, as each row's Dismiss would. */
internal fun AppGraph.clearFinishedInstalls() = pluginAction(null) {
    plugins.installs.value.filter {
        it.isTerminal
    }.forEach { plugins.controlInstall(it.installId, InstallAction.FORGET) }
}
