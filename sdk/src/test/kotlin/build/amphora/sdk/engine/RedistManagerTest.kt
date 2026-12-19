package build.amphora.sdk.engine

import build.amphora.sdk.container.PrefixRecord
import build.amphora.sdk.internal.AmphoraPaths
import build.amphora.sdk.internal.container.PrefixBuilder
import build.amphora.sdk.internal.engine.Downloader
import build.amphora.sdk.internal.io.sha256
import build.amphora.sdk.library.Game
import build.amphora.sdk.library.PeArch
import build.amphora.sdk.session.EndedSession
import build.amphora.sdk.session.LaunchExtras
import build.amphora.sdk.session.LaunchResult
import build.amphora.sdk.session.LaunchTarget
import build.amphora.sdk.session.SessionProblem
import build.amphora.sdk.session.SessionState
import build.amphora.sdk.settings.SettingsRepository
import build.amphora.sdk.settings.SettingsStore
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RedistManagerTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var paths: AmphoraPaths
    private lateinit var server: HttpServer
    private lateinit var baseUrl: String
    private lateinit var settings: SettingsRepository
    private val requests = AtomicInteger()

    @Before
    fun setUp() {
        paths = AmphoraPaths(temp.newFolder("files"), temp.newFolder("cache"), null)
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}"
        val recipe =
            Recipe(
                id = "test-recipe",
                runtime =
                RuntimeArtifact(
                    name = "rt-1",
                    url = "$baseUrl/rt.tar.xz",
                    sha256 = "0".repeat(64),
                    size = 1L,
                    files = 1,
                    bytes = 1L,
                ),
                components = setOf(Component.Wine),
            )
        settings = SettingsRepository(SettingsStore(paths, Dispatchers.IO), recipe)
    }

    @After
    fun tearDown() {
        server.stop(0)
    }

    @Test
    fun `downloads via Downloader, caches by sha256, and records installed pack on clean session exit`() = runTest {
        val payload = "fake-vcredist-installer-binary".encodeToByteArray()
        val payloadSha = hashBytes(payload)
        serveBytes("/vc.exe", payload)

        val game = fakeGame("g1")
        paths.prefix(game.prefixId).mkdirs()
        val pack =
            RedistPackage(
                id = "vcrun2022_x64",
                title = "VC++ 2022",
                shortTitle = "VC++ 2022",
                url = "$baseUrl/vc.exe",
                fileName = "vc_redist_2022_x64.exe",
                size = payload.size.toLong(),
                sha256 = payloadSha,
                mode = RedistInstallMode.DirectExe(listOf("/install", "/quiet", "/norestart")),
            )

        val sessionFlow = MutableStateFlow<SessionState>(SessionState.Idle(null))
        var capturedExtras: LaunchExtras? = null
        val manager =
            RedistManager(
                paths = paths,
                scope = CoroutineScope(backgroundScope.coroutineContext + Dispatchers.Default),
                io = Dispatchers.IO,
                downloader = Downloader("Test/1", Dispatchers.IO, attempts = 2),
                settings = settings,
                launchSession = { _, extras ->
                    capturedExtras = extras
                    LaunchResult.Started("sess-1", emptyList())
                },
                sessionState = { sessionFlow },
            )

        val done = CompletableDeferred<Pair<LaunchResult?, String?>>()
        manager.install(game, pack) { result, err -> done.complete(result to err) }

        val (result, err) = withContext(Dispatchers.Default) { withTimeout(5_000) { done.await() } }
        assertNull(err)
        assertTrue(result is LaunchResult.Started)
        val bat = capturedExtras?.executableOverride!!
        assertEquals("install_${pack.id}.bat", bat.name)
        val batText = bat.readText()
        assertTrue("DirectExe must wait for Burn children via start /wait", batText.contains("start \"\" /wait "))
        assertTrue(batText.contains(pack.fileName))
        assertTrue(batText.contains("/install /quiet /norestart"))
        assertEquals(1, requests.get())

        // Still not recorded until the installer session finishes cleanly.
        assertEquals(emptySet<String>(), manager.installedFor(game))

        // Session finishes cleanly -> persisted in <prefix>/.amphora/redists.json and state resets to Idle.
        sessionFlow.value =
            SessionState.Idle(
                EndedSession(
                    id = "sess-1",
                    title = game.title,
                    gameId = game.id,
                    startedAt = 100L,
                    endedAt = 200L,
                    reachedDesktop = true,
                    logFile = File(paths.logs, "sess-1.log"),
                    problem = null,
                ),
            )
        withContext(Dispatchers.Default) {
            withTimeout(5_000) { manager.state.first { it is RedistInstallState.Idle } }
        }
        assertEquals(setOf("vcrun2022_x64"), manager.installedFor(game))

        // Second install reuses verified local cache (no second HTTP request).
        val done2 = CompletableDeferred<Pair<LaunchResult?, String?>>()
        manager.install(game, pack) { r, e -> done2.complete(r to e) }
        withContext(Dispatchers.Default) { withTimeout(5_000) { done2.await() } }
        assertEquals(1, requests.get())
    }

    @Test
    fun `does not record installed redist when installer session ends with a problem`() = runTest {
        val payload = "fake-dx-redist".encodeToByteArray()
        val payloadSha = hashBytes(payload)
        serveBytes("/dx.exe", payload)

        val game = fakeGame("g2")
        paths.prefix(game.prefixId).mkdirs()
        val pack =
            RedistPackage(
                id = "directx_jun2010",
                title = "DirectX",
                shortTitle = "DirectX",
                url = "$baseUrl/dx.exe",
                fileName = "directx_Jun2010_redist.exe",
                size = payload.size.toLong(),
                sha256 = payloadSha,
                mode = RedistInstallMode.DirectXSelfExtractor,
            )

        val sessionFlow = MutableStateFlow<SessionState>(SessionState.Idle(null))
        var capturedExtras: LaunchExtras? = null
        val manager =
            RedistManager(
                paths = paths,
                scope = CoroutineScope(backgroundScope.coroutineContext + Dispatchers.Default),
                io = Dispatchers.IO,
                downloader = Downloader("Test/1", Dispatchers.IO, attempts = 1),
                settings = settings,
                launchSession = { _, extras ->
                    capturedExtras = extras
                    LaunchResult.Started("sess-fail", emptyList())
                },
                sessionState = { sessionFlow },
            )

        val done = CompletableDeferred<Pair<LaunchResult?, String?>>()
        manager.install(game, pack) { r, e -> done.complete(r to e) }
        withContext(Dispatchers.Default) { withTimeout(5_000) { done.await() } }

        val bat = capturedExtras?.executableOverride
        assertTrue(bat != null && bat.name == "install_directx_jun2010.bat")
        assertTrue(bat!!.readText().contains("DXSETUP.exe /silent"))

        sessionFlow.value =
            SessionState.Idle(
                EndedSession(
                    id = "sess-fail",
                    title = game.title,
                    gameId = game.id,
                    startedAt = 100L,
                    endedAt = 200L,
                    reachedDesktop = false,
                    logFile = File(paths.logs, "sess-fail.log"),
                    problem = SessionProblem.AppCrash,
                ),
            )
        withContext(Dispatchers.Default) {
            withTimeout(5_000) { manager.state.first { it is RedistInstallState.Idle } }
        }
        assertEquals(emptySet<String>(), manager.installedFor(game))
    }

    @Test
    fun `rejects corrupted download on sha256 mismatch and deletes partial file`() = runTest {
        val payload = "corrupt-bytes".encodeToByteArray()
        serveBytes("/bad.exe", payload)
        val game = fakeGame("g3")
        val pack =
            RedistPackage(
                id = "vcrun2013_x64",
                title = "VC++ 2013",
                shortTitle = "VC++ 2013",
                url = "$baseUrl/bad.exe",
                fileName = "vcredist_2013_x64.exe",
                size = payload.size.toLong(),
                sha256 = "f".repeat(64),
                mode = RedistInstallMode.DirectExe(listOf("/q")),
            )

        val manager =
            RedistManager(
                paths = paths,
                scope = CoroutineScope(backgroundScope.coroutineContext + Dispatchers.Default),
                io = Dispatchers.IO,
                downloader = Downloader("Test/1", Dispatchers.IO, attempts = 1),
                settings = settings,
                launchSession = { _, _ -> LaunchResult.Started("unused", emptyList()) },
                sessionState = { MutableStateFlow(SessionState.Idle(null)) },
            )

        val done = CompletableDeferred<Pair<LaunchResult?, String?>>()
        manager.install(game, pack) { r, e -> done.complete(r to e) }
        val (result, err) = withContext(Dispatchers.Default) { withTimeout(5_000) { done.await() } }
        assertNull(result)
        assertTrue(err.orEmpty().contains("SHA-256"))
        assertFalse(File(paths.redist, pack.fileName).exists())
        assertFalse(File(paths.redist, "${pack.fileName}.part").exists())
    }

    @Test
    fun `PrefixBuilder thin rebuild preserves recorded redists marker`() = runTest {
        val template = File(paths.templates, "tpl").apply {
            File(this, "drive_c/users/steamuser").mkdirs()
            File(this, "system.reg").writeText("WINE REGISTRY Version 2\n")
            File(this, "user.reg").writeText("WINE REGISTRY Version 2\n")
        }
        val builder = PrefixBuilder(paths)
        val oldRecord =
            PrefixRecord(
                id = "g1",
                recipe = "r1",
                runtime = "rt-1",
                createdAt = 1L,
                thin = true,
                stamp = 1L,
                templateFormat = 1,
            )
        builder.rebuild(template, oldRecord, old = null)
        val marker = File(paths.prefix("g1"), RedistManager.MARKER_FILE)
        marker.parentFile?.mkdirs()
        marker.writeText("""["vcrun2022_x64"]""")

        val newRecord = oldRecord.copy(recipe = "r2", createdAt = 2L)
        builder.rebuild(template, newRecord, old = oldRecord)

        val manager =
            RedistManager(
                paths = paths,
                scope = backgroundScope,
                io = Dispatchers.IO,
                downloader = Downloader("Test/1", Dispatchers.IO),
                settings = settings,
                launchSession = { _, _ -> LaunchResult.RuntimeNotReady },
                sessionState = { MutableStateFlow(SessionState.Idle(null)) },
            )
        assertEquals(setOf("vcrun2022_x64"), manager.installedForPrefix("g1"))
    }

    @Test
    fun `CabDll mode generates expand and native DllOverrides bat script`() = runTest {
        val payload = "MSCF-fake-cab".encodeToByteArray()
        val payloadSha = hashBytes(payload)
        serveBytes("/d3dc47.cab", payload)

        val game = fakeGame("g-cab")
        paths.prefix(game.prefixId).mkdirs()
        val pack =
            RedistPackage(
                id = "d3dcompiler_47_x64",
                title = "d3dcompiler_47",
                shortTitle = "d3dcompiler_47",
                url = "$baseUrl/d3dc47.cab",
                fileName = "d3dcompiler_47_x64.cab",
                size = payload.size.toLong(),
                sha256 = payloadSha,
                mode = RedistInstallMode.CabDll("fil3585", "system32", "d3dcompiler_47.dll"),
            )
        var capturedExtras: LaunchExtras? = null
        val manager =
            RedistManager(
                paths = paths,
                scope = CoroutineScope(backgroundScope.coroutineContext + Dispatchers.Default),
                io = Dispatchers.IO,
                downloader = Downloader("Test/1", Dispatchers.IO),
                settings = settings,
                launchSession = { _, extras ->
                    capturedExtras = extras
                    LaunchResult.Started("sess-cab", emptyList())
                },
                sessionState = { MutableStateFlow(SessionState.Idle(null)) },
            )
        val done = CompletableDeferred<Pair<LaunchResult?, String?>>()
        manager.install(game, pack) { result, err -> done.complete(result to err) }
        val (result, err) = withContext(Dispatchers.Default) { withTimeout(5_000) { done.await() } }
        assertNull(err)
        assertTrue(result is LaunchResult.Started)
        val bat = capturedExtras?.executableOverride!!
        assertTrue(bat.name.endsWith(".bat"))
        val script = bat.readText()
        assertTrue(script.contains("expand.exe"))
        assertTrue(script.contains("-F:fil3585"))
        assertTrue(script.contains("""C:\windows\system32\d3dcompiler_47.dll"""))
        assertTrue(script.contains("""/v d3dcompiler_47 /t REG_SZ /d native"""))
    }

    @Test
    fun `outdatedFor flags legacy or older sha entries and post-install verifies native DLL in real prefix`() =
        runTest {
            val game = fakeGame("g-ver")
            val prefixDir = paths.prefix(game.prefixId).apply { mkdirs() }
            val marker = File(prefixDir, RedistManager.MARKER_FILE).apply { parentFile?.mkdirs() }
            marker.writeText("""["vcrun2022_x64"]""")
            val manager =
                RedistManager(
                    paths = paths,
                    scope = CoroutineScope(backgroundScope.coroutineContext + Dispatchers.Default),
                    io = Dispatchers.IO,
                    downloader = Downloader("Test/1", Dispatchers.IO),
                    settings = settings,
                    launchSession = { _, _ -> LaunchResult.Started("sess-v", emptyList()) },
                    sessionState = { MutableStateFlow(SessionState.Idle(null)) },
                )
            assertEquals(setOf("vcrun2022_x64"), manager.installedFor(game))
            assertEquals(setOf("vcrun2022_x64"), manager.outdatedFor(game))

            // Matching current catalog SHA is not outdated.
            marker.writeText("""{"vcrun2022_x64":"${RedistCatalog.VC2022_X64.sha256}"}""")
            assertEquals(emptySet<String>(), manager.outdatedFor(game))

            // Real prefix without native msvcp140.dll must NOT be marked installed on clean exit.
            marker.delete()
            File(prefixDir, "drive_c/windows/system32").mkdirs()
            val payload = "fake-vc-1452".encodeToByteArray()
            val sha = hashBytes(payload)
            serveBytes("/vc1452.exe", payload)
            val pack =
                RedistCatalog.VC2022_X64.copy(
                    url = "$baseUrl/vc1452.exe",
                    size = payload.size.toLong(),
                    sha256 = sha,
                )
            val flow = MutableStateFlow<SessionState>(SessionState.Idle(null))
            val mgr2 =
                RedistManager(
                    paths = paths,
                    scope = CoroutineScope(backgroundScope.coroutineContext + Dispatchers.Default),
                    io = Dispatchers.IO,
                    downloader = Downloader("Test/1", Dispatchers.IO),
                    settings = settings,
                    launchSession = { _, _ -> LaunchResult.Started("sess-empty", emptyList()) },
                    sessionState = { flow },
                )
            val done = CompletableDeferred<Unit>()
            mgr2.install(game, pack) { _, _ -> done.complete(Unit) }
            withContext(Dispatchers.Default) { withTimeout(5_000) { done.await() } }
            flow.value =
                SessionState.Idle(
                    EndedSession(
                        id = "sess-empty",
                        title = game.title,
                        gameId = game.id,
                        startedAt = 1L,
                        endedAt = 2L,
                        reachedDesktop = true,
                        logFile = File(paths.logs, "sess-empty.log"),
                    ),
                )
            withContext(Dispatchers.Default) {
                withTimeout(5_000) { mgr2.state.first { it is RedistInstallState.Idle } }
            }
            assertEquals(emptySet<String>(), mgr2.installedFor(game))
        }

    private fun fakeGame(id: String): Game {
        val gameDir = File(temp.root, "game-$id").apply { mkdirs() }
        val exe = File(gameDir, "game.exe").apply { writeText("MZ") }
        return Game(
            id = id,
            title = "Game $id",
            exePath = exe.absolutePath,
            exeSha256 = "0".repeat(64),
            exeSize = 2L,
            arch = PeArch.X64,
            addedAt = 1L,
            prefixId = id,
        )
    }

    private fun serveBytes(path: String, bytes: ByteArray) {
        server.createContext(path) { ex ->
            requests.incrementAndGet()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
    }

    private suspend fun hashBytes(bytes: ByteArray): String {
        val f = File.createTempFile("hash-", ".bin", temp.root)
        f.writeBytes(bytes)
        return sha256(f)
    }
}
