package build.amphora.plugin.host

import android.annotation.SuppressLint
import android.content.Context
import android.os.ParcelFileDescriptor
import android.util.Log
import build.amphora.core.CancelToken
import build.amphora.core.PluginRuntimeException
import build.amphora.core.TransferObserver
import build.amphora.core.TransferPhase
import build.amphora.core.TransferProgress
import build.amphora.core.TransferSource
import build.amphora.core.WasmInstallRequest
import build.amphora.core.WasmLaunchPlan
import build.amphora.core.WasmLaunchPrepareRequest
import build.amphora.plugin.Capability
import build.amphora.plugin.CompatTier
import build.amphora.plugin.ControllerSupport
import build.amphora.plugin.HostInfo
import build.amphora.plugin.IGameSourcePlugin
import build.amphora.plugin.ISyncProgress
import build.amphora.plugin.InstallAction
import build.amphora.plugin.InstallRequest
import build.amphora.plugin.InstallResult
import build.amphora.plugin.InstallState
import build.amphora.plugin.LaunchPlan
import build.amphora.plugin.LaunchPrepareRequest
import build.amphora.plugin.LaunchRegEntry
import build.amphora.plugin.PluginContract
import build.amphora.plugin.PluginError
import build.amphora.plugin.PluginException
import build.amphora.plugin.PluginInfo
import build.amphora.plugin.SourceGame
import build.amphora.plugin.SyncDirection
import build.amphora.plugin.SyncRequest
import build.amphora.plugin.SyncResolution
import build.amphora.plugin.SyncResult
import build.amphora.plugin.SyncStatus
import build.amphora.plugin.host.internal.AndroidPluginConnector
import build.amphora.plugin.host.internal.AndroidPluginPackages
import build.amphora.plugin.host.internal.AndroidWasmDownloadServiceController
import build.amphora.plugin.host.internal.CloudConflictBackup
import build.amphora.plugin.host.internal.CloudSaveFileBroker
import build.amphora.plugin.host.internal.HostEnvironment
import build.amphora.plugin.host.internal.HostFileBroker
import build.amphora.plugin.host.internal.HostInstallCallback
import build.amphora.plugin.host.internal.InstallEvent
import build.amphora.plugin.host.internal.InstallRecord
import build.amphora.plugin.host.internal.LibraryPort
import build.amphora.plugin.host.internal.PluginConnector
import build.amphora.plugin.host.internal.PluginPackages
import build.amphora.plugin.host.internal.PluginStore
import build.amphora.plugin.host.internal.PluginTrust
import build.amphora.plugin.host.internal.RegistryEntry
import build.amphora.plugin.host.internal.SandboxPath
import build.amphora.plugin.host.internal.SdkLibraryPort
import build.amphora.plugin.host.internal.TAG
import build.amphora.plugin.host.internal.WasmBackedSession
import build.amphora.plugin.host.internal.WasmDownloadServiceController
import build.amphora.plugin.host.internal.WasmPluginBackend
import build.amphora.plugin.host.internal.deleteTree
import build.amphora.plugin.host.internal.exists
import build.amphora.plugin.host.internal.safeDirName
import build.amphora.plugin.host.internal.storageAllocatable
import build.amphora.plugin.pluginError
import build.amphora.sdk.AmphoraSdk
import build.amphora.sdk.library.AddResult
import build.amphora.sdk.library.Game
import build.amphora.sdk.session.LaunchExtras
import build.amphora.sdk.session.LaunchRegistryEntry
import build.amphora.sdk.session.RegistryHive
import build.amphora.sdk.session.SessionState
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Runs game-source plugins (17-PLUGIN-ARCHITECTURE) on top of [AmphoraSdk]: discovers plugin
 * packages, pins their signing certificates, binds and handshakes them, and orchestrates installs
 * into host-owned game directories that end up in `sdk.library`.
 *
 * The host holds the truth (17 §1): enabled plugins live in `plugin-host/registry.json`, unfinished
 * installs in `installs.json` and plugin-installed games in `games.json`, all under the SDK's data
 * directory. After a restart call [reconnectPendingInstalls] so no completion is lost.
 */
