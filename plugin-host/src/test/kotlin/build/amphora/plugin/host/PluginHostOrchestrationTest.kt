package build.amphora.plugin.host

import build.amphora.plugin.Capability
import build.amphora.plugin.CatalogPage
import build.amphora.plugin.CompatTier
import build.amphora.plugin.ControllerSupport
import build.amphora.plugin.InstallAction
import build.amphora.plugin.InstallProgress
import build.amphora.plugin.InstallState
import build.amphora.plugin.LaunchTargetSpec
import build.amphora.plugin.PluginContract
import build.amphora.plugin.PluginError
import build.amphora.plugin.PluginException
import build.amphora.plugin.SourceGame
import build.amphora.plugin.UnsupportedCapabilityException
import build.amphora.plugin.host.internal.HostInstallCallback
import build.amphora.plugin.host.internal.InstallEvent
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginHostOrchestrationTest {
    @get:Rule val tmp = TemporaryFolder()

    private val fixtures = mutableListOf<HostFixture>()

    @After
    fun tearDown() {
        fixtures.forEach { it.scope.cancel() }
    }

    private suspend fun enabledFixture(
        plugin: FakePlugin = FakePlugin(),
        library: FakeLibrary = FakeLibrary(),
        creatorUid: (android.app.PendingIntent) -> Int = { PLUGIN_UID },
    ): HostFixture = HostFixture(tmp.root, plugin = plugin, library = library, creatorUid = creatorUid)
        .also { fixtures += it }
        .also { it.host.enable(PLUGIN_PKG, CERT) }

    private val HostFixture.gameDir: File get() = File(gamesRoot, "$PLUGIN_ID/game-1")

    private suspend fun HostFixture.awaitStatus(installId: String, status: Int): ActiveInstall =
        host.installs.await { list -> list.any { it.installId == installId && it.status == status } }
            .first { it.installId == installId }

    @Test
    fun `connect binds by explicit component, handshakes and reuses the session`() = runBlocking<Unit> {
        val f = enabledFixture()
        val session = f.host.connect(PLUGIN_ID)!!
        assertSame(session, f.host.connect(PLUGIN_ID))
        assertEquals(listOf(PLUGIN_PKG), f.connector.binds)
        assertEquals(PLUGIN_ID, session.state.value.info.pluginId)
        assertFalse(session.state.value.needsSetup)
        val hostInfo = f.plugin.hosts.single()
        assertEquals("build.amphora.test", hostInfo.hostPackage)
        assertEquals(PluginContract.API_VERSION, hostInfo.hostApiVersion)
        assertEquals("en-US", hostInfo.locale)

        // A dead plugin process drops the session; the next connect binds afresh.
        f.connector.kill(PLUGIN_PKG)
        assertFalse(session.isAlive)
        val second = f.host.connect(PLUGIN_ID)!!
        assertTrue(second !== session)
        assertEquals(listOf(PLUGIN_PKG, PLUGIN_PKG), f.connector.binds)
    }

    @Test
    fun `connect refuses disabled plugins and spoofed plugin ids`() = runBlocking<Unit> {
        val plugin = FakePlugin(pluginId = "someone.else")
        val f = HostFixture(tmp.root, plugin = plugin).also { fixtures += it }
        assertNull(f.host.connect(PLUGIN_ID))
        assertTrue(f.connector.binds.isEmpty())

        f.host.enable(PLUGIN_PKG, CERT)
        val e = assertThrows(PluginException::class.java) { runBlocking { f.host.connect(PLUGIN_ID) } }
        assertEquals(PluginError.CODE_UNSUPPORTED, e.error.code)
        assertEquals(1, f.connector.unbinds.get())
    }

    @Test
    fun `a setupIntent created by another app is dropped`() = runBlocking<Unit> {
        val plugin = FakePlugin().apply { setupIntent = fakePendingIntent() }
        val f = enabledFixture(plugin, creatorUid = { OTHER_UID })
        val state = f.host.connect(PLUGIN_ID)!!.state.value
        assertTrue(state.setupIntentRejected)
        assertNull(state.info.setupIntent)
    }

    @Test
    fun `data-plane calls are limited to four per plugin while control calls proceed`() = runBlocking<Unit> {
        val gate = CountDownLatch(1)
        val plugin = FakePlugin().apply { dataGate = gate }
        val f = enabledFixture(plugin)
        val session = f.host.connect(PLUGIN_ID)!!

        val calls = (0 until 10).map { i ->
            async(Dispatchers.Default) {
                when (i % 3) {
                    0 -> session.listGames()
                    1 -> session.getGame("g$i")
                    else -> session.openArtwork("g$i", "cover")
                }
            }
        }
        withTimeout(5_000) { while (plugin.activeData.get() < PluginHost.DATA_PLANE_PERMITS) delay(10) }
        delay(200)
        assertEquals(PluginHost.DATA_PLANE_PERMITS, plugin.activeData.get())

        // The handshake is control-plane: it is not queued behind the saturated data plane.
        withTimeout(2_000) { session.handshake() }
        assertEquals(2, plugin.calls.count { it == "handshake" })

        gate.countDown()
        calls.awaitAll()
        assertEquals(PluginHost.DATA_PLANE_PERMITS, plugin.maxData.get())
        assertEquals(10, plugin.calls.count { !it.startsWith("handshake") })
    }

    @Test
    fun `listGames clamps pageSize and rejects oversized pages`() = runBlocking<Unit> {
        val plugin = FakePlugin()
        val f = enabledFixture(plugin)
        val session = f.host.connect(PLUGIN_ID)!!
        session.listGames(pageToken = "t", pageSize = 500)
        assertEquals("list(t,${PluginContract.MAX_PAGE_SIZE})", plugin.calls.last())

        plugin.page = CatalogPage().apply {
            games = (0 until 40).map { i ->
                SourceGame().apply {
                    sourceGameId = "g$i"
                    title = "T".repeat(1_000)
                    variants = emptyList()
                }
            }
        }
        val e = assertThrows(PluginException::class.java) { runBlocking { session.listGames() } }
        assertEquals(PluginError.CODE_CORRUPT, e.error.code)

        // Remote errors keep their code; missing capabilities are caught on the host side.
        plugin.capabilities = Capability.INSTALL
        session.handshake()
        assertThrows(UnsupportedCapabilityException::class.java) { runBlocking { session.listGames() } }
    }

    @Test
    fun `startInstall to STATUS_DONE registers the game and records games json`() = runBlocking<Unit> {
        val library = FakeLibrary()
        val plugin = FakePlugin()
        val f = enabledFixture(plugin, library)

        val active = f.host.install(PLUGIN_ID, "game-1", "windows")
        assertEquals(f.gameDir, active.gameDir)
        assertTrue(f.gameDir.isDirectory)
        assertEquals("start(game-1,windows,null)", plugin.calls.last())
        val id = active.installId
        // RUNNING was reported before startInstall returned; it is not lost.
        f.awaitStatus(id, InstallState.STATUS_RUNNING)
        assertEquals(listOf(id), f.store.readInstalls().map { it.installId })
        // Same game again while pending: the running install is returned, not a second one.
        assertEquals(id, f.host.install(PLUGIN_ID, "game-1", "windows").installId)

        plugin.finish(id, exeRel = "game/BIN/game.EXE")
        val done = f.awaitStatus(id, InstallState.STATUS_DONE)
        val gameId = done.gameId!!

        val add = library.added.single()
        assertTrue(Files.isSameFile(File(f.gameDir, "Game/Bin/Game.exe").toPath(), add.exe.toPath()))
        assertEquals(f.gameDir, add.rootDir)
        assertEquals(480L, add.detectedAppId)

        val record =
            ManagedGameRecord(
                PLUGIN_ID,
                "game-1",
                "windows",
                "build-7",
                id,
                f.gameDir.path,
                launchTargets = listOf(StoredLaunchTarget("Game/Bin/Game.exe", label = "Play", primary = true)),
            )
        assertEquals(mapOf(gameId to record), f.host.managedGames.value)
        assertEquals(mapOf(gameId to record), f.store.readGames())
        assertTrue(f.store.readInstalls().isEmpty())

        // The install's broker is revoked once it is done.
        assertThrows(SecurityException::class.java) { plugin.brokers.getValue(id).stat("") }

        // Installing again converges in place with the recorded build token.
        f.host.install(PLUGIN_ID, "game-1", "windows")
        assertEquals("start(game-1,windows,build-7)", plugin.calls.last())
    }

    @Test
    fun `a launch target outside the game directory fails the install`() = runBlocking<Unit> {
        val library = FakeLibrary()
        val plugin = FakePlugin()
        val f = enabledFixture(plugin, library)
        val id = f.host.install(PLUGIN_ID, "game-1", "windows").installId
        plugin.finish(id, exeRel = "../../escape.exe")
        val failed = f.awaitStatus(id, InstallState.STATUS_FAILED)
        assertEquals(PluginError.CODE_CORRUPT, failed.error?.code)
        assertTrue(library.added.isEmpty())
        assertTrue(f.store.readGames().isEmpty())
        assertTrue(f.store.readInstalls().isEmpty())
    }

    @Test
    fun `malformed secondary launch targets are ignored when the primary target is valid`() = runBlocking<Unit> {
        val library = FakeLibrary()
        val plugin = FakePlugin()
        val f = enabledFixture(plugin, library)
        val id = f.host.install(PLUGIN_ID, "game-1", "windows").installId
        plugin.finish(
            id,
            secondaryTargets = listOf(
                LaunchTargetSpec().apply {
                    exeRelPath = "tools\\config.exe"
                    workingDirRel = "..\\outside"
                    label = "Config"
                    args = emptyArray()
                    primary = false
                },
            ),
        )
        val done = f.awaitStatus(id, InstallState.STATUS_DONE)
        assertTrue(done.gameId != null)
        assertEquals(1, library.added.size)
    }

    @Test
    fun `attachInstall replays a completion missed while the host was dead`() = runBlocking<Unit> {
        val plugin = FakePlugin()
        val first = enabledFixture(plugin)
        val id = first.host.install(PLUGIN_ID, "game-1", "windows").installId
        first.awaitStatus(id, InstallState.STATUS_RUNNING)

        // The host process dies; the plugin finishes meanwhile and keeps the terminal state.
        first.scope.cancel()
        plugin.finish(id, deliver = false)

        val library = FakeLibrary()
        val second = HostFixture(tmp.root, plugin = plugin, library = library).also { fixtures += it }
        assertEquals(listOf(id), second.host.installs.await { it.isNotEmpty() }.map { it.installId })
        second.host.reconnectPendingInstalls()
        assertEquals("attach($id)", plugin.calls.last())

        val done = second.awaitStatus(id, InstallState.STATUS_DONE)
        assertEquals(1, library.added.size)
        assertEquals(setOf(done.gameId), second.store.readGames().keys)
        assertTrue(second.store.readInstalls().isEmpty())
    }

    @Test
    fun `attachInstall resumes an unfinished install, and a forgotten one fails`() = runBlocking<Unit> {
        val plugin = FakePlugin()
        val first = enabledFixture(plugin)
        val id = first.host.install(PLUGIN_ID, "game-1", "windows").installId
        val lost = first.host.install(PLUGIN_ID, "game-2", "windows").installId
        first.scope.cancel()
        plugin.brokers.remove(lost)

        val second = HostFixture(tmp.root, plugin = plugin).also { fixtures += it }
        second.host.reconnectPendingInstalls()
        second.awaitStatus(id, InstallState.STATUS_RUNNING)
        val failed = second.awaitStatus(lost, InstallState.STATUS_FAILED)
        assertEquals(PluginError.CODE_NOT_FOUND, failed.error?.code)
        assertEquals(listOf(id), second.store.readInstalls().map { it.installId })

        // The new broker works; completing through it registers the game.
        plugin.finish(id)
        second.awaitStatus(id, InstallState.STATUS_DONE)
    }

    @Test
    fun `a plugin death re-attaches pending installs on a fresh bind`() = runBlocking<Unit> {
        val plugin = FakePlugin()
        val f = enabledFixture(plugin)
        val id = f.host.install(PLUGIN_ID, "game-1", "windows").installId
        val oldBroker = plugin.brokers.getValue(id)
        f.connector.kill(PLUGIN_PKG)

        withTimeout(5_000) { while ("attach($id)" !in plugin.calls) delay(10) }
        assertEquals(2, f.connector.binds.size)
        assertThrows(SecurityException::class.java) { oldBroker.stat("") }
        plugin.finish(id)
        f.awaitStatus(id, InstallState.STATUS_DONE)
    }

    @Test
    fun `CANCEL revokes the broker and tells the plugin`() = runBlocking<Unit> {
        val plugin = FakePlugin()
        val f = enabledFixture(plugin)
        val id = f.host.install(PLUGIN_ID, "game-1", "windows").installId
        val broker = plugin.brokers.getValue(id)
        broker.open("Data/a.pak", WRITE_CREATE)

        f.host.controlInstall(id, InstallAction.CANCEL)
        assertTrue("control($id,${InstallAction.CANCEL})" in plugin.calls)
        val e = assertThrows(SecurityException::class.java) { broker.open("Data/b.pak", WRITE_CREATE) }
        assertEquals("FileBroker revoked", e.message)
        f.awaitStatus(id, InstallState.STATUS_CANCELLED)
        assertTrue(f.store.readInstalls().isEmpty())

        // FORGET drops it and removes the partial directory nobody owns.
        f.host.controlInstall(id, InstallAction.FORGET)
        assertTrue("control($id,${InstallAction.FORGET})" in plugin.calls)
        assertTrue(f.host.installs.value.isEmpty())
        assertFalse(f.gameDir.exists())
    }

    @Test
    fun `PAUSE and RESUME are forwarded`() = runBlocking<Unit> {
        val plugin = FakePlugin()
        val f = enabledFixture(plugin)
        val id = f.host.install(PLUGIN_ID, "game-1", "windows").installId
        f.host.controlInstall(id, InstallAction.PAUSE)
        f.host.controlInstall(id, InstallAction.RESUME)
        assertEquals(
            listOf("control($id,${InstallAction.PAUSE})", "control($id,${InstallAction.RESUME})"),
            plugin.calls.takeLast(2),
        )
        assertThrows(IllegalArgumentException::class.java) { runBlocking { f.host.controlInstall(id, 99) } }
    }

    @Test
    fun `uninstallManagedGame deletes files, the library entry and games json, then FORGETs`() = runBlocking<Unit> {
        val library = FakeLibrary()
        val plugin = FakePlugin()
        val f = enabledFixture(plugin, library)
        val id = f.host.install(PLUGIN_ID, "game-1", "windows").installId
        plugin.finish(id)
        val gameId = f.awaitStatus(id, InstallState.STATUS_DONE).gameId!!
        assertTrue(File(f.gameDir, "Game/Bin/Game.exe").isFile)

        assertNull(f.host.uninstallManagedGame(gameId))
        assertFalse(f.gameDir.exists())
        assertEquals(listOf(gameId), library.removed)
        assertTrue(f.host.managedGames.value.isEmpty())
        assertTrue(f.store.readGames().isEmpty())
        assertEquals("control($id,${InstallAction.FORGET})", plugin.calls.last())
    }

    @Test
    fun `updating a game with a renamed primary exe keeps the previous library entry and prefix`() = runBlocking<Unit> {
        val library = FakeLibrary()
        val plugin = FakePlugin()
        val f = enabledFixture(plugin, library)

        val firstId = f.host.install(PLUGIN_ID, "game-1", "windows").installId
        plugin.finish(firstId, exeRel = "Game-1.2.exe", writeRel = "Game-1.2.exe")
        val firstGameId = f.awaitStatus(firstId, InstallState.STATUS_DONE).gameId!!

        val secondId = f.host.install(PLUGIN_ID, "game-1", "windows").installId
        f.host.setCloudAutoSync(firstGameId, false)
        plugin.finish(secondId, exeRel = "Game-1.3.exe", writeRel = "Game-1.3.exe")
        val secondGameId = f.awaitStatus(secondId, InstallState.STATUS_DONE).gameId!!

        assertEquals(firstGameId, secondGameId)
        assertEquals(1, library.added.size)
        assertEquals("Game-1.3.exe", library.retargeted.getValue(firstGameId).name)
        val record = f.store.readGames().getValue(firstGameId)
        assertFalse(record.cloudAutoSync)
        assertEquals("Game-1.3.exe", record.launchTargets.single().exeRelPath)
        assertTrue(library.removed.isEmpty())
        assertEquals(setOf(secondGameId), f.host.managedGames.value.keys)
    }

    @Test
    fun `cold host load preserves scratch until matching cleanup`() = runBlocking<Unit> {
        val id = java.util.UUID.randomUUID().toString()
        val scratch = File(tmp.root, "plugin-host/sessions/$id/live").apply {
            parentFile!!.mkdirs()
            writeText("needed")
        }
        val f = enabledFixture()
        assertTrue(scratch.isFile)
        f.host.cleanupLaunch(id, PLUGIN_ID, "game-1")
        assertFalse(scratch.exists())
    }

    @Test
    fun `launch limits admit vendor keys but refuse system trees and malformed arguments`() {
        assertTrue(PluginHost.allowedRegistryKey("Software\\Wow6432Node\\Vendor\\Game"))
        assertFalse(PluginHost.allowedRegistryKey("Software\\WoW6432Node\\Wine\\Drivers"))
        assertFalse(PluginHost.allowedRegistryKey("Software\\Microsoft\\Windows\\CurrentVersion\\Run"))
        assertFalse(PluginHost.allowedRegistryKey("System\\Vendor"))
        assertThrows(IllegalArgumentException::class.java) { PluginHost.checkedArgs(List(129) { "a" }) }
        assertThrows(IllegalArgumentException::class.java) { PluginHost.checkedArgs(listOf("a\u0000b")) }
    }

    @Test
    fun `hung data calls release the shared permits before Binder returns`() = runBlocking<Unit> {
        val f = HostFixture(tmp.root, controlTimeoutMs = 200L).also { fixtures += it }
        f.host.enable(PLUGIN_PKG, CERT)
        val session = f.host.connect(PLUGIN_ID)!!
        val release = CountDownLatch(1)
        try {
            withTimeout(5_000) {
                List(PluginHost.DATA_PLANE_PERMITS) {
                    async { runCatching { session.dataCall { release.await() } }.exceptionOrNull() }
                }.awaitAll().forEach { assertTrue(it is PluginException) }
                assertFalse(session.isAlive)
                assertEquals(42, f.host.connect(PLUGIN_ID)!!.dataCall { 42 })
            }
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `auto-reattach stops after three consecutive deaths without progress, and resets once progress arrives`() =
        runBlocking<Unit> {
            val plugin = FakePlugin()
            val f = enabledFixture(plugin)
            val id = f.host.install(PLUGIN_ID, "game-1", "windows").installId
            f.awaitStatus(id, InstallState.STATUS_RUNNING)

            // Three normal LMK kills with real forward byte progress in between all auto-reattach.
            repeat(3) { i ->
                f.connector.kill(PLUGIN_PKG)
                withTimeout(5_000) { while (plugin.calls.count { it == "attach($id)" } <= i) delay(10) }
                f.awaitStatus(id, InstallState.STATUS_RUNNING)
                val targetBytes = (i + 1) * 1024L
                plugin.callbacks.getValue(id).onProgress(
                    InstallProgress().apply {
                        installId = id
                        bytesDone = targetBytes
                        bytesTotal = 10_000L
                    },
                )
                f.host.installs.await { list -> list.any { it.installId == id && it.bytesDone == targetBytes } }
            }
            val bindsBeforeCrashLoop = f.connector.binds.size

            // Replaying STATUS_RUNNING without advancing bytesDone/filesDone must NOT reset reconnectDeaths:
            // 3 consecutive crash-loops without real progress trip the circuit breaker.
            repeat(PluginHost.MAX_AUTO_RECONNECT_DEATHS) { i ->
                val expectedAttaches = plugin.calls.count { it == "attach($id)" } + 1
                f.connector.kill(PLUGIN_PKG)
                if (i < PluginHost.MAX_AUTO_RECONNECT_DEATHS - 1) {
                    withTimeout(5_000) {
                        while (plugin.calls.count { it == "attach($id)" } <
                            expectedAttaches
                        ) {
                            delay(10)
                        }
                    }
                }
            }
            val errored =
                f.host.installs.await { list ->
                    list.any { it.installId == id && it.error?.userMessage?.contains("stopped repeatedly") == true }
                }.first { it.installId == id }
            assertEquals(PluginError.CODE_UNKNOWN, errored.error?.code)
            assertTrue(errored.error?.retryable == true)
            val bindsAtTrip = f.connector.binds.size
            assertEquals(bindsBeforeCrashLoop + PluginHost.MAX_AUTO_RECONNECT_DEATHS - 1, bindsAtTrip)
            // No further auto-rebinds after tripping.
            delay(150)
            assertEquals(bindsAtTrip, f.connector.binds.size)

            // Explicit manual reconnect resets the counter and recovers once the plugin stops crashing.
            f.host.reconnectPendingInstalls()
            plugin.finish(id)
            f.awaitStatus(id, InstallState.STATUS_DONE)
        }

    @Test
    fun `install renames the SDK library entry to the store title`() = runBlocking<Unit> {
        val library = FakeLibrary()
        val plugin = FakePlugin()
        val f = enabledFixture(plugin, library)
        val game = f.host.install(PLUGIN_ID, "game-1", "windows", title = "Store Display Name")
        plugin.finish(game.installId)
        val done = f.awaitStatus(game.installId, InstallState.STATUS_DONE)
        assertEquals("Store Display Name", library.renamed[done.gameId])
    }

    @Test
    fun `updateGameMetadata follows the store title until the player renames the game`() = runBlocking<Unit> {
        val library = FakeLibrary()
        val plugin = FakePlugin()
        val f = enabledFixture(plugin, library)
        val active = f.host.install(PLUGIN_ID, "game-1", "windows", title = "Dyson Sphere Program")
        plugin.finish(active.installId)
        val gameId = f.awaitStatus(active.installId, InstallState.STATUS_DONE).gameId!!
        assertEquals("Dyson Sphere Program", f.host.managedGames.value[gameId]!!.storeTitle)

        f.host.updateGameMetadata(
            gameId,
            SourceGame().apply {
                sourceGameId = "game-1"
                title = "戴森球计划"
            },
        )
        assertEquals("戴森球计划", library.title(gameId))
        assertEquals("戴森球计划", f.store.readGames()[gameId]!!.storeTitle)

        library.rename(gameId, "My DSP")
        f.host.updateGameMetadata(
            gameId,
            SourceGame().apply {
                sourceGameId = "game-1"
                title = "Dyson Sphere Program"
            },
        )
        assertEquals("My DSP", library.title(gameId))
    }

    @Test
    fun `searchGames requires Capability SEARCH and clamps pageSize`() = runBlocking<Unit> {
        val plugin = FakePlugin()
        val f = enabledFixture(plugin)
        val session = f.host.connect(PLUGIN_ID)!!
        assertFalse(session.supportsSearch)
        assertThrows(UnsupportedCapabilityException::class.java) { runBlocking { session.searchGames("celeste") } }

        plugin.capabilities = Capability.CATALOG or Capability.INSTALL or Capability.SEARCH
        session.handshake()
        assertTrue(session.supportsSearch)
        session.searchGames("celeste", pageToken = "2", pageSize = 500)
        assertEquals("search(celeste,2,${PluginContract.MAX_PAGE_SIZE})", plugin.calls.last())

        assertTrue(session.feeds.isEmpty())
        assertThrows(UnsupportedCapabilityException::class.java) { runBlocking { session.listFeedGames("free") } }
        plugin.capabilities = Capability.CATALOG or Capability.INSTALL or Capability.FEEDS
        session.handshake()
        session.listFeedGames("free", pageToken = "3", pageSize = 500)
        assertEquals("feed(free,3,${PluginContract.MAX_PAGE_SIZE})", plugin.calls.last())
    }

    @Test
    fun `callbacks from another uid are dropped`() = runBlocking<Unit> {
        var caller = OTHER_UID
        val callback = HostInstallCallback(PLUGIN_UID) { caller }
        callback.onState(state("i", InstallState.STATUS_DONE))
        caller = PLUGIN_UID
        callback.onState(state("i", InstallState.STATUS_RUNNING))
        callback.close()
        val events = mutableListOf<InstallEvent>()
        for (event in callback.events) events += event
        assertEquals(listOf(InstallState.STATUS_RUNNING), events.map { (it as InstallEvent.State).state.status })
    }

    @Test
    fun `duplicate installId from second install is rejected without clobbering active install`() = runBlocking<Unit> {
        val plugin = FakePlugin()
        plugin.fixedInstallId = "shared-install-1"
        val f = enabledFixture(plugin)

        val first = f.host.install(PLUGIN_ID, "game-1", "win64", verify = false, title = "First")
        assertEquals("shared-install-1", first.installId)

        val ex =
            assertThrows(PluginException::class.java) {
                runBlocking { f.host.install(PLUGIN_ID, "game-2", "win64", verify = false, title = "Second") }
            }
        assertEquals(PluginError.CODE_CORRUPT, ex.error.code)

        // First install must still be alive and tracked with its original game id,
        // and the colliding duplicate must NEVER trigger CANCEL on the innocent active install.
        val active = f.host.installs.value.single { it.installId == "shared-install-1" }
        assertEquals("game-1", active.sourceGameId)
        assertFalse(active.isTerminal)
        assertTrue(plugin.calls.none { it == "control(shared-install-1,${InstallAction.CANCEL})" })
    }

    @Test
    fun `persists multiple launch targets, applies selected option and localeOverride on prepareLaunch`() =
        runBlocking<Unit> {
            val plugin = FakePlugin().apply {
                capabilities = Capability.CATALOG or Capability.INSTALL or Capability.LAUNCH_PREPARE
            }
            val library = FakeLibrary()
            val f = enabledFixture(plugin, library)
            val id = f.host.install(PLUGIN_ID, "game-1", "windows", title = "MultiLaunch").installId
            // Create a secondary binary inside the game directory alongside the primary exe.
            plugin.brokers.getValue(id).open("Game/Bin/GameVulkan.exe", WRITE_CREATE)
            plugin.finish(
                installId = id,
                exeRel = "Game/Bin/Game.exe",
                writeRel = "Game/Bin/Game.exe",
                secondaryTargets = listOf(
                    LaunchTargetSpec().apply {
                        exeRelPath = "Game/Bin/GameVulkan.exe"
                        label = "Play (Vulkan)"
                        args = arrayOf("-vulkan", "-fullscreen")
                        primary = false
                    },
                    LaunchTargetSpec().apply {
                        exeRelPath = "../escape.exe"
                        label = "Bad"
                        primary = false
                    },
                ),
            )
            val gameId = f.awaitStatus(id, InstallState.STATUS_DONE).gameId!!
            val record = f.host.managedGames.value.getValue(gameId)
            assertEquals(2, record.launchTargets.size)
            assertEquals("Game/Bin/Game.exe", record.launchTargets[0].exeRelPath)
            assertEquals("Game/Bin/GameVulkan.exe", record.launchTargets[1].exeRelPath)
            assertEquals(listOf("-vulkan", "-fullscreen"), record.launchTargets[1].args)
            assertEquals(0, record.selectedLaunchIndex)

            f.host.selectLaunchTarget(gameId, 1)
            assertEquals(1, f.host.managedGames.value.getValue(gameId).selectedLaunchIndex)

            val added = library.added.single()
            val game = build.amphora.sdk.library.Game(
                id = gameId,
                title = "MultiLaunch",
                exePath = added.exe.path,
                exeSha256 = "",
                exeSize = added.exe.length(),
                arch = build.amphora.sdk.library.PeArch.X64,
                addedAt = 0,
                rootPath = added.rootDir.path,
            )

            // Direct launch (plugin returns null): selected secondary exe + args still apply.
            var seenReq: build.amphora.plugin.LaunchPrepareRequest? = null
            plugin.onPrepareLaunch = { req, _, _ ->
                seenReq = req
                null
            }
            val direct = f.host.prepareLaunch(game, localeOverride = "ja-JP")!!
            assertEquals("Game/Bin/GameVulkan.exe", seenReq?.exeRelPath)
            assertEquals("ja-JP", seenReq?.locale)
            assertEquals(
                File(f.gameDir, "Game/Bin/GameVulkan.exe").canonicalFile,
                direct.extras.executableOverride?.canonicalFile,
            )
            assertEquals(listOf("-vulkan", "-fullscreen"), direct.extras.args)
            f.host.cleanupLaunch(direct)
        }

    @Test
    fun `HostInstallCallback coalesces progress bursts, preserves DONE, and trips Overflow past 1000 states`() =
        runBlocking<Unit> {
            val cb = HostInstallCallback(PLUGIN_UID) { PLUGIN_UID }
            repeat(10_000) { i ->
                cb.onProgress(
                    InstallProgress().apply {
                        installId = "inst-1"
                        bytesDone = (i + 1).toLong()
                        bytesTotal = 10_000L
                    },
                )
            }
            cb.onState(state("inst-1", InstallState.STATUS_DONE))
            cb.close()

            val events = mutableListOf<InstallEvent>()
            for (event in cb.events) events += event
            assertEquals(2, events.size)
            assertEquals(InstallEvent.ProgressSignal, events[0])
            assertEquals(10_000L, cb.drainLatestProgress()?.bytesDone)
            assertEquals(InstallState.STATUS_DONE, (events[1] as InstallEvent.State).state.status)

            val flooded = HostInstallCallback(PLUGIN_UID) { PLUGIN_UID }
            repeat(HostInstallCallback.MAX_QUEUED_STATES + 10) {
                flooded.onState(state("inst-2", InstallState.STATUS_RUNNING))
            }
            val floodEvents = mutableListOf<InstallEvent>()
            for (event in flooded.events) floodEvents += event
            assertEquals(HostInstallCallback.MAX_QUEUED_STATES + 1, floodEvents.size)
            assertEquals(InstallEvent.Overflow, floodEvents.last())
        }

    @Test
    fun `hung handshake times out and unbinds without blocking healthy plugins`() = runBlocking<Unit> {
        val gate = java.util.concurrent.CountDownLatch(1)
        val hungPlugin = FakePlugin("hung.plugin").apply {
            onHandshake = { gate.await(5, java.util.concurrent.TimeUnit.SECONDS) }
        }
        val goodPlugin = FakePlugin("good.plugin")
        val hungPkg = "com.example.hung"
        val goodPkg = "com.example.good"
        val f =
            HostFixture(
                dir = tmp.root,
                plugin = hungPlugin,
                packages =
                FakePackages(
                    pluginPackage(pkg = hungPkg, pluginId = "hung.plugin", uid = PLUGIN_UID),
                    pluginPackage(pkg = goodPkg, pluginId = "good.plugin", uid = PLUGIN_UID + 1),
                ),
                extraPlugins = mapOf(hungPkg to hungPlugin, goodPkg to goodPlugin),
                handshakeTimeoutMs = 150L,
            ).also { fixtures += it }
        f.host.enable(hungPkg, CERT)
        f.host.enable(goodPkg, CERT)

        val hungDeferred = async { runCatching { f.host.connect("hung.plugin") } }
        // Give hung.plugin a moment to enter handshake(), then connect good.plugin concurrently.
        delay(30)
        val goodSession = withTimeout(500) { f.host.connect("good.plugin") }
        assertTrue(goodSession != null && goodSession.isAlive)

        val hungResult = withTimeout(1_000) { hungDeferred.await() }
        assertTrue(hungResult.isFailure)
        assertTrue(hungResult.exceptionOrNull() is PluginException)
        assertTrue("hung session must be unbound on timeout", f.connector.unbinds.get() >= 1)
        gate.countDown()
    }

    @Test
    fun `CANCEL racing complete rolls back newly added library entry and disable cleans runtimeDir`() =
        runBlocking<Unit> {
            val library = FakeLibrary()
            val enteredAdd = kotlinx.coroutines.CompletableDeferred<Unit>()
            val allowAddReturn = kotlinx.coroutines.CompletableDeferred<Unit>()
            library.onAdd = {
                enteredAdd.complete(Unit)
                allowAddReturn.await()
            }
            val plugin = FakePlugin()
            val f = enabledFixture(plugin, library)
            val id = f.host.install(PLUGIN_ID, "game-1", "windows").installId

            // Trigger STATUS_DONE; complete() revokes broker immediately and enters library.add().
            plugin.finish(id)
            withTimeout(5_000) { enteredAdd.await() }
            // Broker must already be revoked before library.add() returns.
            assertThrows(SecurityException::class.java) { plugin.brokers.getValue(id).stat("") }

            // User cancels while register() is mid-flight.
            f.host.controlInstall(id, InstallAction.CANCEL)
            allowAddReturn.complete(Unit)

            withTimeout(5_000) { while (library.removed.isEmpty()) delay(10) }
            assertEquals(listOf("game1"), library.removed)
            assertTrue(f.host.managedGames.value.isEmpty())
            assertTrue(f.store.readGames().isEmpty())

            // disable() removes from registry and cleans per-plugin runtimeDir.
            val rtDir = File(f.runtimeRoot, PLUGIN_ID).apply {
                mkdirs()
                File(this, "stale.bin").writeText("data")
            }
            assertTrue(rtDir.isDirectory)
            f.host.disable(PLUGIN_PKG)
            assertTrue(f.store.readRegistry().isEmpty())
            assertFalse("runtimeDir must be removed on disable", rtDir.exists())
        }

    @Test
    fun `onSessionDied only reconnects the dying plugin without touching unrelated plugins`() = runBlocking<Unit> {
        val pluginA = FakePlugin("plugin.a").apply { fixedInstallId = "inst-a-1" }
        val pluginB = FakePlugin("plugin.b").apply { fixedInstallId = "inst-b-1" }
        val pkgA = "com.example.a"
        val pkgB = "com.example.b"
        val f =
            HostFixture(
                dir = tmp.root,
                plugin = pluginA,
                packages =
                FakePackages(
                    pluginPackage(pkg = pkgA, pluginId = "plugin.a", uid = PLUGIN_UID),
                    pluginPackage(pkg = pkgB, pluginId = "plugin.b", uid = PLUGIN_UID),
                ),
                extraPlugins = mapOf(pkgA to pluginA, pkgB to pluginB),
            ).also { fixtures += it }
        f.host.enable(pkgA, CERT)
        f.host.enable(pkgB, CERT)

        val idA = f.host.install("plugin.a", "gA", "win").installId
        val idB = f.host.install("plugin.b", "gB", "win").installId
        // Leave plugin B detached with a pending install (exhausting its auto-reconnect breaker).
        pluginB.onAttach = { throw android.os.DeadObjectException("b down") }
        f.connector.kill(pkgB)
        f.host.installs.await { list ->
            list.any { it.installId == idB && it.error?.userMessage?.contains("stopped repeatedly") == true }
        }
        val bindsBBefore = f.connector.binds.count { it == pkgB }

        // Killing plugin A must auto-reattach ONLY plugin A, never touching detached plugin B.
        f.connector.kill(pkgA)
        withTimeout(5_000) { while ("attach($idA)" !in pluginA.calls) delay(10) }
        delay(50)
        assertEquals(
            "dying plugin A must not rebind unrelated plugin B",
            bindsBBefore,
            f.connector.binds.count { it == pkgB },
        )
    }

    @Test
    fun `install persists source compat and controller metadata and updateGameMetadata refreshes it`() =
        runBlocking<Unit> {
            val f = enabledFixture()
            val source =
                SourceGame().apply {
                    sourceGameId = "game-meta"
                    title = "Strategy Game"
                    compatTier = CompatTier.VERIFIED
                    compatNote = "ARM64 Verified"
                    controllerSupport = ControllerSupport.NONE
                    preferDirectTouch = true
                }
            val active = f.host.install(PLUGIN_ID, "game-meta", "win", sourceGame = source)
            File(active.gameDir, "game.exe").writeText("mz")
            f.plugin.finish(active.installId, exeRel = "game.exe")
            val gameId = f.awaitStatus(active.installId, InstallState.STATUS_DONE).gameId!!

            val managed = f.host.managedGames.value[gameId]!!
            assertEquals(CompatTier.VERIFIED, managed.compatTier)
            assertEquals("ARM64 Verified", managed.compatNote)
            assertEquals(ControllerSupport.NONE, managed.controllerSupport)
            assertTrue(managed.preferDirectTouch)

            f.host.updateGameMetadata(
                gameId,
                SourceGame().apply {
                    sourceGameId = "game-meta"
                    compatTier = CompatTier.PLAYABLE
                    compatNote = "Needs touch menu"
                    controllerSupport = ControllerSupport.PARTIAL
                    preferDirectTouch = true
                },
            )
            val refreshed = f.store.readGames()[gameId]!!
            assertEquals(CompatTier.PLAYABLE, refreshed.compatTier)
            assertEquals("Needs touch menu", refreshed.compatNote)
            assertEquals(ControllerSupport.PARTIAL, refreshed.controllerSupport)
            assertTrue(refreshed.preferDirectTouch)
        }

    @Test
    fun `syncGameSaves forwards progress, backs up conflict overwrites, persists state, and blocks active session`() =
        runBlocking<Unit> {
            var sessionRunning = false
            val plugin = FakePlugin().apply {
                capabilities = Capability.CATALOG or Capability.INSTALL or Capability.CLOUD_SYNC
            }
            val library = FakeLibrary()
            val f =
                HostFixture(
                    dir = tmp.root,
                    plugin = plugin,
                    library = library,
                    isSessionRunning = { sessionRunning },
                ).also { fixtures += it }
            f.host.enable(PLUGIN_PKG, CERT)
            val active = f.host.install(PLUGIN_ID, "game-cloud", "win")
            File(active.gameDir, "game.exe").writeText("mz")
            plugin.finish(active.installId, exeRel = "game.exe")
            val gameId = f.awaitStatus(active.installId, InstallState.STATUS_DONE).gameId!!
            val added = library.added.single()
            val game = build.amphora.sdk.library.Game(
                id = gameId,
                title = "CloudGame",
                exePath = added.exe.path,
                exeSha256 = "",
                exeSize = added.exe.length(),
                arch = build.amphora.sdk.library.PeArch.X64,
                addedAt = 0,
                rootPath = added.rootDir.path,
            )

            assertTrue(f.host.supportsCloudSync(gameId))
            assertTrue(f.host.managedGames.value[gameId]!!.cloudAutoSync)
            f.host.setCloudAutoSync(gameId, false)
            assertFalse(f.store.readGames()[gameId]!!.cloudAutoSync)
            f.host.setCloudAutoSync(gameId, true)

            // Active session blocks cloud sync safely.
            sessionRunning = true
            val blocked = f.host.syncGameSaves(game, build.amphora.plugin.SyncDirection.DOWNLOAD)
            assertEquals(build.amphora.plugin.SyncStatus.ERROR, blocked.status)
            sessionRunning = false

            // Prepare existing local save file so KEEP_REMOTE overwrite triggers host backup.
            val localSave = File(f.userdataRoot, "${game.prefixId}/steamuser/Documents/MyGame/save.dat").apply {
                parentFile?.mkdirs()
                writeText("local-v1")
            }

            var capturedBroker: build.amphora.plugin.IFileBroker? = null
            plugin.onSyncSaves = { req, saves, progress ->
                capturedBroker = saves
                progress?.onProgress(build.amphora.plugin.SyncPhase.CHECKING, 0, 1, 0, 100, null)
                if (req.resolution == build.amphora.plugin.SyncResolution.AUTO) {
                    build.amphora.plugin.SyncResult().apply {
                        status = build.amphora.plugin.SyncStatus.CONFLICT
                        localSummary = build.amphora.plugin.SyncSideSummary().apply {
                            fileCount = 1
                            totalBytes = 8L
                            latestMtimeMs = 1_000L
                        }
                        remoteSummary = build.amphora.plugin.SyncSideSummary().apply {
                            fileCount = 1
                            totalBytes = 12L
                            latestMtimeMs = 2_000L
                            deviceName = "DESKTOP-TEST"
                        }
                        conflicts = listOf(
                            build.amphora.plugin.SyncConflictItem().apply {
                                relPath = "documents/MyGame/save.dat"
                                localBytes = 8L
                                localMtimeMs = 1_000L
                                remoteBytes = 12L
                                remoteMtimeMs = 2_000L
                            },
                        )
                    }
                } else {
                    saves.open("documents/MyGame/save.dat.part", WRITE_CREATE)
                    File(f.userdataRoot, "${game.prefixId}/steamuser/Documents/MyGame/save.dat.part")
                        .writeText("remote-v2")
                    assertTrue(saves.rename("documents/MyGame/save.dat.part", "documents/MyGame/save.dat"))
                    progress?.onProgress(build.amphora.plugin.SyncPhase.DOWNLOADING, 1, 1, 9, 9, "save.dat")
                    build.amphora.plugin.SyncResult().apply {
                        status = build.amphora.plugin.SyncStatus.SYNCED
                        downloadedFiles = 1
                        bytesTransferred = 9L
                        syncedAtEpochMs = 5_000L
                    }
                }
            }

            // 1. AUTO detects conflict without mutating local save or creating backup dir.
            val progressSeen = mutableListOf<CloudSyncProgress>()
            val conflict = f.host.syncGameSaves(
                game = game,
                direction = build.amphora.plugin.SyncDirection.DOWNLOAD,
                onProgress = { progressSeen += it },
            )
            assertTrue(conflict.isConflict)
            assertEquals("DESKTOP-TEST", conflict.remoteSummary?.deviceName)
            assertEquals(1, conflict.conflicts.size)
            assertEquals(null, conflict.backupDir)
            assertTrue(progressSeen.isNotEmpty())
            // Broker must be revoked on return.
            assertThrows(SecurityException::class.java) { capturedBroker!!.stat("") }

            // 2. KEEP_REMOTE overwrites local save AND automatically creates host conflict backup.
            val resolved = f.host.syncGameSaves(
                game = game,
                direction = build.amphora.plugin.SyncDirection.DOWNLOAD,
                resolution = build.amphora.plugin.SyncResolution.KEEP_REMOTE,
            )
            assertTrue(resolved.isOk)
            assertEquals(1, resolved.downloadedFiles)
            assertEquals("remote-v2", localSave.readText())
            val backupDir = resolved.backupDir!!
            assertEquals("local-v1", File(backupDir, "documents/MyGame/save.dat").readText())

            val persisted = f.store.readGames()[gameId]!!
            assertEquals(5_000L, persisted.lastCloudSyncMs)
            assertEquals(build.amphora.plugin.SyncStatus.SYNCED, persisted.lastCloudSyncStatus)
            assertFalse(persisted.cloudPendingUpload)

            val update = f.host.install(PLUGIN_ID, "game-cloud", "win", verify = true)
            plugin.onSyncSaves = { _, _, _ ->
                build.amphora.plugin.SyncResult().apply { status = build.amphora.plugin.SyncStatus.PENDING_UPLOAD }
            }
            f.host.syncGameSaves(game, build.amphora.plugin.SyncDirection.UPLOAD)
            f.host.setCloudAutoSync(gameId, false)
            val before = f.store.readGames().getValue(gameId)
            assertTrue(before.cloudPendingUpload)
            plugin.finish(update.installId, exeRel = "game.exe")
            f.awaitStatus(update.installId, InstallState.STATUS_DONE)
            val after = f.store.readGames().getValue(gameId)
            assertFalse(after.cloudAutoSync)
            assertEquals(before.lastCloudSyncMs, after.lastCloudSyncMs)
            assertEquals(before.lastCloudSyncStatus, after.lastCloudSyncStatus)
            assertTrue(after.cloudPendingUpload)
        }

    @Test
    fun `install persists opId before startInstall and replays cleanly after crash before commit`() =
        runBlocking<Unit> {
            val plugin = FakePlugin()
            val first = enabledFixture(plugin)

            // Capture a filesystem snapshot of installs.json RIGHT INSIDE startInstall, simulating a
            // host SIGKILL after pre-persist & plugin acceptance but before post-RPC commit.
            var snapshotJson: String? = null
            plugin.onStartInstall = {
                snapshotJson = first.store.installsFile.readText()
            }
            val committed = first.host.install(PLUGIN_ID, "game-1", "windows", allowMetered = true)
            assertNotNull(snapshotJson)
            first.scope.cancel()

            // Verify the pre-RPC snapshot already persisted opId + pendingStart=true before startInstall returned.
            val preRecords = first.store.apply { installsFile.writeText(snapshotJson!!) }.readInstalls()
            val pre = preRecords.single()
            assertTrue(pre.pendingStart)
            assertTrue(pre.opId.isNotEmpty())
            assertTrue(pre.installId.startsWith("pending:"))
            assertTrue(pre.allowMetered)

            // Restart host on the crashed disk snapshot: reconnectPendingInstalls must replay startInstall
            // carrying the exact persisted opId so the plugin deduplicates to the original installId.
            plugin.onStartInstall = null
            val library = FakeLibrary()
            val recovered = HostFixture(tmp.root, plugin = plugin, library = library).also { fixtures += it }
            recovered.host.reconnectPendingInstalls()

            val active = recovered.awaitStatus(committed.installId, InstallState.STATUS_RUNNING)
            assertEquals(committed.installId, active.installId)
            val persisted = recovered.store.readInstalls().single()
            assertFalse(persisted.pendingStart)
            assertEquals(pre.opId, persisted.opId)
            assertEquals(pre.opId, plugin.requests.last().opId)
            assertEquals(committed.installId, persisted.installId)
            assertTrue(plugin.requests.last().allowMetered)

            plugin.finish(committed.installId)
            recovered.awaitStatus(committed.installId, InstallState.STATUS_DONE)
            assertEquals(1, library.added.size)
            assertTrue(recovered.store.readInstalls().isEmpty())
        }

    @Test
    fun `cancelling a crashed pendingStart install cleans up without sending provisional id to plugin`() =
        runBlocking<Unit> {
            val plugin = FakePlugin()
            val first = enabledFixture(plugin)
            var snapshotJson: String? = null
            plugin.onStartInstall = { snapshotJson = first.store.installsFile.readText() }
            first.host.install(PLUGIN_ID, "game-1", "windows")
            first.scope.cancel()

            first.store.installsFile.writeText(snapshotJson!!)
            plugin.calls.clear()

            val recovered = HostFixture(tmp.root, plugin = plugin).also { fixtures += it }
            val provisional = recovered.host.installs.await { it.isNotEmpty() }.single()
            assertTrue(provisional.installId.startsWith("pending:"))

            recovered.host.controlInstall(provisional.installId, InstallAction.CANCEL)
            recovered.awaitStatus(provisional.installId, InstallState.STATUS_CANCELLED)
            assertTrue(recovered.store.readInstalls().isEmpty())
            assertTrue(plugin.calls.none { it.startsWith("control(pending:") })
        }

    @Test
    fun `synchronous startInstall refusal removes provisional opId record`() = runBlocking<Unit> {
        val plugin = FakePlugin().apply {
            onStartInstall = {
                throw IllegalStateException("[plugin-error:${PluginError.CODE_STORAGE}:0] Disk full")
            }
        }
        val f = enabledFixture(plugin)
        val ex = assertThrows(PluginException::class.java) {
            runBlocking { f.host.install(PLUGIN_ID, "game-1", "windows") }
        }
        assertEquals(PluginError.CODE_STORAGE, ex.error.code)
        assertTrue(f.store.readInstalls().isEmpty())
        assertTrue(f.host.installs.value.isEmpty())
    }

    @Test
    fun `concurrent disable while startInstall is in flight revokes broker and blocks commit`() = runBlocking<Unit> {
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val plugin = FakePlugin().apply {
            onStartInstall = {
                entered.complete(Unit)
                release.await(5, TimeUnit.SECONDS)
            }
        }
        val f = enabledFixture(plugin)

        val installJob = async(Dispatchers.Default) { runCatching { f.host.install(PLUGIN_ID, "game-1", "windows") } }
        withTimeout(5_000) { entered.await() }

        // Disable the plugin while startInstall is suspended in Binder.
        f.host.disable(PLUGIN_PKG)
        assertTrue(f.store.readRegistry().isEmpty())

        release.countDown()
        val outcome = withTimeout(5_000) { installJob.await() }
        assertTrue("install must fail after concurrent disable", outcome.isFailure)
        assertTrue(outcome.exceptionOrNull() is PluginException)
        assertTrue(f.store.readInstalls().isEmpty())
        assertTrue(f.host.installs.value.none { !it.isTerminal })
        val broker = plugin.brokers.values.single()
        assertThrows(SecurityException::class.java) { broker.stat("") }
    }
}
