package build.amphora.plugin.host

import android.app.PendingIntent
import android.os.ParcelFileDescriptor
import build.amphora.plugin.Capability
import build.amphora.plugin.CatalogPage
import build.amphora.plugin.HostInfo
import build.amphora.plugin.IFileBroker
import build.amphora.plugin.IGameSourcePlugin
import build.amphora.plugin.IInstallCallback
import build.amphora.plugin.ISyncProgress
import build.amphora.plugin.InstallRequest
import build.amphora.plugin.InstallResult
import build.amphora.plugin.InstallState
import build.amphora.plugin.LaunchPlan
import build.amphora.plugin.LaunchPrepareRequest
import build.amphora.plugin.LaunchTargetSpec
import build.amphora.plugin.PluginInfo
import build.amphora.plugin.SourceGame
import build.amphora.plugin.SyncRequest
import build.amphora.plugin.SyncResult
import build.amphora.plugin.SyncStatus
import build.amphora.plugin.host.internal.HostEnvironment
import build.amphora.plugin.host.internal.LibraryPort
import build.amphora.plugin.host.internal.PluginConnection
import build.amphora.plugin.host.internal.PluginConnector
import build.amphora.plugin.host.internal.PluginPackage
import build.amphora.plugin.host.internal.PluginPackages
import build.amphora.plugin.host.internal.PluginStore
import build.amphora.plugin.host.internal.PluginTrust
import build.amphora.sdk.library.AddResult
import build.amphora.sdk.library.Game
import build.amphora.sdk.library.PeArch
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

internal const val PLUGIN_ID = "test.plugin"
internal const val PLUGIN_PKG = "com.example.plugin"
internal const val PLUGIN_SVC = "com.example.plugin.Service"
internal const val PLUGIN_UID = 10_123
internal const val OTHER_UID = 10_999
internal val CERT: String = PluginTrust.sha256Hex("plugin cert".encodeToByteArray())
internal val OTHER_CERT: String = PluginTrust.sha256Hex("attacker cert".encodeToByteArray())

internal const val WRITE_CREATE = ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE

/** Stands in for ParcelFileDescriptor.open on the JVM: creates/checks the file and records it. */
internal class RecordingOpener : (File, Int) -> ParcelFileDescriptor {
    val opened = CopyOnWriteArrayList<File>()

    override fun invoke(file: File, mode: Int): ParcelFileDescriptor {
        if (mode and ParcelFileDescriptor.MODE_CREATE != 0 && !file.exists()) file.createNewFile()
        if (!file.isFile) throw FileNotFoundException(file.path)
        opened += file
        return ParcelFileDescriptor(null as ParcelFileDescriptor?)
    }
}

internal fun pluginPackage(
    pkg: String = PLUGIN_PKG,
    pluginId: String? = PLUGIN_ID,
    uid: Int = PLUGIN_UID,
    apiVersion: Int = 1,
    exported: Boolean = true,
    certs: List<String> = listOf(CERT),
    serviceName: String = "$pkg.Service",
): PluginPackage = PluginPackage(
    packageName = pkg,
    serviceName = serviceName,
    uid = uid,
    exported = exported,
    apiVersion = apiVersion,
    pluginId = pluginId,
    displayName = "Fake ${pluginId ?: pkg}",
    homepage = "https://example.com",
    certSha256 = certs,
)

internal class FakePackages(vararg packages: PluginPackage) : PluginPackages {
    val found = CopyOnWriteArrayList(packages.toList())

    /** Certificates each package is currently signed with. */
    val signers = ConcurrentHashMap<String, Set<String>>().apply {
        packages.forEach { put(it.packageName, it.certSha256.toSet()) }
    }

    override fun query(): List<PluginPackage> = found.toList()

    override fun hasSigningCertificate(packageName: String, sha256: ByteArray): Boolean =
        signers[packageName].orEmpty().contains(sha256.joinToString("") { "%02x".format(it) })
}

internal class FakeConnector(private val plugins: Map<String, IGameSourcePlugin>) : PluginConnector {
    val binds = CopyOnWriteArrayList<String>()
    val boundComponents = CopyOnWriteArrayList<String>()
    val unbinds = AtomicInteger()
    private val deaths = ConcurrentHashMap<String, () -> Unit>()

    override suspend fun bind(packageName: String, serviceName: String, onDied: () -> Unit): PluginConnection? {
        val component = "$packageName/$serviceName"
        binds += packageName
        boundComponents += component
        val plugin = plugins[component] ?: plugins[packageName] ?: return null
        deaths[packageName] = onDied
        return PluginConnection(plugin) { unbinds.incrementAndGet() }
    }

    /** Simulates the plugin process dying (DeathRecipient). */
    fun kill(packageName: String) {
        deaths.remove(packageName)?.invoke()
    }
}

internal class FakeLibrary : LibraryPort {
    data class Add(val exe: File, val rootDir: File, val detectedAppId: Long?)