public class PluginHost internal constructor(
    private val packages: PluginPackages,
    private val connector: PluginConnector,
    private val library: LibraryPort,
    private val store: PluginStore,
    private val defaultGamesRoot: File,
    private val hostPackage: String,
    private val env: HostEnvironment,
    private val scope: CoroutineScope,
    private val io: CoroutineContext,
    private val runtimeRoot: File = File(defaultGamesRoot.parentFile ?: defaultGamesRoot, "plugin-host/runtime"),
    private val sessionsRoot: File = File(defaultGamesRoot.parentFile ?: defaultGamesRoot, "plugin-host/sessions"),
    private val userdataDir: suspend (String) -> File = { prefixId ->
        File(File(defaultGamesRoot.parentFile ?: defaultGamesRoot, "userdata"), prefixId)
    },
    private val isSessionRunning: () -> Boolean = { false },
    private val setExecutable: suspend (String, File, File) -> String?,
    private val wasmBackend: WasmPluginBackend? = null,
    private val downloadService: WasmDownloadServiceController = WasmDownloadServiceController.NoOp,
) {
    // Lock order: installLock(pluginId, sourceGameId), then attachLock(installId), then
    // syncLock(gameId), then connectLock(pluginId), then mutex. Binder calls never run under mutex.
    private val mutex = Mutex()
    private val connectLocks = ConcurrentHashMap<String, Mutex>()
    private val installLocks = ConcurrentHashMap<Pair<String, String>, Mutex>()
    private val attachLocks = ConcurrentHashMap<String, Mutex>()
    private val syncLocks = ConcurrentHashMap<String, Mutex>()
    private val prepareLocks = ConcurrentHashMap<String, Mutex>()
    private val syncSlots = Semaphore(CLOUD_SYNC_PERMITS)

    private fun connectLock(pluginId: String): Mutex = connectLocks.computeIfAbsent(pluginId) { Mutex() }

    private fun installLock(pluginId: String, sourceGameId: String): Mutex =
        installLocks.computeIfAbsent(pluginId to sourceGameId) { Mutex() }

    private fun attachLock(installId: String): Mutex = attachLocks.computeIfAbsent(installId) { Mutex() }

    private fun syncLock(gameId: String): Mutex = syncLocks.computeIfAbsent(gameId) { Mutex() }

    private fun prepareLock(pluginId: String): Mutex = prepareLocks.computeIfAbsent(pluginId) { Mutex() }

    @Volatile private var loaded = false

    @Volatile private var registry: List<RegistryEntry> = emptyList()
    private val pending = LinkedHashMap<String, InstallRecord>()
    private val tasks = HashMap<String, InstallTask>()
    private val wasmTasks = ConcurrentHashMap<String, WasmInstallTask>()
    private val sessions = ConcurrentHashMap<String, PluginSession>()
    private val dataPlanes = ConcurrentHashMap<String, Semaphore>()
    private val reconnectDeaths = ConcurrentHashMap<String, AtomicInteger>()

    private val _plugins = MutableStateFlow<List<DiscoveredPlugin>>(emptyList())
    private val _installs = MutableStateFlow<List<ActiveInstall>>(emptyList())
    private val _managedGames = MutableStateFlow<Map<String, ManagedGameRecord>>(emptyMap())

    /** Plugin packages found by the last [refresh], sorted by package name. */
    public val plugins: StateFlow<List<DiscoveredPlugin>> = _plugins.asStateFlow()

    /** Pending installs (restored from `installs.json`) and the ones that ended in this process. */
    public val installs: StateFlow<List<ActiveInstall>> = _installs.asStateFlow()

    /** Plugin-installed games keyed by `Game.id`. */
    public val managedGames: StateFlow<Map<String, ManagedGameRecord>> = _managedGames.asStateFlow()

    init {
        scope.launch { ensureLoaded() }
    }

    /** Re-queries installed plugins and re-verifies the certificate of every enabled one. */
    public suspend fun refresh() {
        ensureLoaded()
        val found = withContext(io) { packages.query() }
        val wasmFound = withContext(io) { wasmBackend?.listInstalled().orEmpty() }
        mutex.withLock {
            val evaluation = withContext(io) { PluginTrust.evaluate(found, registry, packages::hasSigningCertificate) }
            if (evaluation.registry != registry) {
                registry = evaluation.registry
                withContext(io) { store.writeRegistry(registry) }
            }
            val enabledAidlById =
                evaluation.plugins
                    .filter { it.trust == TrustStatus.Enabled }
                    .associateBy { it.pluginId }
            val resolvedWasm =
                wasmFound.map { wp ->
                    val aidlClaimant = enabledAidlById[wp.pluginId]
                    if (aidlClaimant != null) {
                        wp.copy(trust = TrustStatus.Conflict(aidlClaimant.packageName))
                    } else {
                        wp
                    }
                }
            _plugins.value = (evaluation.plugins + resolvedWasm).sortedBy { it.packageName }
        }
        val enabled = _plugins.value.filter { it.trust == TrustStatus.Enabled }.map { it.packageName to it.pluginId }
        val untrusted = { session: PluginSession ->
            (session.plugin.packageName to session.plugin.pluginId) !in enabled
        }
        sessions.values.filter(untrusted).forEach(::closeSession)
        // A plugin that lost trust (disabled, signature changed, uninstalled) keeps no file access;
        // its installs stay pending and resume through reconnectPendingInstalls once it is trusted again.
        val revoked = synchronized(tasks) { tasks.filterValues { untrusted(it.session) } }
        revoked.forEach { (installId, task) ->
            endTask(installId, task)
            updateInstall(installId) { it.copy(error = unavailable(task.session.plugin.pluginId)) }
        }
        val enabledWasmIds = _plugins.value.filter {
            it.isWasm && it.trust == TrustStatus.Enabled
        }.map { it.pluginId }.toSet()
        wasmTasks.values.filter { it.pluginId !in enabledWasmIds }.forEach { task ->
            task.paused = false
            task.cancel()
        }
    }

    /**
     * Cryptographically inspects a single-file `.apkg` WebAssembly plugin bundle without modifying
     * disk, returning its verified publisher Ed25519 key, allowed network domains, and permissions
     * for user trust confirmation.
     */
    public suspend fun inspectWasmBundle(bundleBytes: ByteArray): WasmPluginBundleInfo {
        val backend = requireNotNull(wasmBackend) { "Wasm plugin runtime is not configured" }
        return withContext(io) { backend.inspectBundle(bundleBytes) }
    }

    /**
     * Verifies and installs a single-file `.apkg` WebAssembly plugin bundle pinned to
     * [trustedPublicKeyHex], immediately enabling it in [plugins].
     */
    public suspend fun installWasmBundle(bundleBytes: ByteArray, trustedPublicKeyHex: String): DiscoveredPlugin {
        ensureLoaded()
        val backend = requireNotNull(wasmBackend) { "Wasm plugin runtime is not configured" }
        val installed = withContext(io) { backend.installBundle(bundleBytes, trustedPublicKeyHex) }
        sessions[installed.pluginId]?.let(::closeSession)
        refresh()
        return _plugins.value.firstOrNull { it.isWasm && it.pluginId == installed.pluginId } ?: installed
    }

    /**
     * Enables [packageName] (optionally scoped to a specific [pluginId] when one APK exposes multiple
     * game sources) after the user confirmed it, pinning [pinnedCertSha256] (hex, `:` allowed),
     * which must be one of its current signing certificates.
     *
     * @throws IllegalArgumentException when the plugin is not usable, ambiguous, or the cert mismatches.
     */
    public suspend fun enable(packageName: String, pinnedCertSha256: String, pluginId: String? = null) {
        val cert = PluginTrust.normalizeCert(pinnedCertSha256)
        refresh()
        val matches = _plugins.value.filter {
            it.packageName == packageName && (pluginId == null || it.pluginId == pluginId)
        }
        require(matches.isNotEmpty()) { "$packageName is not an installed plugin" }
        require(matches.size == 1) {
            "$packageName declares multiple plugin sources; pass pluginId to enable a specific source"
        }
        val plugin = matches.single()
        require(
            plugin.trust == TrustStatus.Available || plugin.trust == TrustStatus.Enabled ||
                plugin.trust == TrustStatus.SignatureChanged,
        ) { "$packageName cannot be enabled: ${plugin.trust}" }
        require(cert in plugin.certSha256 && signedBy(packageName, cert)) {
            "$packageName is not signed by certificate $cert"
        }
        mutex.withLock {
            val entry = RegistryEntry(
                packageName = packageName,
                pluginId = plugin.pluginId,
                certSha256 = cert,
                enabledAt = env.clock(),
                serviceName = plugin.serviceName,
            )
            registry = registry.filterNot {
                it.packageName == packageName &&
                    (it.pluginId == plugin.pluginId || it.serviceName == plugin.serviceName)
            } + entry
            withContext(io) { store.writeRegistry(registry) }
        }
        refresh()
    }

    /**
     * Disables [packageName] (or only [pluginId] when provided): removes it from `registry.json`
     * first so no concurrent bind/install can start, cancels its pending installs, unbinds it, and
     * removes its per-plugin `runtimeDir`. With [removeInstalledFiles] its games are uninstalled
     * as well (see [uninstallManagedGame]); otherwise they stay playable.
     */
    public suspend fun disable(packageName: String, removeInstalledFiles: Boolean = false, pluginId: String? = null) {
        ensureLoaded()
        val wasmTargetId =
            WasmPluginBackend.pluginIdFromWasmPackage(packageName)
                ?: pluginId?.takeIf { id -> _plugins.value.any { it.isWasm && it.pluginId == id } }
        if (wasmTargetId != null && wasmBackend != null) {
            disableWasmPlugin(wasmTargetId, removeInstalledFiles)
            return
        }
        val targetIds =
            mutex.withLock {
                val targets = registry.filter {
                    it.packageName == packageName && (pluginId == null || it.pluginId == pluginId)
                }
                if (targets.isEmpty()) return
                registry = registry.filterNot {
                    it.packageName == packageName && (pluginId == null || it.pluginId == pluginId)
                }
                withContext(io) { store.writeRegistry(registry) }
                targets.map { it.pluginId }.toSet()
            }
        val liveSessions = targetIds.mapNotNull { id -> sessions[id]?.takeIf { it.isAlive }?.let { id to it } }.toMap()
        val activeInstalls = _installs.value.filter { it.pluginId in targetIds && !it.isTerminal }
        for (active in activeInstalls) {
            val task = synchronized(tasks) { tasks[active.installId] }
            task?.broker?.revoke()
            val record = mutex.withLock { pending[active.installId] }
            if (record?.pendingStart != true) {
                liveSessions[active.pluginId]?.let { session ->
                    attempt { session.callWithWatchdog { it.controlInstall(active.installId, InstallAction.CANCEL) } }
                }
            }
            if (record != null) finish(record, task, InstallState.STATUS_CANCELLED, null)
        }
        if (removeInstalledFiles) {
            _managedGames.value.filterValues { it.pluginId in targetIds }.keys.forEach { uninstallManagedGame(it) }
        }
        liveSessions.values.forEach(::closeSession)
        withContext(io) {
            for (id in targetIds) {
                runCatching { deleteTree(File(runtimeRoot, safeDirName(id))) }
                    .onFailure { Log.w(TAG, "could not delete runtime dir for $id", it) }
            }
        }
        refresh()
    }

    /**
     * A live session with the enabled plugin [pluginId], binding and handshaking it when needed.
     * Every bind re-verifies the pinned certificate first; a mismatch disables the plugin
     * ([TrustStatus.SignatureChanged]). Returns null when the plugin is not enabled or cannot be bound.
     *
     * @throws PluginException when the handshake fails.
     */
    public suspend fun connect(pluginId: String): PluginSession? = connectLock(pluginId).withLock {
        sessions[pluginId]?.takeIf { it.isAlive }?.let { return@withLock it }
        refresh()
        val plugin =
            _plugins.value.firstOrNull { it.pluginId == pluginId && it.trust == TrustStatus.Enabled }
                ?: return@withLock null
        if (plugin.isWasm) {
            val backend = wasmBackend ?: return@withLock null
            val backed = withContext(io) { backend.openSession(plugin, env.locale()) }
            val session =
                PluginSession(
                    plugin = plugin,
                    handshake = backed.handshake(),
                    connection = null,
                    dataPlane = dataPlanes.getOrPut(pluginId) { Semaphore(DATA_PLANE_PERMITS) },
                    io = io,
                    handshaker = null,
                    onDead = ::onSessionDied,
                    handshakeTimeoutMs = env.handshakeTimeoutMs,
                    controlTimeoutMs = env.controlTimeoutMs,
                    wasmSession = backed,
                )
            sessions[pluginId] = session
            return@withLock session
        }
        val pin = plugin.pinnedCertSha256 ?: return@withLock null
        if (!signedBy(plugin.packageName, pin)) {
            markSignatureChanged(plugin.packageName)
            return@withLock null
        }
        val ref = AtomicReference<PluginSession>()
        val connection =
            connector.bind(plugin.packageName, plugin.serviceName) { ref.get()?.let(::onSessionDied) }
                ?: return@withLock null
        val session =
            PluginSession(
                plugin = plugin,
                handshake = HandshakeResult(PluginInfo()),
                connection = connection,
                dataPlane = dataPlanes.getOrPut(pluginId) { Semaphore(DATA_PLANE_PERMITS) },
                io = io,
                handshaker = handshaker(plugin),
                onDead = ::onSessionDied,
                handshakeTimeoutMs = env.handshakeTimeoutMs,
                controlTimeoutMs = env.controlTimeoutMs,
            )
        ref.set(session)
        try {
            session.handshake()
        } catch (e: Throwable) {
            session.close()
            throw e
        }
        sessions[pluginId] = session
        session
    }

    /**
     * Installs, updates or repairs (when [verify]) [sourceGameId] at [variantId] from [pluginId]
     * (17 §1.3 convergent install). A game already managed for this source is converged in place,
     * sending its build token for a differential update; a new one gets
     * `<gamesRoot>/<pluginId>/<sourceGameId>/` ([gamesRoot] defaults to the SDK's `games/`).
     * An unfinished install of the same game is returned as is.
     *
     * @throws PluginException when the plugin is unavailable, lacks `INSTALL`, or refuses.
     */
    public suspend fun install(
        pluginId: String,
        sourceGameId: String,
        variantId: String,
        verify: Boolean = false,
        allowMetered: Boolean = false,
        gamesRoot: File? = null,
        title: String? = null,
        sourceGame: SourceGame? = null,
    ): ActiveInstall = installLock(pluginId, sourceGameId).withLock {
        ensureLoaded()
        _installs.value.firstOrNull { it.pluginId == pluginId && it.sourceGameId == sourceGameId && !it.isTerminal }
            ?.let { return@withLock it }
        val session = connect(pluginId) ?: throw PluginException(unavailable(pluginId))
        session.requireCapability(Capability.INSTALL)
        val managed = _managedGames.value.values.firstOrNull {
            it.pluginId == pluginId && it.sourceGameId == sourceGameId
        }
        val gameDir =
            managed?.let { File(it.gameDir) }
                ?: File(File(gamesRoot ?: defaultGamesRoot, safeDirName(pluginId)), safeDirName(sourceGameId))
        withContext(io) {
            val fresh = !gameDir.isDirectory
            if (fresh && !gameDir.mkdirs()) {
                throw PluginException(pluginError(PluginError.CODE_STORAGE, "Cannot create $gameDir"))
            }
            if (fresh) tryEnableCasefoldDir(gameDir)
        }
        val effectiveTitle = (title ?: sourceGame?.title)?.trim()?.ifEmpty { null }
        if (session.isWasm) {
            return@withLock startWasmInstall(
                plugin = session.plugin,
                sourceGameId = sourceGameId,
                variantId = variantId,
                verify = verify,
                allowMetered = allowMetered,
                managed = managed,
                gameDir = gameDir,
                effectiveTitle = effectiveTitle,
                sourceGame = sourceGame,
            )
        }
        val opId = UUID.randomUUID().toString()
        val provisionalId = "$PENDING_START_PREFIX$opId"
        val request =
            InstallRequest().apply {
                this.sourceGameId = sourceGameId
                this.variantId = variantId
                installedToken = managed?.buildToken
                this.verify = verify
                locale = env.locale()
                this.allowMetered = allowMetered
                this.opId = opId
            }
        val provisionalRecord =
            InstallRecord(
                installId = provisionalId,
                pluginId = pluginId,
                sourceGameId = sourceGameId,
                variantId = variantId,
                installedToken = managed?.buildToken,
                gameDir = gameDir.path,
                startedAt = env.clock(),
                title = effectiveTitle,
                compatTier = sanitizeCompatTier(sourceGame?.compatTier ?: managed?.compatTier ?: CompatTier.UNKNOWN),
                compatNote = sanitizeCompatNote(sourceGame?.compatNote ?: managed?.compatNote),
                controllerSupport =
                sanitizeControllerSupport(
                    sourceGame?.controllerSupport ?: managed?.controllerSupport ?: ControllerSupport.UNKNOWN,
                ),
                preferDirectTouch = sourceGame?.preferDirectTouch ?: managed?.preferDirectTouch ?: false,
                verify = verify,
                opId = opId,
                pendingStart = true,
                allowMetered = allowMetered,
            )
        // Persist the host-generated opId BEFORE calling startInstall so a host crash between
        // plugin acceptance and post-RPC commit never leaves an orphan background install (17 §8).
        mutex.withLock {
            if (!isPluginEnabledLocked(session.plugin.packageName, pluginId)) {
                throw PluginException(unavailable(pluginId))
            }
            pending[provisionalId] = provisionalRecord
            saveInstalls()
        }
        val provisionalActive = provisionalRecord.toActive().copy(sourceGame = sourceGame)
        _installs.update { list ->
            list.filterNot {
                it.installId == provisionalId ||
                    (it.isTerminal && it.pluginId == pluginId && it.sourceGameId == sourceGameId)
            } + provisionalActive
        }
        val broker = newBroker(gameDir, session.plugin.uid)
        val callback = HostInstallCallback(session.plugin.uid, env.callingUid)
        val installId =
            try {
                session.callWithWatchdog<String?> { it.startInstall(request, broker, callback) }
                    ?.takeIf { it.isNotEmpty() }
                    ?: throw PluginException(pluginError(PluginError.CODE_CORRUPT, "The plugin returned no install id"))
            } catch (e: Throwable) {
                broker.revoke()
                callback.close()
                withContext(NonCancellable) {
                    mutex.withLock {
                        if (pending.remove(provisionalId) != null) saveInstalls()
                    }
                }
                _installs.update { list -> list.filterNot { it.installId == provisionalId } }
                throw e
            }
        val record = provisionalRecord.copy(installId = installId, pendingStart = false)
        var disabledOrCancelled = false
        var duplicate = false
        var cancelReturnedId = false
        withContext(NonCancellable) {
            mutex.withLock {
                val stillPending = provisionalId in pending
                val stillEnabled = isPluginEnabledLocked(session.plugin.packageName, pluginId)
                val idCollision = installId in pending || synchronized(tasks) { installId in tasks }
                when {
                    !stillPending || !stillEnabled -> {
                        if (pending.remove(provisionalId) != null) saveInstalls()
                        disabledOrCancelled = true
                        cancelReturnedId = !idCollision
                    }
                    idCollision -> {
                        if (pending.remove(provisionalId) != null) saveInstalls()
                        duplicate = true
                    }
                    else -> {
                        pending.remove(provisionalId)
                        pending[installId] = record
                        saveInstalls()
                    }
                }
            }
        }
        if (disabledOrCancelled) {
            broker.revoke()
            callback.close()
            _installs.update { list -> list.filterNot { it.installId == provisionalId && !it.isTerminal } }
            if (cancelReturnedId) {
                attempt { session.call { it.controlInstall(installId, InstallAction.CANCEL) } }
            }
            throw PluginException(unavailable(pluginId))
        }
        if (duplicate) {
            broker.revoke()
            callback.close()
            _installs.update { list -> list.filterNot { it.installId == provisionalId } }
            // Never send CANCEL for a colliding installId: it belongs to an existing active install.
            throw PluginException(
                pluginError(PluginError.CODE_CORRUPT, "Install id $installId is already in use"),
            )
        }
        val active = record.toActive().copy(sourceGame = sourceGame)
        _installs.update { list ->
            list.filterNot {
                it.installId == installId ||
                    it.installId == provisionalId ||
                    (it.isTerminal && it.pluginId == pluginId && it.sourceGameId == sourceGameId)
            } + active
        }
        startTask(record, session, broker, callback)
        active
    }

    /**
     * Applies an [InstallAction] to [installId]. `CANCEL` revokes the install's file broker at once,
     * then tells the plugin (best effort) and ends the install as cancelled. `FORGET` tells the plugin
     * (best effort), drops the install and deletes its directory unless a managed game lives there.
     * `PAUSE` and `RESUME` are forwarded.
     *
     * @throws PluginException when `PAUSE` or `RESUME` cannot be delivered.
     */
    public suspend fun controlInstall(installId: String, action: Int) {
        require(action in InstallAction.PAUSE..InstallAction.FORGET) { "Unknown install action $action" }
        ensureLoaded()
        val initial = _installs.value.firstOrNull { it.installId == installId } ?: return
        if (action == InstallAction.CANCEL) {
            synchronized(tasks) { tasks[installId] }?.broker?.revoke()
        }
        val serialize =
            action == InstallAction.CANCEL ||
                action == InstallAction.FORGET ||
                isWasmInstall(initial.pluginId, installId)
        if (serialize) {
            installLock(initial.pluginId, initial.sourceGameId).withLock {
                applyControlInstall(installId, initial, action)
            }
        } else {
            applyControlInstall(installId, initial, action)
        }
    }

    private suspend fun applyControlInstall(requestedId: String, initial: ActiveInstall, action: Int) {
        val active =
            _installs.value.firstOrNull { it.installId == requestedId }
                ?: run {
                    // If a crashed provisional id was just promoted to a real installId while waiting
                    // for installLock, resolve it via its stable opId so CANCEL/FORGET still takes effect.
                    val promotedId =
                        if (requestedId.startsWith(PENDING_START_PREFIX)) {
                            val opId = requestedId.removePrefix(PENDING_START_PREFIX)
                            mutex.withLock { pending.values.firstOrNull { it.opId == opId }?.installId }
                        } else {
                            null
                        }
                    promotedId?.let { id -> _installs.value.firstOrNull { it.installId == id } }
                }
                ?: return
        val effectiveId = active.installId
        if (isWasmInstall(active.pluginId, effectiveId)) {
            applyWasmControlInstall(active, action)
            return
        }
        val task = synchronized(tasks) { tasks[effectiveId] }
        if (action == InstallAction.CANCEL) task?.broker?.revoke()
        val isPendingStart = mutex.withLock { pending[effectiveId]?.pendingStart == true }
        val sent =
            if (isPendingStart) {
                if (action == InstallAction.PAUSE || action == InstallAction.RESUME) {
                    Result.failure(PluginException(unavailable(active.pluginId)))
                } else {
                    Result.success(Unit)
                }
            } else {
                attempt {
                    val session = connect(active.pluginId) ?: throw PluginException(unavailable(active.pluginId))
                    session.callWithWatchdog { it.controlInstall(effectiveId, action) }
                }
            }
        when (action) {
            InstallAction.CANCEL -> {
                val record = mutex.withLock { pending[effectiveId] }
                if (record != null) finish(record, task, InstallState.STATUS_CANCELLED, null)
            }
            InstallAction.FORGET -> forget(active, task)
            else -> sent.getOrThrow()
        }
    }

    /**
     * Re-attaches every pending install whose plugin is not watched by a live session: binds the
     * plugin and calls `attachInstall` with a fresh broker and callback, so the plugin replays the
     * current state, or the terminal `DONE` / `FAILED` / `CANCELLED` it reached meanwhile. An
     * unreachable plugin leaves the install pending with [ActiveInstall.error] set.
     */
    public suspend fun reconnectPendingInstalls() {
        reconnectDeaths.clear()
        doReconnectPendingInstalls()
    }

    /**
     * Re-attaches pending installs only for plugins belonging to [packageName] (e.g. after an
     * APK upgrade via `ACTION_PACKAGE_REPLACED`), resetting the death counter solely for those
     * plugins so unrelated plugins are never disturbed.
     */
    public suspend fun reconnectPendingInstallsForPackage(packageName: String) {
        ensureLoaded()
        val pluginIds =
            _plugins.value
                .filter { it.packageName == packageName }
                .map { it.pluginId }
                .toSet()
        if (pluginIds.isEmpty()) return
        val pendingForPkg =
            mutex.withLock { pending.values.any { it.pluginId in pluginIds } }
        if (!pendingForPkg) return
        pluginIds.forEach { reconnectDeaths.remove(it) }
        doReconnectPendingInstalls(onlyPluginIds = pluginIds)
    }

    private suspend fun doReconnectPendingInstalls(onlyPluginIds: Set<String>? = null) {
        ensureLoaded()
        val records = mutex.withLock { pending.values.toList() }.filter {
            (onlyPluginIds == null || it.pluginId in onlyPluginIds) &&
                synchronized(tasks) { tasks[it.installId] }?.session?.isAlive != true &&
                !wasmTasks.containsKey(it.installId)
        }
        for ((pluginId, group) in records.groupBy { it.pluginId }) {
            val wasmPlugin = _plugins.value.firstOrNull {
                it.isWasm && it.pluginId == pluginId &&
                    it.trust == TrustStatus.Enabled
            }
            if (wasmPlugin != null && wasmBackend != null) {
                group.forEach { record ->
                    if (record.paused) {
                        updateInstall(record.installId) { it.copy(status = InstallState.STATUS_PAUSED, error = null) }
                    } else {
                        launchWasmInstallTask(wasmPlugin, record, sourceGame = null)
                    }
                }
                continue
            }
            val session = attempt { connect(pluginId) }.getOrNull()
            if (session == null) {
                group.forEach { record -> updateInstall(record.installId) { it.copy(error = unavailable(pluginId)) } }
                continue
            }
            group.forEach { record ->
                if (record.pendingStart) {
                    replayPendingStart(session, record)
                } else {
                    attach(session, record)
                }
            }
        }
    }

    /**
     * Uninstalls a plugin-installed game: removes it from the SDK library, deletes its directory,
     * drops it from `games.json` and asks the plugin (best effort) to `FORGET` the install.
     * Returns why it failed (e.g. a session is running), or null.
     */
    public suspend fun uninstallManagedGame(gameId: String): String? {
        ensureLoaded()
        val record = _managedGames.value[gameId] ?: return null
        _installs.value.filter { !it.isTerminal && it.gameDir.path == record.gameDir }
            .forEach { controlInstall(it.installId, InstallAction.CANCEL) }
        val gameDir = File(record.gameDir)
        val trashedDir: File? =
            try {
                withContext(io) {
                    if (!gameDir.exists()) {
                        null
                    } else {
                        val parent = gameDir.parentFile ?: defaultGamesRoot
                        val trash = File(parent, ".uninstall-${safeDirName(gameId)}-${System.nanoTime()}")
                        if (gameDir.renameTo(trash)) {
                            trash
                        } else {
                            deleteTree(gameDir)
                            null
                        }
                    }
                }
            } catch (e: IOException) {
                Log.e(TAG, "could not stage uninstall of ${record.gameDir}", e)
                return e.message ?: e.javaClass.simpleName
            }
        library.remove(gameId)?.let { err ->
            if (trashedDir != null) {
                withContext(io) {
                    if (!trashedDir.renameTo(gameDir)) {
                        Log.w(TAG, "could not restore ${trashedDir.path} to ${gameDir.path} after remove refusal")
                    }
                }
            }
            return err
        }
        mutex.withLock {
            val games = _managedGames.value - gameId
            withContext(io) { store.writeGames(games) }
            _managedGames.value = games
        }
        if (trashedDir != null) {
            withContext(io) {
                runCatching { deleteTree(trashedDir) }
                    .onFailure { Log.w(TAG, "could not delete trashed game dir ${trashedDir.path}", it) }
            }
        }
        _installs.update { list -> list.filterNot { it.installId == record.installId && it.isTerminal } }
        val connected = attempt { connect(record.pluginId) }.getOrNull()
        if (connected?.isWasm == true) {
            wasmBackend?.cancelPendingOp(record.installId)
            wasmBackend?.let { backend ->
                withContext(io) { backend.cleanupOpParts(record.installId) }
            }
        } else if (connected != null) {
            attempt { connected.call { it.controlInstall(record.installId, InstallAction.FORGET) } }
                .onFailure { Log.w(TAG, "FORGET ${record.installId} not delivered", it) }
        }
        return null
    }

    /**
     * Persists the user's chosen official launch option index for [gameId] (index into
     * [ManagedGameRecord.launchTargets]). No-op when [gameId] is not managed or [index] is out of bounds.
     */
    public suspend fun selectLaunchTarget(gameId: String, index: Int) {
        ensureLoaded()
        mutex.withLock {
            val existing = _managedGames.value[gameId] ?: return
            if (index !in existing.launchTargets.indices || existing.selectedLaunchIndex == index) return
            val updated = _managedGames.value + (gameId to existing.copy(selectedLaunchIndex = index))
            withContext(io) { store.writeGames(updated) }
            _managedGames.value = updated
        }
    }

    /**
     * Refreshes cached compatibility and input hints for [gameId] from a fresh [SourceGame]
     * (e.g. after checking for updates in the game details screen). No-op if [gameId] is not
     * managed or nothing changed.
     */
    public suspend fun updateGameMetadata(gameId: String, sourceGame: SourceGame) {
        ensureLoaded()
        val tier = sanitizeCompatTier(sourceGame.compatTier)
        val note = sanitizeCompatNote(sourceGame.compatNote)
        val controller = sanitizeControllerSupport(sourceGame.controllerSupport)
        val directTouch = sourceGame.preferDirectTouch
        val storeTitle = sourceGame.title?.trim()?.ifEmpty { null }
        mutex.withLock {
            val existing = _managedGames.value[gameId] ?: return
            val current = library.title(gameId)
            val renamed = storeTitle != null && current != null && current != storeTitle &&
                existing.namedAfterStore(current) && library.rename(gameId, storeTitle) == null
            val next =
                existing.copy(
                    compatTier = if (tier != CompatTier.UNKNOWN) tier else existing.compatTier,
                    compatNote = note ?: existing.compatNote,
                    controllerSupport =
                    if (controller != ControllerSupport.UNKNOWN) controller else existing.controllerSupport,
                    preferDirectTouch = directTouch || existing.preferDirectTouch,
                    storeTitle = if (renamed || current == storeTitle) storeTitle else existing.storeTitle,
                )
            if (next == existing) return
            val updated = _managedGames.value + (gameId to next)
            withContext(io) { store.writeGames(updated) }
            _managedGames.value = updated
        }
    }

    /**
     * Re-reads every managed game's listing from its plugin, in the host locale, so library names
     * follow the store (a localized title, a listing that has a name where the install had none).
     * Games the player renamed keep their name. Unreachable plugins are skipped.
     */
    public suspend fun syncStoreTitles() {
        ensureLoaded()
        for ((pluginId, games) in _managedGames.value.entries.groupBy { it.value.pluginId }) {
            val session = runCatching { connect(pluginId) }.getOrNull() ?: continue
            for ((gameId, record) in games) {
                val remote =
                    try {
                        session.getGame(record.sourceGameId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "store title for $gameId unavailable", e)
                        null
                    } ?: continue
                updateGameMetadata(gameId, remote)
            }
        }
    }

    /**
     * Asks the owning plugin (if enabled and declaring [Capability.LAUNCH_PREPARE]) to prepare
     * per-launch runtime state for [game]. Returns null when [game] is not plugin-managed, its
     * plugin is disabled or does not declare [Capability.LAUNCH_PREPARE] (and no secondary launch
     * target override is active), or the plugin requests a direct launch without launch overrides.
     * Call [cleanupLaunch] once the session ends or fails to start.
     *
     * [localeOverride] allows the host to pass a game-specific BCP-47 locale (e.g. derived from
     * `wine.locale`) instead of the system locale so Steam language matches Wine's `LC_ALL`.
     *
     * Both `runtimeDir` and `sessionDir` file brokers are revoked before this method returns.
     */
    public suspend fun prepareLaunch(game: Game, localeOverride: String? = null): PreparedPluginLaunch? {
        ensureLoaded()
        val record = _managedGames.value[game.id] ?: return null
        val gameDir = File(record.gameDir)
        val selected = record.selectedLaunchTarget
        val selectedResolved =
            withContext(io) { resolveSelectedTarget(gameDir, game, selected) }
        val session = connect(record.pluginId)
        if (session == null || !session.supportsLaunchPrepare) {
            return selectedResolved.toDirectLaunch(record)
        }
        if (session.isWasm) {
            return prepareWasmLaunch(
                plugin = session.plugin,
                record = record,
                gameDir = gameDir,
                selectedResolved = selectedResolved,
                localeOverride = localeOverride,
            )
        }

        val sessionId = UUID.randomUUID().toString()
        val runtimeDir = File(runtimeRoot, safeDirName(record.pluginId))
        val sessionDir = File(sessionsRoot, sessionId)
        val (exeRelPath, workingDirRel) =
            withContext(io) {
                if (!runtimeDir.isDirectory && !runtimeDir.mkdirs()) {
                    throw PluginException(pluginError(PluginError.CODE_STORAGE, "Cannot create $runtimeDir"))
                }
                if (!sessionDir.isDirectory && !sessionDir.mkdirs()) {
                    throw PluginException(pluginError(PluginError.CODE_STORAGE, "Cannot create $sessionDir"))
                }
                selectedResolved.exeRelPath to selectedResolved.workingDirRel
            }
        val effectiveLocale = localeOverride?.trim()?.takeIf { it.isNotEmpty() } ?: env.locale()
        val request =
            LaunchPrepareRequest().apply {
                this.sessionId = sessionId
                this.sourceGameId = record.sourceGameId
                this.variantId = record.variantId
                this.buildToken = record.buildToken
                this.exeRelPath = exeRelPath
                this.workingDirRel = workingDirRel
                this.gameDosDir = toWineDosPath(gameDir)
                this.runtimeDosDir = toWineDosPath(runtimeDir)
                this.sessionDosDir = toWineDosPath(sessionDir)
                this.locale = effectiveLocale
            }
        val runtimeBroker = newBroker(runtimeDir, session.plugin.uid)
        val sessionBroker = newBroker(sessionDir, session.plugin.uid)
        val plan =
            try {
                session.prepareLaunch(request, runtimeBroker, sessionBroker)
            } catch (e: Throwable) {
                runtimeBroker.revoke()
                sessionBroker.revoke()
                withContext(NonCancellable + io) { runCatching { deleteTree(sessionDir) } }
                throw e
            } finally {
                runtimeBroker.revoke()
                sessionBroker.revoke()
            }
        if (plan == null) {
            withContext(io) { runCatching { deleteTree(sessionDir) } }
            return selectedResolved.toDirectLaunch(record)
        }
        val extras =
            try {
                withContext(io) {
                    val base = materializeLaunchPlan(plan, gameDir, runtimeDir, sessionDir)
                    mergeSelectedTargetIntoPlan(base, plan, selectedResolved)
                }
            } catch (e: Throwable) {
                withContext(NonCancellable + io) { runCatching { deleteTree(sessionDir) } }
                if (e is SecurityException || e is IllegalArgumentException) {
                    throw PluginException(
                        pluginError(PluginError.CODE_CORRUPT, e.message ?: "Invalid plugin launch plan"),
                        e,
                    )
                }
                throw e
            }
        return PreparedPluginLaunch(
            sessionId = sessionId,
            pluginId = record.pluginId,
            sourceGameId = record.sourceGameId,
            extras = extras,
            sessionDir = sessionDir,
        )
    }

    /** Deletes the ephemeral session scratch directory and notifies the plugin (best effort). */
    public suspend fun cleanupLaunch(prepared: PreparedPluginLaunch): Unit =
        cleanupLaunch(prepared.sessionId, prepared.pluginId, prepared.sourceGameId)

    /** Replays cleanup after host process death without restoring launch extras or trusting a saved path. */
    public suspend fun cleanupLaunch(sessionId: String, pluginId: String, sourceGameId: String) {
        if (sessionId.isEmpty()) return
        require(UUID.fromString(sessionId).toString() == sessionId)
        withContext(io) {
            deleteTree(File(sessionsRoot, sessionId))
        }
        attempt {
            connect(pluginId)
                ?.takeIf { it.supportsLaunchPrepare }
                ?.notifySessionEnded(sessionId, sourceGameId)
        }.onFailure { Log.w(TAG, "notifySessionEnded($sessionId) not delivered", it) }
    }

    /**
     * Returns true when [gameId] belongs to an enabled plugin that declares [Capability.CLOUD_SYNC].
     * Never throws when the plugin is unavailable or still needs setup.
     */
    public suspend fun supportsCloudSync(gameId: String): Boolean {
        ensureLoaded()
        val record = _managedGames.value[gameId] ?: return false
        val session = runCatching { connect(record.pluginId) }.getOrNull() ?: return false
        return session.supportsCloudSync
    }

    /** Updates whether pre-launch / post-exit cloud sync runs automatically for [gameId]. */
    public suspend fun setCloudAutoSync(gameId: String, enabled: Boolean) {
        ensureLoaded()
        mutex.withLock {
            val existing = _managedGames.value[gameId] ?: return
            if (existing.cloudAutoSync == enabled) return
            val updated = _managedGames.value + (gameId to existing.copy(cloudAutoSync = enabled))
            withContext(io) { store.writeGames(updated) }
            _managedGames.value = updated
        }
    }

    /**
     * Runs one stateless cloud save synchronization pass for [game] (19-CLOUD-SYNC-DESIGN §4-§6).
     *
     * Uses a per-game lock and dedicated sync concurrency slots (separate from the catalog data
     * plane), refuses to run while a Wine session is active, automatically backs up existing local
     * saves before overwrites/deletes under `userdata/<prefix>/.amphora-cloud-conflict/`, and
     * revokes the multi-root save broker immediately on return.
     */
    public suspend fun syncGameSaves(
        game: Game,
        direction: Int,
        resolution: Int = SyncResolution.AUTO,
        allowMetered: Boolean = true,
        onProgress: ((CloudSyncProgress) -> Unit)? = null,
        cancelHandle: CloudSyncCancelHandle? = null,
    ): CloudSyncOutcome {
        require(direction in SyncDirection.DOWNLOAD..SyncDirection.MANUAL) { "Unknown sync direction $direction" }
        require(resolution in SyncResolution.AUTO..SyncResolution.KEEP_REMOTE) { "Unknown sync resolution $resolution" }
        ensureLoaded()
        val record = _managedGames.value[game.id]
            ?: return CloudSyncOutcome(status = SyncStatus.SKIPPED_UNSUPPORTED)
        if (isSessionRunning()) {
            return CloudSyncOutcome(
                status = SyncStatus.ERROR,
                message = "Cannot sync saves while a game session is active",
            )
        }
        val session =
            try {
                connect(record.pluginId)
            } catch (e: PluginException) {
                return CloudSyncOutcome(status = SyncStatus.SKIPPED_OFFLINE, message = e.error.userMessage)
            }
        if (session == null || !session.supportsCloudSync) {
            return CloudSyncOutcome(status = SyncStatus.SKIPPED_UNSUPPORTED)
        }
        if (session.state.value.needsSetup) {
            return CloudSyncOutcome(
                status = SyncStatus.SKIPPED_OFFLINE,
                message = session.state.value.info.setupHint,
            )
        }
        return syncLock(game.id).withLock {
            syncSlots.withPermit {
                if (isSessionRunning()) {
                    return@withPermit CloudSyncOutcome(
                        status = SyncStatus.ERROR,
                        message = "Cannot sync saves while a game session is active",
                    )
                }
                if (cancelHandle?.isCancelled == true) {
                    return@withPermit CloudSyncOutcome(status = SyncStatus.SKIPPED_CANCELLED)
                }
                val gameDir = File(record.gameDir)
                val runtimeDir = File(runtimeRoot, safeDirName(record.pluginId))
                val userDir = userdataDir(game.prefixId)
                withContext(io) {
                    if (!runtimeDir.isDirectory) runtimeDir.mkdirs()
                }
                val enableBackup =
                    direction == SyncDirection.DOWNLOAD ||
                        direction == SyncDirection.MANUAL ||
                        resolution == SyncResolution.KEEP_REMOTE
                val backup =
                    if (enableBackup) {
                        CloudConflictBackup(File(userDir, CLOUD_CONFLICT_BACKUP_DIR), clock = env.clock)
                    } else {
                        null
                    }
                val roots = CloudSaveFileBroker.buildRoots(userDir, gameDir, runtimeDir)
                val broker =
                    CloudSaveFileBroker(
                        roots = roots,
                        pluginUid = session.plugin.uid,
                        callingUid = env.callingUid,
                        opener = env.opener,
                        allocatable = env.allocatable,
                        backup = backup,
                    )
                val cancelPipe =
                    if (cancelHandle != null) {
                        runCatching { ParcelFileDescriptor.createPipe() }.getOrNull()?.takeIf { it.size == 2 }
                    } else {
                        null
                    }
                val cancelRead = cancelPipe?.get(0)
                val cancelWrite = cancelPipe?.get(1)
                cancelHandle?.attach {
                    broker.revoke()
                    runCatching { cancelWrite?.close() }
                }
                val progressStub =
                    if (onProgress != null) {
                        object : ISyncProgress.Stub() {
                            override fun onProgress(
                                phase: Int,
                                doneFiles: Int,
                                totalFiles: Int,
                                doneBytes: Long,
                                totalBytes: Long,
                                currentFile: String?,
                            ) {
                                onProgress(
                                    CloudSyncProgress(
                                        phase = phase,
                                        doneFiles = doneFiles,
                                        totalFiles = totalFiles,
                                        doneBytes = doneBytes,
                                        totalBytes = totalBytes,
                                        currentFile = currentFile,
                                    ),
                                )
                            }
                        }
                    } else {
                        null
                    }
                val request =
                    SyncRequest().apply {
                        sourceGameId = record.sourceGameId
                        this.direction = direction
                        this.resolution = resolution
                        this.allowMetered = allowMetered
                        locale = env.locale()
                        cancelSignal = cancelRead
                    }
                val outcome =
                    try {
                        val raw = session.syncSaves(request, broker, progressStub)
                        toCloudSyncOutcome(raw, backup?.snapshotDir)
                    } catch (e: PluginException) {
                        if (cancelHandle?.isCancelled == true) {
                            CloudSyncOutcome(status = SyncStatus.SKIPPED_CANCELLED, backupDir = backup?.snapshotDir)
                        } else {
                            val status =
                                if (e.error.code == PluginError.CODE_NETWORK ||
                                    e.error.code == PluginError.CODE_NEEDS_SETUP
                                ) {
                                    if (direction ==
                                        SyncDirection.UPLOAD
                                    ) {
                                        SyncStatus.PENDING_UPLOAD
                                    } else {
                                        SyncStatus.SKIPPED_OFFLINE
                                    }
                                } else {
                                    SyncStatus.ERROR
                                }
                            CloudSyncOutcome(
                                status = status,
                                message = e.error.userMessage,
                                backupDir = backup?.snapshotDir,
                            )
                        }
                    } finally {
                        cancelHandle?.detach()
                        broker.revoke()
                        runCatching { cancelWrite?.close() }
                        runCatching { cancelRead?.close() }
                    }
                recordCloudSyncOutcome(game.id, outcome)
                outcome
            }
        }
    }

    private fun toCloudSyncOutcome(raw: SyncResult, backupDir: File?): CloudSyncOutcome {
        val local =
            raw.localSummary?.let {
                CloudSyncSideSummary(
                    fileCount = it.fileCount.coerceAtLeast(0),
                    totalBytes = it.totalBytes.coerceAtLeast(0L),
                    latestMtimeMs = it.latestMtimeMs.coerceAtLeast(0L),
                    deviceName = it.deviceName?.trim()?.take(120)?.ifEmpty { null },
                )
            }
        val remote =
            raw.remoteSummary?.let {
                CloudSyncSideSummary(
                    fileCount = it.fileCount.coerceAtLeast(0),
                    totalBytes = it.totalBytes.coerceAtLeast(0L),
                    latestMtimeMs = it.latestMtimeMs.coerceAtLeast(0L),
                    deviceName = it.deviceName?.trim()?.take(120)?.ifEmpty { null },
                )
            }
        val conflicts =
            raw.conflicts
                .orEmpty()
                .filterNotNull()
                .take(PluginContract.MAX_SYNC_CONFLICT_ITEMS)
                .map { item ->
                    CloudSyncConflictItem(
                        relPath = item.relPath.orEmpty().take(260),
                        localBytes = item.localBytes.coerceAtLeast(0L),
                        localMtimeMs = item.localMtimeMs.coerceAtLeast(0L),
                        remoteBytes = item.remoteBytes.coerceAtLeast(0L),
                        remoteMtimeMs = item.remoteMtimeMs.coerceAtLeast(0L),
                    )
                }
        return CloudSyncOutcome(
            status = raw.status,
            downloadedFiles = raw.downloadedFiles.coerceAtLeast(0),
            uploadedFiles = raw.uploadedFiles.coerceAtLeast(0),
            deletedFiles = raw.deletedFiles.coerceAtLeast(0),
            bytesTransferred = raw.bytesTransferred.coerceAtLeast(0L),
            syncedAtEpochMs = if (raw.syncedAtEpochMs > 0L) raw.syncedAtEpochMs else env.clock(),
            message = raw.message?.trim()?.take(300)?.ifEmpty { null },
            localSummary = local,
            remoteSummary = remote,
            conflicts = conflicts,
            backupDir = backupDir,
        )
    }

    private suspend fun recordCloudSyncOutcome(gameId: String, outcome: CloudSyncOutcome) {
        if (outcome.status == SyncStatus.SKIPPED_UNSUPPORTED || outcome.status == SyncStatus.SKIPPED_CANCELLED) return
        mutex.withLock {
            val existing = _managedGames.value[gameId] ?: return
            val next =
                when (outcome.status) {
                    SyncStatus.UP_TO_DATE, SyncStatus.SYNCED ->
                        existing.copy(
                            lastCloudSyncMs = outcome.syncedAtEpochMs.takeIf { it > 0L } ?: env.clock(),
                            lastCloudSyncStatus = outcome.status,
                            cloudPendingUpload = false,
                        )
                    SyncStatus.PENDING_UPLOAD ->
                        existing.copy(
                            lastCloudSyncStatus = outcome.status,
                            cloudPendingUpload = true,
                        )
                    else ->
                        existing.copy(lastCloudSyncStatus = outcome.status)
                }
            if (next == existing) return
            val updated = _managedGames.value + (gameId to next)
            withContext(io) { store.writeGames(updated) }
            _managedGames.value = updated
        }
    }

    private data class ResolvedSelectedTarget(
        val exeRelPath: String,
        val workingDirRel: String,
        val exeOverride: File?,
        val workingDirOverride: File?,
        val args: List<String>,
    ) {
        val hasDirectOverride: Boolean
            get() = exeOverride != null || workingDirOverride != null || args.isNotEmpty()

        fun toDirectLaunch(record: ManagedGameRecord): PreparedPluginLaunch? {
            if (!hasDirectOverride) return null
            return PreparedPluginLaunch(
                sessionId = "",
                pluginId = record.pluginId,
                sourceGameId = record.sourceGameId,
                extras = LaunchExtras(
                    executableOverride = exeOverride,
                    args = args,
                    workingDirOverride = workingDirOverride,
                ),
                sessionDir = File(record.gameDir),
            )
        }
    }

    private fun resolveSelectedTarget(
        gameDir: File,
        game: Game,
        selected: StoredLaunchTarget?,
    ): ResolvedSelectedTarget {
        val gameSandbox = SandboxPath(gameDir)
        val defaultExe = File(game.exePath).canonicalFile
        val defaultExeRel =
            if (defaultExe.toPath().startsWith(gameSandbox.root.toPath())) {
                gameSandbox.relative(defaultExe)
            } else {
                defaultExe.name
            }
        val defaultWork = game.exeDirectory.canonicalFile
        val defaultWorkRel =
            if (defaultWork.toPath().startsWith(gameSandbox.root.toPath())) {
                gameSandbox.relative(defaultWork)
            } else {
                ""
            }
        if (selected == null) {
            return ResolvedSelectedTarget(
                exeRelPath = defaultExeRel,
                workingDirRel = defaultWorkRel,
                exeOverride = null,
                workingDirOverride = null,
                args = emptyList(),
            )
        }
        val selectedExe =
            runCatching {
                gameSandbox.resolveExisting(gameSandbox.parse(selected.exeRelPath))?.takeIf { it.isFile }
            }.getOrNull()
        val selectedWork =
            selected.workingDirRel?.let { rel ->
                runCatching {
                    gameSandbox.resolveExisting(gameSandbox.parse(rel, allowRoot = true))?.takeIf { it.isDirectory }
                }.getOrNull()
            }
        val effectiveExe = selectedExe ?: defaultExe
        val effectiveWork = selectedWork ?: selectedExe?.parentFile ?: defaultWork
        val effectiveExeRel =
            if (effectiveExe.toPath().startsWith(gameSandbox.root.toPath())) {
                gameSandbox.relative(effectiveExe)
            } else {
                effectiveExe.name
            }
        val effectiveWorkRel =
            if (effectiveWork.toPath().startsWith(gameSandbox.root.toPath())) {
                gameSandbox.relative(effectiveWork)
            } else {
                ""
            }
        val exeOverride = selectedExe?.takeIf { it.canonicalFile != defaultExe }
        val workOverride =
            when {
                selectedWork != null && selectedWork.canonicalFile != defaultWork -> selectedWork
                exeOverride != null && effectiveWork.canonicalFile != defaultWork -> effectiveWork
                else -> null
            }
        return ResolvedSelectedTarget(
            exeRelPath = effectiveExeRel,
            workingDirRel = effectiveWorkRel,
            exeOverride = exeOverride,
            workingDirOverride = workOverride,
            args = checkedArgs(selected.args),
        )
    }

    private fun mergeSelectedTargetIntoPlan(
        extras: LaunchExtras,
        plan: LaunchPlan,
        selected: ResolvedSelectedTarget,
    ): LaunchExtras {
        val exeOverride = extras.executableOverride ?: selected.exeOverride
        val workOverride = extras.workingDirOverride ?: selected.workingDirOverride
        val isDockhost = plan.executableRelPath?.contains("dockhost", ignoreCase = true) == true
        val mergedArgs =
            if (extras.args.isEmpty() && selected.args.isNotEmpty() && !isDockhost) {
                selected.args
            } else {
                extras.args
            }
        return extras.copy(
            executableOverride = exeOverride,
            workingDirOverride = workOverride,
            args = mergedArgs,
        )
    }

    private fun materializeLaunchPlan(
        plan: LaunchPlan,
        gameDir: File,
        runtimeDir: File,
        sessionDir: File,
    ): LaunchExtras {
        val linkRel = plan.sessionGameDirLinkRel?.takeIf { it.isNotEmpty() }
        if (linkRel != null) {
            val sessionSandbox = SandboxPath(sessionDir)
            val linkFile = sessionSandbox.resolveForCreate(sessionSandbox.parse(linkRel))
            if (exists(linkFile)) deleteTree(linkFile)
            Files.createSymbolicLink(linkFile.toPath(), gameDir.canonicalFile.toPath())
        }
        val executableOverride =
            plan.executableRelPath?.takeIf { it.isNotEmpty() }?.let { rel ->
                val base = resolvePlanBase(plan.executableBase, gameDir, runtimeDir, sessionDir)
                val sb = SandboxPath(base)
                sb.resolveExisting(sb.parse(rel))?.takeIf { it.isFile }
                    ?: throw PluginException(
                        pluginError(PluginError.CODE_CORRUPT, "Launch executable $rel does not exist"),
                    )
            }
        val workingDirOverride =
            plan.workingDirRelPath?.let { rel ->
                val base = resolvePlanBase(plan.workingDirBase, gameDir, runtimeDir, sessionDir)
                val sb = SandboxPath(base)
                sb.resolveExisting(sb.parse(rel, allowRoot = true))?.takeIf { it.isDirectory }
                    ?: throw PluginException(
                        pluginError(PluginError.CODE_CORRUPT, "Launch working dir $rel does not exist"),
                    )
            }
        val envMap = LinkedHashMap<String, String>()
        val redacted = HashSet<String>()
        for (entry in plan.env.orEmpty().filterNotNull()) {
            val name = entry.name?.trim().orEmpty()
            val value = entry.value.orEmpty()
            if (!VALID_LAUNCH_ENV_NAME.matches(name) || '\u0000' in value) {
                Log.w(TAG, "dropping malformed launch env key from plugin")
                continue
            }
            if (value.length > MAX_LAUNCH_ENV_VALUE_CHARS) {
                Log.w(TAG, "dropping oversized launch env value for $name (${value.length} chars)")
                continue
            }
            if (name !in envMap && envMap.size >= MAX_LAUNCH_ENV_ENTRIES) {
                Log.w(TAG, "launch env limit ($MAX_LAUNCH_ENV_ENTRIES) reached; ignoring $name")
                continue
            }
            envMap[name] = value
            if (entry.redacted) redacted += name
        }
        require(plan.registryEntries.orEmpty().size <= 128) { "Too many registry entries" }
        var registryChars = 0
        val regEntries =
            plan.registryEntries.orEmpty().filterNotNull().mapNotNull { entry ->
                val keyPath = entry.keyPath?.trim().orEmpty()
                val name = entry.valueName.orEmpty()
                val value = entry.stringValue.orEmpty()
                registryChars += keyPath.length + name.length + value.length
                require(
                    registryChars <= 64 * 1024 && allowedRegistryKey(keyPath) &&
                        name.length <= 256 && value.length <= 8192 &&
                        name.none(Char::isISOControl) && value.none { it == '\u0000' || it == '\n' || it == '\r' },
                ) { "Invalid plugin registry entry" }
                val hive =
                    when (entry.hive) {
                        LaunchRegEntry.HIVE_HKCU -> RegistryHive.HKCU
                        LaunchRegEntry.HIVE_HKLM -> RegistryHive.HKLM
                        else -> return@mapNotNull null
                    }
                when (entry.valueType) {
                    LaunchRegEntry.TYPE_KEY_ONLY -> LaunchRegistryEntry(hive = hive, keyPath = keyPath)
                    LaunchRegEntry.TYPE_SZ ->
                        LaunchRegistryEntry(
                            hive = hive,
                            keyPath = keyPath,
                            valueName = entry.valueName.orEmpty(),
                            stringValue = entry.stringValue.orEmpty(),
                        )
                    LaunchRegEntry.TYPE_DWORD ->
                        LaunchRegistryEntry(
                            hive = hive,
                            keyPath = keyPath,
                            valueName = entry.valueName.orEmpty(),
                            dwordValue = entry.dwordValue,
                        )
                    else -> null
                }
            }
        return LaunchExtras(
            executableOverride = executableOverride,
            args = checkedArgs(plan.args.orEmpty().filterNotNull()),
            workingDirOverride = workingDirOverride,
            env = envMap,
            redactedEnvKeys = redacted,
            registryEntries = regEntries,
        )
    }

    private fun resolvePlanBase(base: Int, gameDir: File, runtimeDir: File, sessionDir: File): File = when (base) {
        LaunchPlan.BASE_GAME -> gameDir
        LaunchPlan.BASE_RUNTIME -> runtimeDir
        LaunchPlan.BASE_SESSION -> sessionDir
        else -> throw PluginException(pluginError(PluginError.CODE_CORRUPT, "Unknown launch plan base $base"))
    }

    private fun toWineDosPath(dir: File): String {
        val path =
            try {
                dir.canonicalFile.path
            } catch (_: IOException) {
                dir.absolutePath
            }
        return "Z:${path.replace('/', '\\')}"
    }

    private suspend fun ensureLoaded() {
        if (loaded) return
        mutex.withLock {
            if (loaded) return
            val (entries, installs, games) =
                withContext(io) {
                    sweepTrashedGameDirs()
                    // An app-process restart does not imply the independent Wine process exited.
                    Triple(store.readRegistry(), store.readInstalls(), store.readGames())
                }
            registry = entries
            installs.forEach { pending[it.installId] = it }
            _managedGames.value = games
            _installs.value = installs.map { it.toActive() }
            loaded = true
        }
    }

    private fun sweepTrashedGameDirs() {
        val pluginDirs = defaultGamesRoot.listFiles() ?: return
        for (dir in pluginDirs) {
            if (!dir.isDirectory) continue
            if (dir.name.startsWith(".uninstall-")) {
                runCatching { deleteTree(dir) }
                continue
            }
            dir.listFiles()?.filter { it.name.startsWith(".uninstall-") }?.forEach { trash ->
                runCatching { deleteTree(trash) }
            }
        }
    }

    private suspend fun saveInstalls() {
        val snapshot = pending.values.toList()
        withContext(io) { store.writeInstalls(snapshot) }
    }

    private suspend fun signedBy(packageName: String, cert: String): Boolean =
        withContext(io) { packages.hasSigningCertificate(packageName, PluginTrust.hexToBytes(cert)) }

    private suspend fun markSignatureChanged(packageName: String) {
        mutex.withLock {
            registry = registry.map { if (it.packageName == packageName) it.copy(signatureChanged = true) else it }
            withContext(io) { store.writeRegistry(registry) }
        }
        refresh()
    }

    private fun hostInfo(): HostInfo = HostInfo().apply {
        hostPackage = this@PluginHost.hostPackage
        hostApiVersion = PluginContract.API_VERSION
        hostMinApiVersion = PluginTrust.SUPPORTED_API.first
        locale = env.locale()
    }

    /** Handshakes, checks the reported id, and drops a `setupIntent` the plugin did not create (17 §5.3). */
    private fun handshaker(plugin: DiscoveredPlugin): (IGameSourcePlugin) -> HandshakeResult = { service ->
        val info = service.handshake(hostInfo())
        if (info.pluginId != plugin.pluginId) {
            throw PluginException(
                pluginError(
                    PluginError.CODE_UNSUPPORTED,
                    "The plugin reported id ${info.pluginId}, expected ${plugin.pluginId}",
                ),
            )
        }
        val accepted = PluginTrust.verifySetupIntent(info, plugin.uid, env.creatorUid)
        if (!accepted) Log.w(TAG, "${plugin.packageName} offered a setupIntent created by another app; dropped")
        HandshakeResult(info, setupIntentRejected = !accepted)
    }

    private fun closeSession(session: PluginSession) {
        session.close()
        sessions.remove(session.plugin.pluginId, session)
    }

    /** The plugin process died: forget the session and re-attach its installs on a fresh bind (17 §5.2). */
    private fun onSessionDied(session: PluginSession) {
        if (!session.close()) return
        val pluginId = session.plugin.pluginId
        sessions.remove(pluginId, session)
        val watched = synchronized(tasks) { tasks.filterValues { it.session === session }.toMap() }
        if (watched.isEmpty()) return
        val deaths = reconnectDeaths.computeIfAbsent(pluginId) { AtomicInteger(0) }.incrementAndGet()
        if (deaths >= MAX_AUTO_RECONNECT_DEATHS) {
            Log.w(TAG, "plugin $pluginId died $deaths times without progress; stopping auto-reattach")
            val error =
                pluginError(
                    PluginError.CODE_UNKNOWN,
                    "Plugin $pluginId stopped repeatedly; retry to reconnect",
                    retryable = true,
                )
            watched.forEach { (id, task) ->
                endTask(id, task)
                updateInstall(id) { it.copy(error = error) }
            }
            return
        }
        scope.launch {
            delay(env.reconnectDelayMs)
            attempt { doReconnectPendingInstalls(onlyPluginIds = setOf(pluginId)) }
                .onFailure { Log.w(TAG, "re-attach failed", it) }
        }
    }

    private fun isPluginEnabledLocked(packageName: String, pluginId: String): Boolean =
        registry.any { it.packageName == packageName && it.pluginId == pluginId && !it.signatureChanged }

    private fun newBroker(gameDir: File, uid: Int): HostFileBroker =
        HostFileBroker(gameDir, uid, env.callingUid, env.opener, env.allocatable)

    private suspend fun replayPendingStart(session: PluginSession, record: InstallRecord) =
        installLock(record.pluginId, record.sourceGameId).withLock {
            val stillValid =
                mutex.withLock {
                    pending[record.installId]?.pendingStart == true &&
                        isPluginEnabledLocked(session.plugin.packageName, record.pluginId)
                }
            if (!stillValid) return@withLock
            val gameDir = File(record.gameDir)
            try {
                withContext(io) {
                    val fresh = !gameDir.isDirectory
                    if (fresh && !gameDir.mkdirs()) {
                        throw PluginException(pluginError(PluginError.CODE_STORAGE, "Cannot create $gameDir"))
                    }
                    if (fresh) tryEnableCasefoldDir(gameDir)
                }
            } catch (e: PluginException) {
                finish(record, null, InstallState.STATUS_FAILED, e.error)
                return@withLock
            }
            val request =
                InstallRequest().apply {
                    sourceGameId = record.sourceGameId
                    variantId = record.variantId
                    installedToken = record.installedToken
                    verify = record.verify
                    locale = env.locale()
                    allowMetered = record.allowMetered
                    opId = record.opId.takeIf { it.isNotEmpty() }
                }
            val broker = newBroker(gameDir, session.plugin.uid)
            val callback = HostInstallCallback(session.plugin.uid, env.callingUid)
            updateInstall(record.installId) { it.copy(error = null) }
            val realInstallId =
                try {
                    session.callWithWatchdog<String?> { it.startInstall(request, broker, callback) }
                        ?.takeIf { it.isNotEmpty() }
                        ?: throw PluginException(
                            pluginError(PluginError.CODE_CORRUPT, "The plugin returned no install id"),
                        )
                } catch (e: Throwable) {
                    broker.revoke()
                    callback.close()
                    if (e is PluginException) {
                        if (e.error.retryable ||
                            e.error.code == PluginError.CODE_NETWORK ||
                            e.error.code == PluginError.CODE_NEEDS_SETUP
                        ) {
                            updateInstall(record.installId) { it.copy(error = it.error ?: e.error) }
                        } else {
                            finish(record, null, InstallState.STATUS_FAILED, e.error)
                        }
                        return@withLock
                    }
                    throw e
                }
            val confirmed = record.copy(installId = realInstallId, pendingStart = false)
            var staleOrDisabled = false
            var duplicate = false
            var cancelReturnedId = false
            withContext(NonCancellable) {
                mutex.withLock {
                    val stillPending = record.installId in pending
                    val stillEnabled = isPluginEnabledLocked(session.plugin.packageName, record.pluginId)
                    val idCollision = realInstallId in pending || synchronized(tasks) { realInstallId in tasks }
                    when {
                        !stillPending || !stillEnabled -> {
                            if (pending.remove(record.installId) != null) saveInstalls()
                            staleOrDisabled = true
                            cancelReturnedId = !idCollision
                        }
                        idCollision -> {
                            pending.remove(record.installId)
                            saveInstalls()
                            duplicate = true
                        }
                        else -> {
                            pending.remove(record.installId)
                            pending[realInstallId] = confirmed
                            saveInstalls()
                        }
                    }
                }
            }
            if (staleOrDisabled) {
                broker.revoke()
                callback.close()
                if (cancelReturnedId) {
                    attempt { session.call { it.controlInstall(realInstallId, InstallAction.CANCEL) } }
                }
                return@withLock
            }
            if (duplicate) {
                broker.revoke()
                callback.close()
                // Never send CANCEL for a colliding installId: it belongs to an existing active install.
                updateInstall(record.installId) {
                    it.copy(
                        status = InstallState.STATUS_FAILED,
                        error = pluginError(PluginError.CODE_CORRUPT, "Install id $realInstallId is already in use"),
                    )
                }
                return@withLock
            }
            val active = confirmed.toActive()
            _installs.update { list ->
                list.filterNot { it.installId == record.installId || it.installId == realInstallId } + active
            }
            startTask(confirmed, session, broker, callback)
        }

    private suspend fun attach(session: PluginSession, record: InstallRecord) = attachLock(record.installId).withLock {
        val stillPending = mutex.withLock { record.installId in pending }
        if (!stillPending) return@withLock
        if (synchronized(tasks) { tasks[record.installId] }?.session?.isAlive == true) return@withLock
        val broker = newBroker(File(record.gameDir), session.plugin.uid)
        val callback = HostInstallCallback(session.plugin.uid, env.callingUid)
        updateInstall(record.installId) { it.copy(error = null) }
        val task = startTask(record, session, broker, callback)
        try {
            session.callWithWatchdog { it.attachInstall(record.installId, broker, callback) }
        } catch (e: PluginException) {
            if (e.error.code == PluginError.CODE_NOT_FOUND) {
                finish(record, task, InstallState.STATUS_FAILED, e.error)
            } else {
                endTask(record.installId, task)
                updateInstall(record.installId) { it.copy(error = it.error ?: e.error) }
            }
        }
    }

    /** Registers the live objects of [record] (replacing and revoking older ones) and applies its events in order. */
    private fun startTask(
        record: InstallRecord,
        session: PluginSession,
        broker: HostFileBroker,
        callback: HostInstallCallback,
    ): InstallTask {
        val task = InstallTask(session, broker, callback)
        synchronized(tasks) { tasks.put(record.installId, task) }?.dispose()
        scope.launch {
            for (event in callback.events) {
                if (task.ended) break
                handle(record, task, event)
            }
        }
        return task
    }

    private suspend fun handle(record: InstallRecord, task: InstallTask, event: InstallEvent) {
        val id = record.installId
        when (event) {
            InstallEvent.ProgressSignal -> {
                val p = task.callback.drainLatestProgress() ?: return
                if (p.installId != null && p.installId != id) return
                var progressed = false
                _installs.update { list ->
                    list.map { item ->
                        if (item.installId != id) {
                            item
                        } else {
                            progressed = p.bytesDone > item.bytesDone || p.filesDone > item.filesDone
                            item.copy(
                                bytesDone = p.bytesDone,
                                bytesTotal = p.bytesTotal,
                                filesDone = p.filesDone,
                                filesTotal = p.filesTotal,
                                speedBps = p.speedBps,
                                etaSeconds = p.etaSeconds,
                            )
                        }
                    }
                }
                if (progressed) reconnectDeaths.remove(record.pluginId)
            }
            is InstallEvent.State -> {
                task.callback.onStateConsumed()
                val s = event.state
                if (s.installId != null && s.installId != id) return
                when (s.status) {
                    InstallState.STATUS_DONE -> {
                        reconnectDeaths.remove(record.pluginId)
                        complete(record, task, s.result)
                    }
                    InstallState.STATUS_FAILED -> {
                        reconnectDeaths.remove(record.pluginId)
                        finish(
                            record,
                            task,
                            InstallState.STATUS_FAILED,
                            s.error ?: pluginError(PluginError.CODE_UNKNOWN, "Install failed"),
                        )
                    }
                    InstallState.STATUS_CANCELLED -> {
                        reconnectDeaths.remove(record.pluginId)
                        finish(record, task, InstallState.STATUS_CANCELLED, null)
                    }
                    else -> updateInstall(id) { it.copy(status = s.status, error = null) }
                }
            }
            InstallEvent.Overflow -> {
                Log.w(TAG, "plugin ${record.pluginId} flooded state callbacks for install $id; terminating")
                finish(
                    record,
                    task,
                    InstallState.STATUS_FAILED,
                    pluginError(PluginError.CODE_CORRUPT, "Plugin flooded install state callbacks"),
                )
                closeSession(task.session)
            }
        }
    }

    private data class RegisteredInstall(
        val gameId: String,
        val launchTargets: List<StoredLaunchTarget>,
        val newlyAdded: Boolean,
        /** The store title the new library entry was named after; null when it kept its name. */
        val title: String? = null,
    )

    /**
     * Whether the library entry still carries a name the host gave it, not the player's: the
     * recorded store title, or (for installs from before it was recorded) a launch option label,
     * the source id or the exe's name.
     */
    private fun ManagedGameRecord.namedAfterStore(title: String): Boolean = storeTitle?.let { it == title }
        ?: (
            title == sourceGameId ||
                launchTargets.any { it.label.trim() == title } ||
                launchTargets.any { File(it.exeRelPath).nameWithoutExtension.equals(title, ignoreCase = true) }
            )

    /** `STATUS_DONE`: revoke broker immediately, validate result, add to library and commit if still pending. */
    private suspend fun complete(record: InstallRecord, task: InstallTask, result: InstallResult?) {
        task.broker.revoke()
        if (task.ended) return
        val registered =
            try {
                register(record, result)
            } catch (e: InstallRejected) {
                finish(record, task, InstallState.STATUS_FAILED, e.error)
                return
            }
        val gameId = registered.gameId
        fun updated(previous: ManagedGameRecord?): ManagedGameRecord = ManagedGameRecord(
            pluginId = record.pluginId,
            sourceGameId = record.sourceGameId,
            variantId = result?.variantId ?: record.variantId,
            buildToken = result?.buildToken.orEmpty(),
            installId = record.installId,
            gameDir = record.gameDir,
            launchTargets = registered.launchTargets,
            selectedLaunchIndex = resolveSelectedIndex(previous, registered.launchTargets),
            compatTier =
            record.compatTier.takeIf { it != CompatTier.UNKNOWN }
                ?: previous?.compatTier
                ?: CompatTier.UNKNOWN,
            compatNote = record.compatNote ?: previous?.compatNote,
            controllerSupport =
            record.controllerSupport.takeIf { it != ControllerSupport.UNKNOWN }
                ?: previous?.controllerSupport
                ?: ControllerSupport.UNKNOWN,
            preferDirectTouch = record.preferDirectTouch || (previous?.preferDirectTouch == true),
            cloudAutoSync = previous?.cloudAutoSync ?: true,
            lastCloudSyncMs = previous?.lastCloudSyncMs ?: 0L,
            lastCloudSyncStatus = previous?.lastCloudSyncStatus ?: -1,
            cloudPendingUpload = previous?.cloudPendingUpload ?: false,
            storeTitle = registered.title ?: previous?.storeTitle,
        )
        val committed =
            mutex.withLock {
                if (record.installId !in pending || task.ended) {
                    false
                } else {
                    val managed = updated(
                        _managedGames.value.values.firstOrNull {
                            it.pluginId == record.pluginId && it.sourceGameId == record.sourceGameId
                        },
                    )
                    val games =
                        _managedGames.value.filterValues {
                            it.pluginId != record.pluginId || it.sourceGameId != record.sourceGameId
                        } + (gameId to managed)
                    withContext(io) { store.writeGames(games) }
                    _managedGames.value = games
                    pending.remove(record.installId)
                    saveInstalls()
                    true
                }
            }
        endTask(record.installId, task)
        attachLocks.remove(record.installId)
        if (!committed) {
            if (registered.newlyAdded) {
                runCatching { library.remove(gameId) }
                    .onFailure { Log.w(TAG, "rollback library.remove($gameId) failed", it) }
            }
            return
        }
        updateInstall(record.installId) { it.copy(status = InstallState.STATUS_DONE, error = null, gameId = gameId) }
    }

    private fun resolveSelectedIndex(previous: ManagedGameRecord?, targets: List<StoredLaunchTarget>): Int {
        if (targets.isEmpty()) return 0
        val prevSelected = previous?.selectedLaunchTarget
        if (prevSelected != null) {
            val exact =
                targets.indexOfFirst {
                    it.exeRelPath.equals(prevSelected.exeRelPath, ignoreCase = true) && it.args == prevSelected.args
                }
            if (exact >= 0) return exact
        }
        return targets.indexOfFirst { it.primary }.takeIf { it >= 0 } ?: 0
    }

    private suspend fun register(record: InstallRecord, result: InstallResult?): RegisteredInstall {
        if (result == null) reject("The plugin reported success without a result")
        val gameDir = File(record.gameDir)
        val targets = result.launchTargets.orEmpty().filterNotNull()
        val primary = targets.firstOrNull { it.primary } ?: targets.firstOrNull()
            ?: reject("The plugin reported no launch target")
        val (exe, storedTargets) =
            withContext(io) {
                try {
                    val sandbox = SandboxPath(gameDir)
                    // Primary target must stay strictly inside the game directory and exist.
                    val primaryWork =
                        primary.workingDirRel?.let { rel ->
                            sandbox.resolveExisting(sandbox.parse(rel, allowRoot = true))?.takeIf { it.isDirectory }
                                ?.let { sandbox.relative(it.canonicalFile) }
                        }
                    val primaryExe =
                        sandbox.resolveExisting(sandbox.parse(primary.exeRelPath.orEmpty()))?.takeIf { it.isFile }
                    val valid = ArrayList<StoredLaunchTarget>()
                    if (primaryExe != null) {
                        valid += StoredLaunchTarget(
                            exeRelPath = sandbox.relative(primaryExe.canonicalFile),
                            workingDirRel = primaryWork,
                            args = checkedArgs(primary.args.orEmpty().filterNotNull()),
                            label = primary.label?.trim().orEmpty(),
                            primary = true,
                        )
                    }
                    // Secondary targets with malformed or escaping paths are logged and skipped
                    // rather than discarding a finished multi-GB install.
                    for (target in targets) {
                        if (target === primary) continue
                        runCatching {
                            val secExe =
                                sandbox.resolveExisting(sandbox.parse(target.exeRelPath.orEmpty()))
                                    ?.takeIf { it.isFile }
                                    ?: return@runCatching
                            val secWork =
                                target.workingDirRel?.let { rel ->
                                    sandbox.resolveExisting(sandbox.parse(rel, allowRoot = true))
                                        ?.takeIf { it.isDirectory }
                                        ?.let { sandbox.relative(it.canonicalFile) }
                                }
                            valid += StoredLaunchTarget(
                                exeRelPath = sandbox.relative(secExe.canonicalFile),
                                workingDirRel = secWork,
                                args = checkedArgs(target.args.orEmpty().filterNotNull()),
                                label = target.label?.trim().orEmpty(),
                                primary = false,
                            )
                        }.onFailure { err ->
                            Log.w(TAG, "ignoring invalid secondary launch target ${target.exeRelPath}: ${err.message}")
                        }
                    }
                    primaryExe to valid
                } catch (_: IllegalArgumentException) {
                    null to emptyList<StoredLaunchTarget>()
                } catch (_: SecurityException) {
                    null to emptyList<StoredLaunchTarget>()
                }
            }
        val resolvedExe = exe ?: reject("Launch target ${primary.exeRelPath} is not a file inside the game directory")
        val existing = _managedGames.value.entries.firstOrNull {
            it.value.pluginId == record.pluginId && it.value.sourceGameId == record.sourceGameId
        }
        if (existing != null) {
            val previous = existing.value.launchTargets.firstOrNull { it.primary }
            val error = if (previous?.exeRelPath == storedTargets.first().exeRelPath &&
                existing.value.gameDir == record.gameDir
            ) {
                library.refresh(existing.key)
            } else {
                setExecutable(existing.key, resolvedExe, gameDir)
            }
            if (error != null) reject(error)
            return RegisteredInstall(existing.key, storedTargets, newlyAdded = false)
        }
        val effectiveAppId = result.steamAppId.takeIf { it > 0L } ?: record.steamAppId.takeIf { it > 0L }
        val (gameId, newlyAdded) =
            when (val added = library.add(resolvedExe, gameDir, effectiveAppId)) {
                is AddResult.Added -> added.game.id to true
                is AddResult.AlreadyAdded -> added.game.id.also { library.refresh(it) } to false
                is AddResult.Rejected -> reject(added.reason)
            }
        val storeTitle = record.title?.trim()?.ifEmpty { null }
        val displayTitle = storeTitle ?: primary.label?.trim()?.ifEmpty { null }
        if (displayTitle != null) {
            library.rename(gameId, displayTitle)
        }
        return RegisteredInstall(gameId, storedTargets, newlyAdded, title = storeTitle)
    }

    private suspend fun finish(record: InstallRecord, task: InstallTask?, status: Int, error: PluginError?) {
        mutex.withLock {
            if (pending.remove(record.installId) != null) saveInstalls()
        }
        task?.let { endTask(record.installId, it) }
        attachLocks.remove(record.installId)
        updateInstall(record.installId) { it.copy(status = status, error = error) }
    }

    private suspend fun forget(active: ActiveInstall, task: InstallTask?) {
        mutex.withLock {
            if (pending.remove(active.installId) != null) saveInstalls()
        }
        task?.let { endTask(active.installId, it) }
        attachLocks.remove(active.installId)
        _installs.update { list -> list.filterNot { it.installId == active.installId } }
        if (_managedGames.value.values.none { it.gameDir == active.gameDir.path }) {
            try {
                withContext(io) { deleteTree(active.gameDir) }
            } catch (e: IOException) {
                Log.w(TAG, "could not delete ${active.gameDir}", e)
            }
        }
    }

    private fun endTask(installId: String, task: InstallTask) {
        synchronized(tasks) { if (tasks[installId] === task) tasks.remove(installId) }
        task.dispose()
    }

    private fun updateInstall(installId: String, transform: (ActiveInstall) -> ActiveInstall) {
        _installs.update { list -> list.map { if (it.installId == installId) transform(it) else it } }
    }

    private fun InstallRecord.toActive(): ActiveInstall = ActiveInstall(
        installId = installId,
        pluginId = pluginId,
        sourceGameId = sourceGameId,
        variantId = variantId,
        gameDir = File(gameDir),
        status = if (paused) InstallState.STATUS_PAUSED else InstallState.STATUS_QUEUED,
        title = title,
        verify = verify,
    )

    private fun isWasmInstall(pluginId: String, installId: String): Boolean = wasmTasks.containsKey(installId) ||
        _plugins.value.any { it.isWasm && it.pluginId == pluginId } ||
        sessions[pluginId]?.isWasm == true

    private suspend fun disableWasmPlugin(pluginId: String, removeInstalledFiles: Boolean) {
        val aidlClaimantActive = mutex.withLock { registry.any { it.pluginId == pluginId && !it.signatureChanged } }
        val activeInstalls = _installs.value.filter { it.pluginId == pluginId && !it.isTerminal }
        for (active in activeInstalls) {
            val task = wasmTasks[active.installId]
            if (task != null) {
                task.paused = false
                task.cancel()
                task.job?.join()
            }
            wasmBackend?.cancelPendingOp(active.installId)
            wasmBackend?.let { backend -> withContext(io) { backend.cleanupOpParts(active.installId) } }
            val record = mutex.withLock { pending[active.installId] }
            if (record != null) finish(record, null, InstallState.STATUS_CANCELLED, null)
        }
        syncDownloadService()
        if (removeInstalledFiles && !aidlClaimantActive) {
            _managedGames.value.filterValues { it.pluginId == pluginId }.keys.forEach { uninstallManagedGame(it) }
        }
        sessions[pluginId]?.takeIf { it.isWasm }?.let(::closeSession)
        withContext(io) {
            runCatching { wasmBackend?.removePlugin(pluginId) }
                .onFailure { Log.w(TAG, "could not remove Wasm plugin $pluginId", it) }
            if (!aidlClaimantActive) {
                runCatching { deleteTree(File(runtimeRoot, safeDirName(pluginId))) }
                    .onFailure { Log.w(TAG, "could not delete runtime dir for $pluginId", it) }
            }
        }
        refresh()
    }

    private suspend fun startWasmInstall(
        plugin: DiscoveredPlugin,
        sourceGameId: String,
        variantId: String,
        verify: Boolean,
        allowMetered: Boolean,
        managed: ManagedGameRecord?,
        gameDir: File,
        effectiveTitle: String?,
        sourceGame: SourceGame?,
    ): ActiveInstall {
        val opId = UUID.randomUUID().toString()
        val record =
            InstallRecord(
                installId = opId,
                pluginId = plugin.pluginId,
                sourceGameId = sourceGameId,
                variantId = variantId,
                installedToken = managed?.buildToken,
                gameDir = gameDir.path,
                startedAt = env.clock(),
                title = effectiveTitle,
                compatTier = sanitizeCompatTier(sourceGame?.compatTier ?: managed?.compatTier ?: CompatTier.UNKNOWN),
                compatNote = sanitizeCompatNote(sourceGame?.compatNote ?: managed?.compatNote),
                controllerSupport =
                sanitizeControllerSupport(
                    sourceGame?.controllerSupport ?: managed?.controllerSupport ?: ControllerSupport.UNKNOWN,
                ),
                preferDirectTouch = sourceGame?.preferDirectTouch ?: managed?.preferDirectTouch ?: false,
                verify = verify,
                opId = opId,
                pendingStart = false,
                allowMetered = allowMetered,
                steamAppId = sourceGame?.steamAppId ?: 0L,
                paused = false,
            )
        mutex.withLock {
            pending[opId] = record
            saveInstalls()
        }
        val active = record.toActive().copy(sourceGame = sourceGame)
        _installs.update { list ->
            list.filterNot {
                it.installId == opId ||
                    (it.isTerminal && it.pluginId == plugin.pluginId && it.sourceGameId == sourceGameId)
            } + active
        }
        launchWasmInstallTask(plugin, record, sourceGame)
        return active
    }

    private fun launchWasmInstallTask(plugin: DiscoveredPlugin, record: InstallRecord, sourceGame: SourceGame?) {
        val backend = wasmBackend ?: return
        val cancelToken = CancelToken()
        val task = WasmInstallTask(pluginId = plugin.pluginId, cancelToken = cancelToken)
        wasmTasks.put(record.installId, task)?.let { previous ->
            previous.cancel()
        }
        syncDownloadService()
        val job =
            scope.launch(io) {
                var installSession: WasmBackedSession? = null
                try {
                    val gameDir = File(record.gameDir)
                    val fresh = !gameDir.isDirectory
                    if (fresh && !gameDir.mkdirs()) {
                        throw PluginException(pluginError(PluginError.CODE_STORAGE, "Cannot create $gameDir"))
                    }
                    if (fresh) tryEnableCasefoldDir(gameDir)
                    if (!backend.partDir.isDirectory) backend.partDir.mkdirs()

                    installSession = backend.openSession(plugin, env.locale())
                    task.session = installSession
                    if (cancelToken.isCancelled()) throw PluginRuntimeException.Cancelled()

                    updateInstall(record.installId) { it.copy(status = InstallState.STATUS_RUNNING, error = null) }
                    syncDownloadService()

                    var lastReportMs = 0L
                    var speedWindowStartMs = env.clock()
                    var speedWindowStartBytes = 0L
                    var smoothedSpeedBps = 0L
                    var lastPhase: TransferPhase? = null
                    val observer =
                        object : TransferObserver {
                            override fun onProgress(progress: TransferProgress) {
                                val now = env.clock()
                                val bytesDone = progress.bytesDone.toLong().coerceAtLeast(0L)
                                val bytesTotal = progress.bytesTotal.toLong().coerceAtLeast(0L)
                                val phaseChanged = progress.phase != lastPhase
                                if (!phaseChanged && now - lastReportMs < WASM_PROGRESS_INTERVAL_MS) return
                                lastReportMs = now
                                lastPhase = progress.phase

                                val elapsedMs = now - speedWindowStartMs
                                if (elapsedMs >= 500L) {
                                    val delta = (bytesDone - speedWindowStartBytes).coerceAtLeast(0L)
                                    val instantBps = (delta * 1000L) / elapsedMs
                                    smoothedSpeedBps =
                                        if (smoothedSpeedBps <= 0L) {
                                            instantBps
                                        } else {
                                            (smoothedSpeedBps * 2 + instantBps) / 3
                                        }
                                    speedWindowStartMs = now
                                    speedWindowStartBytes = bytesDone
                                }
                                val eta =
                                    if (smoothedSpeedBps > 0L && bytesTotal > bytesDone) {
                                        ((bytesTotal - bytesDone) / smoothedSpeedBps).coerceAtMost(
                                            Int.MAX_VALUE.toLong(),
                                        ).toInt()
                                    } else {
                                        -1
                                    }
                                val status =
                                    when (progress.phase) {
                                        TransferPhase.VERIFYING,
                                        TransferPhase.COMMITTING,
                                        -> InstallState.STATUS_VERIFYING
                                        TransferPhase.DOWNLOADING,
                                        TransferPhase.EXTRACTING,
                                        -> InstallState.STATUS_RUNNING
                                    }
                                updateInstall(record.installId) {
                                    if (it.isTerminal || task.paused) {
                                        it
                                    } else {
                                        it.copy(
                                            status = status,
                                            bytesDone = bytesDone,
                                            bytesTotal = bytesTotal,
                                            filesDone = progress.filesDone.toInt().coerceAtLeast(0),
                                            filesTotal = progress.filesTotal.toInt().coerceAtLeast(0),
                                            speedBps = smoothedSpeedBps,
                                            etaSeconds = eta,
                                            error = null,
                                        )
                                    }
                                }
                                syncDownloadService()
                            }

                            override fun onSourceAuthExpired(sourceId: String): TransferSource? = null
                        }

                    val available = runCatching { env.allocatable(gameDir) }.getOrNull()?.takeIf { it > 0L }
                    val request =
                        WasmInstallRequest(
                            opId = record.installId,
                            sourceGameId = record.sourceGameId,
                            variantId = record.variantId,
                            gameDir = record.gameDir,
                            partDir = backend.partDir.path,
                            installedToken = record.installedToken,
                            verify = record.verify,
                            allowMetered = record.allowMetered,
                            limits = WasmBackedSession.defaultTransferLimits(WASM_INSTALL_WORKERS, available),
                        )
                    val outcome = installSession.installGame(request, observer, cancelToken)
                    val installResult = WasmPluginBackend.toInstallResult(outcome, steamAppId = record.steamAppId)
                    completeWasm(record, task, installResult, sourceGame)
                } catch (_: PluginRuntimeException.Cancelled) {
                    handleWasmInstallCancelled(record, task)
                } catch (_: CancellationException) {
                    handleWasmInstallCancelled(record, task)
                } catch (e: PluginRuntimeException) {
                    val mapped = WasmPluginBackend.mapRuntimeException(e)
                    finish(record, null, InstallState.STATUS_FAILED, mapped.error)
                } catch (e: PluginException) {
                    finish(record, null, InstallState.STATUS_FAILED, e.error)
                } catch (e: Exception) {
                    Log.e(TAG, "Wasm install ${record.installId} failed", e)
                    finish(
                        record,
                        null,
                        InstallState.STATUS_FAILED,
                        pluginError(PluginError.CODE_UNKNOWN, e.message ?: e.javaClass.simpleName, retryable = true),
                    )
                } finally {
                    task.session = null
                    installSession?.close()
                    wasmTasks.remove(record.installId, task)
                    syncDownloadService()
                }
            }
        task.job = job
    }

    private suspend fun handleWasmInstallCancelled(record: InstallRecord, task: WasmInstallTask) {
        withContext(NonCancellable) {
            // If this task was already superseded by a resumed replacement, never clobber the active task.
            if (wasmTasks[record.installId] !== task) return@withContext
            if (task.paused) {
                mutex.withLock {
                    pending[record.installId]?.let { existing ->
                        pending[record.installId] = existing.copy(paused = true)
                        saveInstalls()
                    }
                }
                updateInstall(record.installId) {
                    if (it.isTerminal) {
                        it
                    } else {
                        it.copy(status = InstallState.STATUS_PAUSED, speedBps = 0L, etaSeconds = -1, error = null)
                    }
                }
            } else {
                wasmBackend?.cancelPendingOp(record.installId)
                wasmBackend?.let { backend -> withContext(io) { backend.cleanupOpParts(record.installId) } }
                val stillPending = mutex.withLock { record.installId in pending }
                if (stillPending) {
                    finish(record, null, InstallState.STATUS_CANCELLED, null)
                }
            }
        }
    }

    private suspend fun completeWasm(
        record: InstallRecord,
        task: WasmInstallTask,
        result: InstallResult,
        sourceGame: SourceGame?,
    ) {
        if (wasmTasks[record.installId] !== task) return
        if (task.cancelToken.isCancelled()) {
            handleWasmInstallCancelled(record, task)
            return
        }
        val registered =
            try {
                register(record, result)
            } catch (e: InstallRejected) {
                finish(record, null, InstallState.STATUS_FAILED, e.error)
                return
            }
        val gameId = registered.gameId
        val committed =
            mutex.withLock {
                if (record.installId !in pending) {
                    false
                } else {
                    val previous =
                        _managedGames.value.values.firstOrNull {
                            it.pluginId == record.pluginId && it.sourceGameId == record.sourceGameId
                        }
                    val managed =
                        ManagedGameRecord(
                            pluginId = record.pluginId,
                            sourceGameId = record.sourceGameId,
                            variantId = result.variantId ?: record.variantId,
                            buildToken = result.buildToken.orEmpty(),
                            installId = record.installId,
                            gameDir = record.gameDir,
                            launchTargets = registered.launchTargets,
                            selectedLaunchIndex = resolveSelectedIndex(previous, registered.launchTargets),
                            compatTier =
                            record.compatTier.takeIf { it != CompatTier.UNKNOWN }
                                ?: previous?.compatTier
                                ?: CompatTier.UNKNOWN,
                            compatNote = record.compatNote ?: previous?.compatNote,
                            controllerSupport =
                            record.controllerSupport.takeIf { it != ControllerSupport.UNKNOWN }
                                ?: previous?.controllerSupport
                                ?: ControllerSupport.UNKNOWN,
                            preferDirectTouch = record.preferDirectTouch || (previous?.preferDirectTouch == true),
                            cloudAutoSync = previous?.cloudAutoSync ?: true,
                            lastCloudSyncMs = previous?.lastCloudSyncMs ?: 0L,
                            lastCloudSyncStatus = previous?.lastCloudSyncStatus ?: -1,
                            cloudPendingUpload = previous?.cloudPendingUpload ?: false,
                            storeTitle = registered.title ?: previous?.storeTitle,
                        )
                    val games =
                        _managedGames.value.filterValues {
                            it.pluginId != record.pluginId || it.sourceGameId != record.sourceGameId
                        } + (gameId to managed)
                    withContext(io) { store.writeGames(games) }
                    _managedGames.value = games
                    pending.remove(record.installId)
                    saveInstalls()
                    true
                }
            }
        if (!committed) {
            if (registered.newlyAdded) {
                runCatching { library.remove(gameId) }
                    .onFailure { Log.w(TAG, "rollback library.remove($gameId) failed", it) }
            }
            return
        }
        wasmBackend?.let { backend -> withContext(io) { backend.cleanupOpParts(record.installId) } }
        wasmTasks.remove(record.installId, task)
        syncDownloadService()
        updateInstall(record.installId) {
            it.copy(
                status = InstallState.STATUS_DONE,
                speedBps = 0L,
                etaSeconds = -1,
                error = null,
                gameId = gameId,
                sourceGame = sourceGame ?: it.sourceGame,
            )
        }
    }

    private suspend fun applyWasmControlInstall(active: ActiveInstall, action: Int) {
        val id = active.installId
        val task = wasmTasks[id]
        when (action) {
            InstallAction.PAUSE -> {
                if (active.isTerminal) return
                if (task != null) {
                    task.paused = true
                    task.cancel()
                    task.job?.join()
                }
                mutex.withLock {
                    pending[id]?.let { existing ->
                        pending[id] = existing.copy(paused = true)
                        saveInstalls()
                    }
                }
                updateInstall(id) {
                    it.copy(status = InstallState.STATUS_PAUSED, speedBps = 0L, etaSeconds = -1, error = null)
                }
                syncDownloadService()
            }
            InstallAction.RESUME -> {
                if (active.isTerminal) return
                if (task != null) {
                    task.paused = true
                    task.cancel()
                    task.job?.join()
                }
                val plugin =
                    _plugins.value.firstOrNull {
                        it.isWasm && it.pluginId == active.pluginId && it.trust == TrustStatus.Enabled
                    } ?: throw PluginException(unavailable(active.pluginId))
                val record =
                    mutex.withLock {
                        pending[id]?.copy(paused = false)?.also {
                            pending[id] = it
                            saveInstalls()
                        }
                    } ?: return
                updateInstall(id) { it.copy(status = InstallState.STATUS_QUEUED, error = null) }
                launchWasmInstallTask(plugin, record, active.sourceGame)
            }
            InstallAction.CANCEL -> {
                task?.let {
                    it.paused = false
                    it.cancel()
                    it.job?.join()
                }
                wasmBackend?.cancelPendingOp(id)
                wasmBackend?.let { backend -> withContext(io) { backend.cleanupOpParts(id) } }
                val record = mutex.withLock { pending[id] }
                if (record != null) finish(record, null, InstallState.STATUS_CANCELLED, null)
                syncDownloadService()
            }
            InstallAction.FORGET -> {
                task?.let {
                    it.paused = false
                    it.cancel()
                    it.job?.join()
                }
                wasmBackend?.cancelPendingOp(id)
                forget(active, null)
                wasmBackend?.let { backend ->
                    withContext(io) { backend.cleanupOpParts(id) }
                }
                syncDownloadService()
            }
        }
    }

    private suspend fun prepareWasmLaunch(
        plugin: DiscoveredPlugin,
        record: ManagedGameRecord,
        gameDir: File,
        selectedResolved: ResolvedSelectedTarget,
        localeOverride: String?,
    ): PreparedPluginLaunch? = prepareLock(plugin.pluginId).withLock {
        val backend = wasmBackend ?: return@withLock selectedResolved.toDirectLaunch(record)
        val runtimeDir = File(runtimeRoot, safeDirName(record.pluginId))
        withContext(io) {
            if (!runtimeDir.isDirectory && !runtimeDir.mkdirs()) {
                throw PluginException(pluginError(PluginError.CODE_STORAGE, "Cannot create $runtimeDir"))
            }
        }
        val effectiveLocale = localeOverride?.trim()?.takeIf { it.isNotEmpty() } ?: env.locale()
        val cancelToken = CancelToken()
        val noOpObserver =
            object : TransferObserver {
                override fun onProgress(progress: TransferProgress) = Unit
                override fun onSourceAuthExpired(sourceId: String): TransferSource? = null
            }
        val timedOutPlan =
            kotlinx.coroutines.withTimeoutOrNull(WASM_PREPARE_LAUNCH_TIMEOUT_MS) {
                kotlinx.coroutines.suspendCancellableCoroutine<Result<WasmLaunchPlan?>> { continuation ->
                    val activeSession = AtomicReference<WasmBackedSession?>()
                    continuation.invokeOnCancellation {
                        cancelToken.cancel()
                        activeSession.get()?.cancelNetwork()
                    }
                    val dispatcher =
                        (io[kotlin.coroutines.ContinuationInterceptor] as? kotlinx.coroutines.CoroutineDispatcher)
                            ?: Dispatchers.IO
                    dispatcher.dispatch(kotlin.coroutines.EmptyCoroutineContext) {
                        if (!continuation.isActive) return@dispatch
                        val result = runCatching {
                            val prepSession = backend.openSession(plugin, effectiveLocale)
                            activeSession.set(prepSession)
                            try {
                                if (cancelToken.isCancelled()) throw CancellationException("prepareLaunch cancelled")
                                val request =
                                    WasmLaunchPrepareRequest(
                                        opId = null,
                                        sourceGameId = record.sourceGameId,
                                        variantId = record.variantId,
                                        buildToken = record.buildToken,
                                        exeRelPath = selectedResolved.exeRelPath,
                                        workingDirRel = selectedResolved.workingDirRel.ifEmpty { null },
                                        gameDir = gameDir.canonicalFile.path,
                                        gameDosDir = toWineDosPath(gameDir),
                                        runtimeDir = runtimeDir.canonicalFile.path,
                                        runtimeDosDir = toWineDosPath(runtimeDir),
                                        locale = effectiveLocale,
                                        limits = WasmBackedSession.defaultTransferLimits(4, null, maxAttempts = 2),
                                    )
                                prepSession.prepareLaunch(request, noOpObserver, cancelToken)
                            } finally {
                                activeSession.set(null)
                                prepSession.close()
                            }
                        }
                        continuation.resume(result) { _, _, _ -> }
                    }
                }
            }
        if (timedOutPlan == null) {
            cancelToken.cancel()
            Log.w(
                TAG,
                "Wasm prepareLaunch(${plugin.pluginId}) timed out after ${WASM_PREPARE_LAUNCH_TIMEOUT_MS}ms; falling back to direct launch",
            )
            return@withLock selectedResolved.toDirectLaunch(record)
        }
        val plan: WasmLaunchPlan? = timedOutPlan.getOrThrow()
        if (plan == null) {
            return@withLock selectedResolved.toDirectLaunch(record)
        }
        val extras =
            try {
                withContext(io) {
                    val exeFile = File(plan.executablePath).canonicalFile
                    val workFile = File(plan.workingDir).canonicalFile
                    require(exeFile.isFile) { "Launch executable ${plan.executablePath} does not exist" }
                    require(workFile.isDirectory) { "Launch working dir ${plan.workingDir} does not exist" }
                    val envMap = LinkedHashMap<String, String>()
                    val redacted = HashSet<String>()
                    for (entry in plan.env) {
                        val name = entry.name.trim()
                        val value = entry.value
                        if (!VALID_LAUNCH_ENV_NAME.matches(name) || '\u0000' in value) continue
                        if (value.length > MAX_LAUNCH_ENV_VALUE_CHARS) continue
                        if (name !in envMap && envMap.size >= MAX_LAUNCH_ENV_ENTRIES) continue
                        envMap[name] = value
                        if (entry.redacted) redacted += name
                    }
                    val planArgs = checkedArgs(plan.args)
                    val mergedArgs = if (planArgs.isEmpty() && selectedResolved.args.isNotEmpty()) {
                        selectedResolved.args
                    } else {
                        planArgs
                    }
                    LaunchExtras(
                        executableOverride = exeFile,
                        workingDirOverride = workFile,
                        args = mergedArgs,
                        env = envMap,
                        redactedEnvKeys = redacted,
                    )
                }
            } catch (e: Throwable) {
                if (e is SecurityException || e is IllegalArgumentException) {
                    throw PluginException(
                        pluginError(PluginError.CODE_CORRUPT, e.message ?: "Invalid plugin launch plan"),
                        e,
                    )
                }
                throw e
            }
        return@withLock PreparedPluginLaunch(
            sessionId = "",
            pluginId = record.pluginId,
            sourceGameId = record.sourceGameId,
            extras = extras,
            sessionDir = gameDir,
        )
    }

    private fun syncDownloadService() {
        val activeIds = wasmTasks.keys
        if (activeIds.isEmpty()) {
            downloadService.update(activeCount = 0, title = null, bytesDone = 0L, bytesTotal = 0L)
            return
        }
        val running =
            _installs.value.filter {
                it.installId in activeIds && !it.isTerminal && it.status != InstallState.STATUS_PAUSED
            }
        if (running.isEmpty()) {
            downloadService.update(activeCount = 0, title = null, bytesDone = 0L, bytesTotal = 0L)
            return
        }
        val lead = running.first()
        downloadService.update(
            activeCount = running.size,
            title = lead.title ?: lead.sourceGameId,
            bytesDone = running.sumOf { it.bytesDone.coerceAtLeast(0L) },
            bytesTotal = running.sumOf { it.bytesTotal.coerceAtLeast(0L) },
        )
    }

    private class WasmInstallTask(val pluginId: String, val cancelToken: CancelToken) {
        @Volatile var paused: Boolean = false

        @Volatile var session: WasmBackedSession? = null

        @Volatile var job: Job? = null

        fun cancel() {
            cancelToken.cancel()
            session?.cancelNetwork()
            job?.cancel()
        }
    }

    private fun unavailable(pluginId: String): PluginError =
        pluginError(PluginError.CODE_NEEDS_SETUP, "Plugin $pluginId is not enabled or not reachable", retryable = true)

    private inline fun <T> attempt(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: PluginException) {
        Result.failure(e)
    }

    /** The objects handed to the plugin for one start or attach of an install. */
    private class InstallTask(
        val session: PluginSession,
        val broker: HostFileBroker,
        val callback: HostInstallCallback,
    ) {
        @Volatile var ended: Boolean = false

        fun dispose() {
            ended = true
            broker.revoke()
            callback.close()
        }
    }

    private class InstallRejected(val error: PluginError) : Exception(error.userMessage)

    private fun reject(message: String): Nothing = throw InstallRejected(pluginError(PluginError.CODE_CORRUPT, message))

    /** Entry point: [get]. */
    public companion object {
        /** Concurrent data-plane calls (`listGames`, `getGame`, `openArtwork`) allowed per plugin. */
        public const val DATA_PLANE_PERMITS: Int = 4

        /** Concurrent cloud save sync calls allowed across games (isolated from [DATA_PLANE_PERMITS]). */
        public const val CLOUD_SYNC_PERMITS: Int = 2

        internal const val CLOUD_CONFLICT_BACKUP_DIR: String = ".amphora-cloud-conflict"

        /** Consecutive plugin deaths without progress/state before auto-reattach pauses (17 §5.2). */
        internal const val MAX_AUTO_RECONNECT_DEATHS: Int = 3

        private const val PENDING_START_PREFIX: String = "pending:"

        private val VALID_LAUNCH_ENV_NAME = Regex("^[A-Za-z_][A-Za-z0-9_]*$")
        private const val MAX_LAUNCH_ENV_ENTRIES = 64
        private const val MAX_LAUNCH_ENV_VALUE_CHARS = 32 * 1024
        private const val WASM_INSTALL_WORKERS = 6
        private const val WASM_PROGRESS_INTERVAL_MS = 150L
        private const val WASM_PREPARE_LAUNCH_TIMEOUT_MS = 45_000L
        internal fun checkedArgs(args: List<String>): List<String> {
            require(
                args.size <= 128 && args.sumOf { it.length + 1 } <= 32_767 &&
                    args.all { it.length <= 8192 && '\u0000' !in it },
            ) { "Invalid plugin launch arguments" }
            return args
        }

        internal fun allowedRegistryKey(key: String): Boolean {
            if (key.length > 1024 || key.any { it.isISOControl() || it in "/[]" }) return false
            val parts = key.lowercase().split('\\')
            if (parts.first() != "software" ||
                parts.any { it.isBlank() || it != it.trim() || it == "." || it == ".." }
            ) {
                return false
            }
            val index = if (parts.getOrNull(1) == "wow6432node") 2 else 1
            return when (parts.getOrNull(index)) {
                null, "wine", "classes", "policies", "clients", "odbc", "mono", "khronos", "wow6432node" -> false
                "microsoft" -> parts.getOrNull(index + 1) == "microsoft games"
                else -> true
            }
        }
        private const val MAX_COMPAT_NOTE_CHARS = 240
        private const val CASEFOLD_TIMEOUT_MS = 2_000L
        private val CHATTR_BIN = File("/system/bin/chattr")

        private fun sanitizeCompatTier(raw: Int): Int =
            if (raw in CompatTier.UNKNOWN..CompatTier.VERIFIED) raw else CompatTier.UNKNOWN

        private fun sanitizeControllerSupport(raw: Int): Int =
            if (raw in ControllerSupport.UNKNOWN..ControllerSupport.FULL) raw else ControllerSupport.UNKNOWN

        private fun sanitizeCompatNote(raw: String?): String? =
            raw?.trim()?.replace('\u0000', ' ')?.take(MAX_COMPAT_NOTE_CHARS)?.ifEmpty { null }

        private fun tryEnableCasefoldDir(dir: File) {
            if (!dir.isDirectory || !CHATTR_BIN.canExecute()) return
            if (dir.list()?.isNotEmpty() != false) return
            runCatching {
                val devNull = File("/dev/null")
                val proc =
                    ProcessBuilder(CHATTR_BIN.path, "+F", dir.path)
                        .redirectOutput(devNull)
                        .redirectError(devNull)
                        .start()
                if (!proc.waitFor(CASEFOLD_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    proc.destroyForcibly()
                }
            }
        }

        // Holds only the application context, through the platform adapters.
        @SuppressLint("StaticFieldLeak")
        @Volatile
        private var instance: PluginHost? = null

        /** The process-wide instance on [sdk], created on first call. */
        public fun get(context: Context, sdk: AmphoraSdk): PluginHost = instance ?: synchronized(this) {
            instance ?: create(context.applicationContext, sdk).also { instance = it }
        }

        private fun create(app: Context, sdk: AmphoraSdk): PluginHost = PluginHost(
            packages = AndroidPluginPackages(app),
            connector = AndroidPluginConnector(app),
            library = SdkLibraryPort(sdk.library),
            setExecutable = sdk.library::setExecutable,
            store = PluginStore(File(sdk.dataDir, "plugin-host")),
            defaultGamesRoot = File(sdk.dataDir, "games"),
            hostPackage = app.packageName,
            env = HostEnvironment(allocatable = storageAllocatable(app)),
            scope = CoroutineScope(
                SupervisorJob() + Dispatchers.Default +
                    CoroutineExceptionHandler { _, e -> Log.e(TAG, "plugin host failure", e) },
            ),
            io = Dispatchers.IO,
            runtimeRoot = File(sdk.dataDir, "plugin-host/runtime"),
            sessionsRoot = File(app.cacheDir, "plugin-host/sessions"),
            userdataDir = { prefixId -> sdk.prefixes.info(prefixId).userdata },
            isSessionRunning = { sdk.sessions.state.value !is SessionState.Idle },
            wasmBackend = WasmPluginBackend(File(sdk.dataDir, "plugin-host/wasm")),
            downloadService = AndroidWasmDownloadServiceController(app),
        )
    }
}
