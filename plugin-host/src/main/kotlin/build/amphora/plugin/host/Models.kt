package build.amphora.plugin.host

import build.amphora.plugin.InstallState
import build.amphora.plugin.PluginError
import build.amphora.plugin.PluginInfo
import build.amphora.plugin.SourceGame
import build.amphora.sdk.session.LaunchExtras
import java.io.File
import kotlinx.serialization.Serializable

/** An installed package exposing a game-source plugin service, and whether the host trusts it. */
public data class DiscoveredPlugin(
    val packageName: String,
    /** Class name of the bound service; bound with an explicit component. */
    val serviceName: String,
    /** Reverse-domain id from the `plugin_id` meta-data; empty when missing ([TrustStatus.Invalid]). */
    val pluginId: String,
    val displayName: String,
    val homepage: String?,
    val apiVersion: Int,
    /** Linux UID of the plugin package: the only caller its file brokers and callbacks accept. */
    val uid: Int,
    /** Lowercase hex SHA-256 of each current APK signing certificate, shown on the enable screen. */
    val certSha256: List<String>,
    /** The certificate pinned when the user enabled the plugin, or null. */
    val pinnedCertSha256: String?,
    val trust: TrustStatus,
    /** True when backed by a sandboxed WebAssembly plugin bundle instead of an AIDL APK. */
    val isWasm: Boolean = false,
    /** Semantic version reported by the plugin manifest (Wasm bundles). */
    val version: String? = null,
    /** Short description declared in the signed plugin manifest (Wasm bundles). */
    val summary: String? = null,
    /** Network domains authorized in the signed plugin manifest (Wasm bundles). */
    val allowedDomains: List<String> = emptyList(),
    /** Exact domains authorized to receive host-injected vault secrets (Wasm bundles). */
    val secretDomains: List<String> = emptyList(),
    /** True when the manifest permits raw secret reads inside Wasm memory. */
    val allowSecretRead: Boolean = false,
) {
    /** Stable key distinguishing multiple plugin services declared inside the same APK. */
    public val key: String get() = "$packageName/$serviceName"
}

/** Cryptographically verified metadata of a `.apkg` Wasm plugin bundle prior to user trust approval. */
public data class WasmPluginBundleInfo(
    val pluginId: String,
    val version: String,
    val displayName: String,
    val summary: String,
    val homepage: String?,
    val publisherKeyId: String,
    val publisherPublicKeyHex: String,
    val wasmSha256: String,
    val wasmSizeBytes: Long,
    val allowedDomains: List<String>,
    val secretDomains: List<String>,
    val capabilities: List<String>,
    val allowSecretRead: Boolean,
)

/** Why a [DiscoveredPlugin] can or cannot be used. Only [Enabled] plugins are ever bound. */
public sealed interface TrustStatus {
    /** Valid but not enabled: the user has not confirmed its package and certificate yet. */
    public data object Available : TrustStatus

    /** Enabled, and its signing certificate still matches the pin. */
    public data object Enabled : TrustStatus

    /** The signing certificate no longer matches the pin: disabled until the user enables it again. */
    public data object SignatureChanged : TrustStatus

    /**
     * [otherPackage] declares the same `plugin_id`. An enabled claimant keeps working and the others
     * are ignored; while none is enabled, none can be until the duplicates are uninstalled.
     */
    public data class Conflict(val otherPackage: String) : TrustStatus

    /** Declares an `api_version` this host does not speak. */
    public data class Unsupported(val apiVersion: Int) : TrustStatus

    /** Malformed declaration; [reason] is an English diagnostic. */
    public data class Invalid(val reason: String) : TrustStatus
}

/** The latest handshake of a [PluginSession]. */
public data class HandshakeResult(
    /** What the plugin reported; `setupIntent` is null when it was rejected. */
    val info: PluginInfo,
    /** The plugin offered a `setupIntent` created by another app; it was dropped (anti-phishing). */
    val setupIntentRejected: Boolean = false,
) {
    /** Whether the plugin needs the user to finish setup (`STATE_NEEDS_SETUP`). */
    public val needsSetup: Boolean get() = info.state == PluginInfo.STATE_NEEDS_SETUP
}

/** An install the host started or re-attached, with the latest progress the plugin reported. */
public data class ActiveInstall(
    val installId: String,
    val pluginId: String,
    val sourceGameId: String,
    val variantId: String,
    /** Host-owned directory the plugin writes into through its file broker. */
    val gameDir: File,
    /** An `InstallState.STATUS_*` value. */
    val status: Int = InstallState.STATUS_QUEUED,
    val bytesDone: Long = 0,
    val bytesTotal: Long = 0,
    val filesDone: Int = 0,
    val filesTotal: Int = 0,
    val speedBps: Long = 0,
    val etaSeconds: Int = -1,
    /** Why it failed, or a transient problem (plugin unreachable) while it is still pending. */
    val error: PluginError? = null,
    /** `Game.id` in the SDK library once [status] is `STATUS_DONE`. */
    val gameId: String? = null,
    /** Store-provided display title when supplied to [PluginHost.install]. */
    val title: String? = null,
    /** A repair (`verify`) rather than an install or update, as requested of [PluginHost.install]. */
    val verify: Boolean = false,
    /**
     * The store listing this install was started with, so a retry keeps its compatibility
     * metadata; null for installs re-attached after a host restart.
     */
    val sourceGame: SourceGame? = null,
) {
    /** Done, failed or cancelled: the plugin will report nothing more. */
    public val isTerminal: Boolean get() = status in InstallState.STATUS_DONE..InstallState.STATUS_CANCELLED
}