    val added = CopyOnWriteArrayList<Add>()
    val retargeted = ConcurrentHashMap<String, File>()
    val removed = CopyOnWriteArrayList<String>()
    val renamed = ConcurrentHashMap<String, String>()
    var rejectWith: String? = null
    var onAdd: (suspend () -> Unit)? = null

    override suspend fun add(exe: File, rootDir: File, detectedAppId: Long?): AddResult {
        onAdd?.invoke()
        rejectWith?.let { return AddResult.Rejected(it) }
        added += Add(exe, rootDir, detectedAppId)
        val game = Game(
            id = "game${added.size}",
            title = exe.nameWithoutExtension,
            exePath = exe.path,
            exeSha256 = "",
            exeSize = exe.length(),
            arch = PeArch.X64,
            addedAt = 0,
            rootPath = rootDir.path,
        )
        titles[game.id] = game.title
        return AddResult.Added(game)
    }

    override suspend fun remove(id: String): String? {
        removed += id
        return null
    }

    override suspend fun refresh(id: String): String? = null

    val titles = ConcurrentHashMap<String, String>()

    override suspend fun rename(id: String, title: String): String? {
        renamed[id] = title
        titles[id] = title
        return null
    }

    override fun title(id: String): String? = titles[id]
}

/** An in-process plugin: records calls, keeps the host's brokers/callbacks, replays terminal states. */
internal class FakePlugin(var pluginId: String = PLUGIN_ID) : IGameSourcePlugin.Stub() {
    val calls = CopyOnWriteArrayList<String>()
    val hosts = CopyOnWriteArrayList<HostInfo>()
    var capabilities = Capability.CATALOG or Capability.INSTALL
    var setupIntent: PendingIntent? = null
    var page: CatalogPage = CatalogPage().apply { games = emptyList() }
    var dataGate: CountDownLatch? = null
    val activeData = AtomicInteger()
    val maxData = AtomicInteger()
    val requests = CopyOnWriteArrayList<InstallRequest>()
    val brokers = ConcurrentHashMap<String, IFileBroker>()
    val callbacks = ConcurrentHashMap<String, IInstallCallback>()
    val terminal = ConcurrentHashMap<String, InstallState>()
    var onAttach: ((String) -> Unit)? = null
    var onStartInstall: ((InstallRequest) -> Unit)? = null
    var onHandshake: (() -> Unit)? = null
    var onPrepareLaunch: ((LaunchPrepareRequest, IFileBroker, IFileBroker) -> LaunchPlan?)? = null
    var onSyncSaves: ((SyncRequest, IFileBroker, ISyncProgress?) -> SyncResult)? = null
    var fixedInstallId: String? = null
    private val nextId = AtomicInteger()
    private val opIds = ConcurrentHashMap<String, String>()

    override fun handshake(host: HostInfo): PluginInfo {
        calls += "handshake"
        hosts += host
        onHandshake?.invoke()
        return PluginInfo().apply {
            pluginId = this@FakePlugin.pluginId
            displayName = "Fake"
            implVersion = "1.0"
            capabilities = this@FakePlugin.capabilities
            state = PluginInfo.STATE_READY
            setupIntent = this@FakePlugin.setupIntent
        }
    }

    override fun listGames(pageToken: String?, pageSize: Int): CatalogPage = data("list($pageToken,$pageSize)") { page }

    override fun searchGames(query: String, pageToken: String?, pageSize: Int): CatalogPage =
        data("search($query,$pageToken,$pageSize)") { page }

    override fun listFeedGames(feedId: String, pageToken: String?, pageSize: Int): CatalogPage =
        data("feed($feedId,$pageToken,$pageSize)") { page }

    override fun getGame(sourceGameId: String): SourceGame? = data("get($sourceGameId)") { null }

    override fun openArtwork(sourceGameId: String, kind: String): ParcelFileDescriptor? =
        data("artwork($sourceGameId,$kind)") { null }

    private fun <T> data(call: String, block: () -> T): T {
        val now = activeData.incrementAndGet()
        maxData.accumulateAndGet(now, ::maxOf)
        try {
            dataGate?.await(10, TimeUnit.SECONDS)
            calls += call
            return block()
        } finally {
            activeData.decrementAndGet()
        }
    }

    override fun startInstall(req: InstallRequest, sink: IFileBroker, cb: IInstallCallback): String {
        onStartInstall?.invoke(req)
        val opId = req.opId?.takeIf { it.isNotEmpty() }
        val existingId = opId?.let { opIds[it] }
        val id =
            existingId
                ?: fixedInstallId
                ?: "install-${nextId.incrementAndGet()}"
        if (opId != null && existingId == null) opIds[opId] = id
        calls += "start(${req.sourceGameId},${req.variantId},${req.installedToken})"
        requests += req
        brokers[id] = sink
        callbacks[id] = cb
        // Reported before the install id is returned: the host must not lose it.
        cb.onState(terminal[id] ?: state(id, InstallState.STATUS_RUNNING))
        return id
    }

    override fun attachInstall(installId: String, sink: IFileBroker, cb: IInstallCallback) {
        calls += "attach($installId)"
        onAttach?.invoke(installId)
        if (!brokers.containsKey(installId)) throw IllegalStateException("[plugin-error:5:0] Unknown install")
        brokers[installId] = sink
        callbacks[installId] = cb
        cb.onState(terminal[installId] ?: state(installId, InstallState.STATUS_RUNNING))
    }

    override fun controlInstall(installId: String, action: Int) {
        calls += "control($installId,$action)"
    }

    override fun prepareLaunch(
        req: LaunchPrepareRequest,
        runtimeDir: IFileBroker,
        sessionDir: IFileBroker,
    ): LaunchPlan? {
        calls += "prepareLaunch(${req.sessionId},${req.sourceGameId})"
        return onPrepareLaunch?.invoke(req, runtimeDir, sessionDir)
    }

    override fun notifySessionEnded(sessionId: String, sourceGameId: String) {
        calls += "notifySessionEnded($sessionId,$sourceGameId)"
    }

    override fun syncSaves(req: SyncRequest, saves: IFileBroker, progress: ISyncProgress?): SyncResult {
        calls += "syncSaves(${req.sourceGameId},${req.direction},${req.resolution})"
        return onSyncSaves?.invoke(req, saves, progress)
            ?: SyncResult().apply { status = SyncStatus.SKIPPED_UNSUPPORTED }
    }

    /** Writes [writeRel] through the current broker and records DONE; [deliver] sends it to the host now. */
    fun finish(
        installId: String,
        exeRel: String = "game/bin/game.exe",
        writeRel: String = "Game/Bin/Game.exe",
        deliver: Boolean = true,
        secondaryTargets: List<LaunchTargetSpec> = emptyList(),
    ) {
        brokers.getValue(installId).open(writeRel, WRITE_CREATE)
        val result = InstallResult().apply {
            this.installId = installId
            sourceGameId = "game-1"
            variantId = "windows"
            buildToken = "build-7"
            steamAppId = 480
            launchTargets = listOf(
                LaunchTargetSpec().apply {
                    exeRelPath = exeRel
                    label = "Play"
                    args = emptyArray()
                    primary = true
                },
            ) + secondaryTargets
        }
        val done = state(installId, InstallState.STATUS_DONE).apply { this.result = result }
        terminal[installId] = done
        if (deliver) callbacks.getValue(installId).onState(done)
    }
}

internal fun state(installId: String, status: Int): InstallState = InstallState().apply {
    this.installId = installId
    this.status = status
}

/** A PendingIntent instance without the framework (the JVM android.jar cannot create one). */
internal fun fakePendingIntent(): PendingIntent {
    val unsafeClass = Class.forName("sun.misc.Unsafe")
    val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
    return unsafeClass.getMethod("allocateInstance", Class::class.java)
        .invoke(unsafe, PendingIntent::class.java) as PendingIntent
}

/** A host on fakes under [dir]; cancel [scope] to simulate the host process dying. */
internal class HostFixture(
    val dir: File,
    val plugin: FakePlugin = FakePlugin(),
    val packages: FakePackages = FakePackages(pluginPackage()),
    val library: FakeLibrary = FakeLibrary(),
    creatorUid: (PendingIntent) -> Int = { PLUGIN_UID },
    extraPlugins: Map<String, IGameSourcePlugin> = emptyMap(),
    handshakeTimeoutMs: Long = 15_000L,
    controlTimeoutMs: Long = 30_000L,
    isSessionRunning: () -> Boolean = { false },
) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val connector = FakeConnector(mapOf(PLUGIN_PKG to plugin) + extraPlugins)
    val opener = RecordingOpener()
    val store = PluginStore(File(dir, "plugin-host"))
    val gamesRoot = File(dir, "games")
    val runtimeRoot = File(dir, "plugin-host/runtime")
    val userdataRoot = File(dir, "userdata")
    val host = PluginHost(
        packages = packages,
        connector = connector,
        library = library,
        setExecutable = { id, exe, _ ->
            library.retargeted[id] = exe
            library.rejectWith
        },
        store = store,
        defaultGamesRoot = gamesRoot,
        hostPackage = "build.amphora.test",
        env = HostEnvironment(
            callingUid = { PLUGIN_UID },
            opener = opener,
            allocatable = { 42L },
            creatorUid = creatorUid,
            clock = { 1_000L },
            locale = { "en-US" },
            reconnectDelayMs = 10L,
            handshakeTimeoutMs = handshakeTimeoutMs,
            controlTimeoutMs = controlTimeoutMs,
        ),
        scope = scope,
        io = Dispatchers.IO,
        runtimeRoot = runtimeRoot,
        userdataDir = { prefixId -> File(userdataRoot, prefixId) },
        isSessionRunning = isSessionRunning,
    )
}

internal suspend fun <T> StateFlow<T>.await(predicate: (T) -> Boolean): T = withTimeout(5_000) { first(predicate) }