/** One validated official launch option reported by a game-source plugin (e.g. DX11 vs Vulkan). */
@Serializable
public data class StoredLaunchTarget(
    val exeRelPath: String,
    val workingDirRel: String? = null,
    val args: List<String> = emptyList(),
    val label: String = "",
    val primary: Boolean = false,
)

/** Where a plugin-installed `Game` came from; persisted in `plugin-host/games.json` keyed by `Game.id`. */
@Serializable
public data class ManagedGameRecord(
    val pluginId: String,
    val sourceGameId: String,
    val variantId: String,
    /** Build the directory holds; sent back as `installedToken` for differential updates. */
    val buildToken: String,
    /** Last install id, used for `FORGET` on uninstall. */
    val installId: String,
    /** Absolute path of the host-owned game directory (the game's `D:` root). */
    val gameDir: String,
    /** All validated launch options reported at install time (append-only for older `games.json`). */
    val launchTargets: List<StoredLaunchTarget> = emptyList(),
    /** Index into [launchTargets] currently selected by the user. */
    val selectedLaunchIndex: Int = 0,
    /** Optional ARM64 / mobile compatibility tier (`CompatTier.*`, 0 = unknown). */
    val compatTier: Int = 0,
    /** Optional short compatibility note reported by the source. */
    val compatNote: String? = null,
    /** Optional controller support level (`ControllerSupport.*`, 0 = unknown). */
    val controllerSupport: Int = 0,
    /** True when the source recommends direct/absolute pointer touch input. */
    val preferDirectTouch: Boolean = false,
    /** Whether pre-launch / post-exit cloud save sync runs automatically when supported. */
    val cloudAutoSync: Boolean = true,
    /** Epoch ms of the last successful cloud sync (0 when never synced). */
    val lastCloudSyncMs: Long = 0L,
    /** Last `SyncStatus.*` recorded for this game (-1 when never synced). */
    val lastCloudSyncStatus: Int = -1,
    /** True when local changes are waiting to be uploaded on the next online sync. */
    val cloudPendingUpload: Boolean = false,
    /**
     * The store's title the library entry was last named after, so a later store title (another
     * locale, a fixed listing) renames it only while the player has not renamed it themselves.
     */
    val storeTitle: String? = null,
) {
    /** Currently active launch option, or null when the install predates multi-target storage. */
    public val selectedLaunchTarget: StoredLaunchTarget?
        get() =
            launchTargets.getOrNull(selectedLaunchIndex)
                ?: launchTargets.firstOrNull { it.primary }
                ?: launchTargets.firstOrNull()
}

/** Per-launch overrides produced by [PluginHost.prepareLaunch], plus its cleanup handle. */
public data class PreparedPluginLaunch(
    val sessionId: String,
    val pluginId: String,
    val sourceGameId: String,
    val extras: LaunchExtras,
    internal val sessionDir: File,
)

/** Live progress sample forwarded during [PluginHost.syncGameSaves]. */
public data class CloudSyncProgress(
    /** `SyncPhase.*` value. */
    val phase: Int,
    val doneFiles: Int,
    val totalFiles: Int,
    val doneBytes: Long,
    val totalBytes: Long,
    val currentFile: String? = null,
)

/** Summary of local or cloud saves returned when [CloudSyncOutcome.isConflict] is true. */
public data class CloudSyncSideSummary(
    val fileCount: Int,
    val totalBytes: Long,
    val latestMtimeMs: Long,
    val deviceName: String? = null,
)

/** One sample differing save file returned on [build.amphora.plugin.SyncStatus.CONFLICT]. */
public data class CloudSyncConflictItem(
    val relPath: String,
    val localBytes: Long,
    val localMtimeMs: Long,
    val remoteBytes: Long,
    val remoteMtimeMs: Long,
)

/** Final result of one [PluginHost.syncGameSaves] invocation. */
public data class CloudSyncOutcome(
    /** `SyncStatus.*` value. */
    val status: Int,
    val downloadedFiles: Int = 0,
    val uploadedFiles: Int = 0,
    val deletedFiles: Int = 0,
    val bytesTransferred: Long = 0L,
    val syncedAtEpochMs: Long = 0L,
    val message: String? = null,
    val localSummary: CloudSyncSideSummary? = null,
    val remoteSummary: CloudSyncSideSummary? = null,
    val conflicts: List<CloudSyncConflictItem> = emptyList(),
    /** Non-null when the host backed up overwritten/deleted local saves before mutating them. */
    val backupDir: File? = null,
) {
    /** True when user conflict resolution (`KEEP_LOCAL` / `KEEP_REMOTE`) is required. */
    public val isConflict: Boolean get() = status == build.amphora.plugin.SyncStatus.CONFLICT

    /** True when the sync transferred data or confirmed local and remote match. */
    public val isOk: Boolean
        get() = status == build.amphora.plugin.SyncStatus.UP_TO_DATE || status == build.amphora.plugin.SyncStatus.SYNCED
}

/** Cooperative cancellation token passed to [PluginHost.syncGameSaves] (e.g. from a Skip button). */
public class CloudSyncCancelHandle {
    @Volatile
    private var cancelled: Boolean = false

    @Volatile
    private var onCancelAction: (() -> Unit)? = null

    /** True once [cancel] has been invoked. */
    public val isCancelled: Boolean get() = cancelled

    internal fun attach(action: () -> Unit) {
        onCancelAction = action
        if (cancelled) action()
    }

    internal fun detach() {
        onCancelAction = null
    }

    /** Signals the plugin to abort cooperatively and revokes its save broker immediately. */
    public fun cancel() {
        if (cancelled) return
        cancelled = true
        onCancelAction?.invoke()
    }
}
