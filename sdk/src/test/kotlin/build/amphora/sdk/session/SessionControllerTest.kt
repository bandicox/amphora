package build.amphora.sdk.session

import build.amphora.sdk.container.PrefixStore
import build.amphora.sdk.engine.Component
import build.amphora.sdk.engine.Recipe
import build.amphora.sdk.engine.RuntimeArtifact
import build.amphora.sdk.engine.RuntimeManager
import build.amphora.sdk.engine.RuntimeManifest
import build.amphora.sdk.engine.RuntimeState
import build.amphora.sdk.engine.WineInfo
import build.amphora.sdk.internal.AmphoraJson
import build.amphora.sdk.internal.AmphoraPaths
import build.amphora.sdk.internal.container.PrefixInitializer
import build.amphora.sdk.internal.engine.Downloader
import build.amphora.sdk.internal.engine.TarWriter
import build.amphora.sdk.internal.engine.TarWriter.Companion.MODE_EXEC
import build.amphora.sdk.internal.engine.TarWriter.Companion.MODE_FILE
import build.amphora.sdk.internal.session.ScreenSize
import build.amphora.sdk.internal.session.SessionPlanner
import build.amphora.sdk.internal.session.SessionRecord
import build.amphora.sdk.internal.session.SessionRecords
import build.amphora.sdk.internal.session.SessionSpec
import build.amphora.sdk.library.AddResult
import build.amphora.sdk.library.BuiltinTool
import build.amphora.sdk.library.GameLibrary
import build.amphora.sdk.logs.LogStore
import build.amphora.sdk.settings.SettingsRepository
import build.amphora.sdk.settings.SettingsStore
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream

class SessionControllerTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var paths: AmphoraPaths
    private lateinit var recipe: Recipe
    private lateinit var sideloadArchive: File

    @Before
    fun setUp() {
        paths = AmphoraPaths(temp.newFolder("files"), temp.newFolder("cache"), temp.newFolder("sideload"))
        sideloadArchive = buildArchive(File(paths.sideload!!, "$RUNTIME_NAME.tar.xz"))
        recipe =
            Recipe(
                id = "test-recipe",
                runtime =
                RuntimeArtifact(
                    name = RUNTIME_NAME,
                    url = "http://127.0.0.1:1/unused.tar.xz",
                    sha256 = fileSha256(sideloadArchive),
                    size = sideloadArchive.length(),
                    files = PAYLOAD.size,
                    bytes = PAYLOAD.values.sumOf { it.encodeToByteArray().size.toLong() },
                ),
                components = setOf(Component.Wine),
            )
    }

    @Test
    fun `launch returns RuntimeNotReady until a runtime is installed`() = runTest {
        val env = harness(backgroundScope, installRuntime = false)
        assertNull(env.controller.preview(LaunchTarget.Tool(BuiltinTool.Notepad)))
        assertEquals(LaunchResult.RuntimeNotReady, env.controller.launch(LaunchTarget.Tool(BuiltinTool.Notepad)))
    }

    @Test
    fun `launch starts a session, blocks concurrent launches, and finalizes with play time when process exits`() =
        runTest {
            var alive = false
            var clearedTask = 0
            var resumed = 0
            val started = mutableListOf<SessionSpec>()
            val env =
                harness(
                    backgroundScope,
                    isAlive = { alive },
                    startSession = { spec ->
                        started += spec
                        alive = true
                        SessionRecords(paths.currentSession).write(
                            SessionRecord(
                                spec = spec,
                                pid = 4242,
                                startedAt = 1_000L,
                                lastSeen = 16_000L,
                                phase = SessionPhase.Running,
                                desktop = "1280x720",
                                pacing = PACING_LINE,
                            ),
                        )
                    },
                    resumeSession = { resumed++ },
                    clearSessionTask = { clearedTask++ },
                )

            val gameFile = File(temp.newFolder("Games", "Sample"), "Sample.exe").apply { writeBytes(pe()) }
            val game = (env.library.add(gameFile) as AddResult.Added).game

            assertFalse("cannot resume before launch", env.controller.resume())
            val preview = env.controller.preview(LaunchTarget.Play(game))
            assertNotNull(preview)

            val res = env.controller.launch(LaunchTarget.Play(game))
            assertTrue("expected Started, got $res", res is LaunchResult.Started)
            assertEquals(1, started.size)
            assertTrue("log file created", File(started.single().logFile).isFile)
            assertTrue("isBusy while alive", env.controller.isBusy())
            assertTrue("resume works while live", env.controller.resume())
            assertEquals(1, resumed)

            val second = env.controller.launch(LaunchTarget.Tool(BuiltinTool.Console))
            assertTrue("expected Busy, got $second", second is LaunchResult.Busy)

            // Process exits: housekeeping finalizes and credits 15 seconds of play time.
            alive = false
            env.controller.housekeeping()
            assertFalse(env.controller.isBusy())
            assertFalse(paths.currentSession.exists())
            assertEquals(1, clearedTask)
            val updated = env.library.find(game.id)!!
            assertEquals(15L, updated.playSeconds)
            assertEquals(1_000L, updated.lastPlayedAt)
            val idle = env.controller.state.first { it is SessionState.Idle && it.last != null } as SessionState.Idle
            assertNull(idle.last!!.problem)
            // The session process's last pacing snapshot becomes exactly one log line after the end marker.
            val log = File(started.single().logFile).readLines()
            val ended = log.indexOfFirst { it.startsWith("amphora: session ended after 15s") }
            assertTrue("end marker logged", ended >= 0)
            assertEquals("amphora: $PACING_LINE", log[ended + 1])
            assertEquals(1, log.count { it.startsWith("amphora: pacing ") })
            // LMK after housekeeping removed current.json, before the host consumed the receipt.
            val restarted = harness(backgroundScope)
            assertTrue(restarted.controller.awaitSessionRelease(started.single().id, game.id))
            assertFalse(restarted.controller.awaitSessionRelease(started.single().id, "other-game"))
        }

    @Test
    fun `lock before first record blocks dispatch and expired unclaimed ticket allows cleanup only`() = runTest {
        var locked = true
        val env = harness(backgroundScope, isAlive = { locked }, startSession = { error("must not launch") })
        assertTrue(env.controller.launch(LaunchTarget.Tool(BuiltinTool.Notepad)) is LaunchResult.Failed)
        locked = false
        paths.sessions.mkdirs()
        val dispatch = File(paths.sessions, "dispatch").apply {
            writeText("never-started")
            setLastModified(1L)
        }
        assertFalse(env.controller.awaitSessionRelease("never-started", "game"))
        assertFalse(dispatch.exists())
    }

    @Test
    fun `unconfirmed dispatch is not Started and a late record still finalizes`() = runTest {
        val launched = mutableListOf<SessionSpec>()
        var alive = false
        val env = harness(backgroundScope, isAlive = { alive }, startSession = { launched += it })
        var ticket: String? = null
        val target = LaunchTarget.Tool(BuiltinTool.Notepad)
        val result = env.controller.launch(target, LaunchPresentation(), LaunchExtras()) {
            assertTrue(launched.isEmpty())
            ticket = it
        }
        assertTrue(result is LaunchResult.Failed)
        val spec = launched.single()
        assertEquals(spec.id, ticket)
        assertTrue(env.controller.isBusy())
        assertTrue(env.controller.launch(target) is LaunchResult.Failed)
        alive = true
        SessionRecords(paths.currentSession).write(SessionRecord(spec, 42, 1000L, 15000L, SessionPhase.Running))
        env.controller.refresh()
        assertTrue(env.controller.isBusy())
        alive = false
        env.controller.refresh()
        env.controller.state.first { it is SessionState.Idle && it.last?.id == ticket }
        assertFalse(env.controller.isBusy())
    }

    @Test
    fun `launch waits for the presentation to be ready before starting the session`() = runTest {
        val events = mutableListOf<String>()
        val env =
            harness(
                backgroundScope,
                isAlive = { events.contains("start") },
                startSession = { spec ->
                    events += "start"
                    SessionRecords(paths.currentSession).write(
                        SessionRecord(
                            spec = spec,
                            pid = 6161,
                            startedAt = 1_000L,
                            lastSeen = 2_000L,
                            phase = SessionPhase.Starting,
                        ),
                    )
                },
            )
        val res =
            env.controller.launch(
                LaunchTarget.Tool(BuiltinTool.Notepad),
                LaunchPresentation(awaitReadyToPresent = { events += "ready" }),
            )
        assertTrue("expected Started, got $res", res is LaunchResult.Started)
        assertEquals(listOf("ready", "start"), events)
    }

    @Test
    fun `finalize populates EndedSession problem from deterministic Wine crash log`() = runTest {
        var alive = false
        val env =
            harness(
                backgroundScope,
                isAlive = { alive },
                startSession = { spec ->
                    alive = true
                    File(spec.logFile).appendText(
                        "wine: Unhandled page fault on write access to 00000010 at address 00401000 " +
                            "(thread 00ec), starting debugger...\n",
                    )
                    SessionRecords(paths.currentSession).write(
                        SessionRecord(
                            spec = spec,
                            pid = 5151,
                            startedAt = 1_000L,
                            lastSeen = 3_000L,
                            phase = SessionPhase.Running,
                            desktop = "1280x720",
                        ),
                    )
                },
            )
        val res = env.controller.launch(LaunchTarget.Tool(BuiltinTool.Notepad))
        assertTrue(res is LaunchResult.Started)
        alive = false
        env.controller.housekeeping()
        val idle = env.controller.state.first { it is SessionState.Idle && it.last != null } as SessionState.Idle
        assertEquals(SessionProblem.AppCrash, idle.last!!.problem)
    }

    @Test
    fun `end kills wineserver first and falls back to killing the process only when still alive`() = runTest {
        var alive = false // No lock until startSession acquires it.
        val serverKills = mutableListOf<SessionSpec>()
        val pidKills = mutableListOf<Int>()
        val env =
            harness(
                backgroundScope,
                isAlive = { alive },
                startSession = { spec ->
                    alive = true
                    SessionRecords(paths.currentSession).write(
                        SessionRecord(
                            spec = spec,
                            pid = 7777,
                            startedAt = 1_000L,
                            lastSeen = 5_000L,
                            phase = SessionPhase.Running,
                        ),
                    )
                },
                killServer = { spec ->
                    serverKills += spec
                    alive = false // graceful exit via wineserver -k
                },
                killPid = { pid -> pidKills += pid },
            )

        assertTrue(env.controller.launch(LaunchTarget.Tool(BuiltinTool.Notepad)) is LaunchResult.Started)
        env.controller.end()
        assertEquals(1, serverKills.size)
        assertTrue("graceful exit should not invoke killProcess", pidKills.isEmpty())

        // Now simulate a hung :wine process that ignores wineserver -k.
        val hungForceServerKills = mutableListOf<SessionSpec>()
        val hungSweeps = mutableListOf<Long>()
        val hungKills = mutableListOf<Int>()
        var hungAlive = false
        val hungEnv =
            harness(
                backgroundScope,
                isAlive = { hungAlive },
                startSession = { spec ->
                    hungAlive = true
                    SessionRecords(paths.currentSession).write(
                        SessionRecord(
                            spec = spec,
                            pid = 8888,
                            startedAt = 1_000L,
                            lastSeen = 2_000L,
                            phase = SessionPhase.Running,
                        ),
                    )
                },
                killServer = { /* stays alive */ },
                killServerForce = { spec -> hungForceServerKills += spec },
                killPid = { pid ->
                    hungKills += pid
                    hungAlive = false
                },
                sweepProcesses = { drainMs, _ -> hungSweeps += drainMs },
            )
        assertTrue(hungEnv.controller.launch(LaunchTarget.Tool(BuiltinTool.Notepad)) is LaunchResult.Started)
        hungEnv.controller.end()
        assertEquals("should escalate to wineserver -k9", 1, hungForceServerKills.size)
        assertEquals(listOf(8888), hungKills)
        assertTrue("launch should pre-sweep (0ms)", hungSweeps.first() == 0L)
        assertTrue("hung end should force-sweep (0ms)", hungSweeps.count { it == 0L } >= 2)
        assertTrue("finalize should drain-then-sweep (>0ms)", hungSweeps.any { it > 0L })
        assertFalse(paths.currentSession.exists())
    }

    @Test
    fun `launch waits for an in-flight end sweep instead of letting end kill the new session`() = runTest {
        var alive = false
        val endSweepEntered = CompletableDeferred<Unit>()
        val allowEndSweepFinish = CompletableDeferred<Unit>()
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        var launches = 0
        val env =
            harness(
                backgroundScope,
                isAlive = { alive },
                startSession = { spec ->
                    launches++
                    events += "start:$launches"
                    alive = true
                    SessionRecords(paths.currentSession).write(
                        SessionRecord(
                            spec = spec,
                            pid = 9000 + launches,
                            startedAt = 1_000L,
                            lastSeen = 2_000L,
                            phase = SessionPhase.Running,
                        ),
                    )
                },
                killServer = { /* hung */ },
                killServerForce = { /* triggers sweep */ },
                killPid = { alive = false },
                sweepProcesses = { drainMs, log ->
                    if (log != null && drainMs == 0L) {
                        // Force-sweep inside end(); process already died right as sweep begins.
                        alive = false
                        events += "end-sweep-begin"
                        endSweepEntered.complete(Unit)
                        allowEndSweepFinish.await()
                        events += "end-sweep-done"
                    }
                },
            )

        assertTrue(env.controller.launch(LaunchTarget.Tool(BuiltinTool.Notepad)) is LaunchResult.Started)
        val endJob = launch { env.controller.end() }
        endSweepEntered.await()

        // Concurrent launch while end() is mid-sweep must serialize behind lifecycleLock.
        val relaunchJob = launch {
            assertTrue(env.controller.launch(LaunchTarget.Tool(BuiltinTool.Notepad)) is LaunchResult.Started)
        }
        // Release end()'s sweep and verify start:2 only runs after end-sweep-done.
        allowEndSweepFinish.complete(Unit)
        endJob.join()
        relaunchJob.join()
        val endDoneIdx = events.indexOf("end-sweep-done")
        val secondStartIdx = events.indexOf("start:2")
        assertTrue("expected start:2 after end-sweep-done, got $events", endDoneIdx in 0 until secondStartIdx)
    }

    @Test
    fun `idle housekeeping sweeps orphaned processes when no session is live`() = runTest {
        val sweeps = mutableListOf<Long>()
        val env =
            harness(
                backgroundScope,
                isAlive = { false },
                sweepProcesses = { drainMs, _ -> sweeps += drainMs },
            )
        env.controller.housekeeping()
        assertEquals(listOf(0L), sweeps)
    }

    @Test
    fun `cancelling observe mid-finalization still deletes current record and never double-finalizes`() = runTest {
        var alive = false
        var sweepCalls = 0
        val enteredSweep = CompletableDeferred<Unit>()
        val releaseSweep = CompletableDeferred<Unit>()
        val env =
            harness(
                backgroundScope,
                isAlive = { alive },
                startSession = { spec ->
                    alive = true
                    SessionRecords(paths.currentSession).write(
                        SessionRecord(
                            spec = spec,
                            pid = 7777,
                            startedAt = 1_000L,
                            lastSeen = 5_000L,
                            phase = SessionPhase.Running,
                        ),
                    )
                },
                sweepProcesses = { drainMs, _ ->
                    if (drainMs > 0L) {
                        sweepCalls++
                        enteredSweep.complete(Unit)
                        releaseSweep.await()
                    }
                },
            )
        assertTrue(env.controller.launch(LaunchTarget.Tool(BuiltinTool.Notepad)) is LaunchResult.Started)
        alive = false

        val observer = launch { env.controller.refresh() }
        enteredSweep.await()
        observer.cancel()
        releaseSweep.complete(Unit)
        observer.join()

        // NonCancellable finalization must have removed current.json so a follow-up refresh does not re-finalize.
        assertFalse("current.json must be deleted even if caller cancelled", paths.currentSession.exists())
        env.controller.refresh()
        assertEquals("finalizer must run exactly once", 1, sweepCalls)
    }

    private data class Harness(
        val runtime: RuntimeManager,
        val library: GameLibrary,
        val controller: SessionController,
    )

    private suspend fun harness(
        scope: kotlinx.coroutines.CoroutineScope,
        installRuntime: Boolean = true,
        isAlive: () -> Boolean = { false },
        startSession: (SessionSpec) -> Unit = {},
        resumeSession: () -> Unit = {},
        killServer: (SessionSpec) -> Unit = {},
        killServerForce: (SessionSpec) -> Unit = {},
        killPid: (Int) -> Unit = {},
        sweepProcesses: suspend (Long, ((String) -> Unit)?) -> Unit = { _, _ -> },
        clearSessionTask: () -> Unit = {},
    ): Harness {
        val runtime =
            RuntimeManager(
                recipe = recipe,
                paths = paths,
                scope = scope,
                io = Dispatchers.IO,
                downloader = Downloader("AmphoraTest", Dispatchers.IO, attempts = 1),
                freeSpace = { 10L shl 30 },
            )
        runtime.state.first { it !is RuntimeState.Checking }
        if (installRuntime && runtime.current == null) {
            runtime.install()
            assertTrue(
                runtime.state.first {
                    it is RuntimeState.Ready || it is RuntimeState.Failed
                } is RuntimeState.Ready,
            )
        }
        val settings = SettingsRepository(SettingsStore(paths, Dispatchers.IO), recipe)
        val prefixes =
            PrefixStore(
                paths = paths,
                recipe = recipe,
                io = Dispatchers.IO,
                initializer =
                PrefixInitializer { prefix, _, _ ->
                    File(prefix, "dosdevices").mkdirs()
                    File(prefix, "drive_c/windows/system32").mkdirs()
                    File(prefix, "drive_c/users/steamuser").mkdirs()
                    File(prefix, "system.reg").writeText("WINE REGISTRY Version 2\n")
                },
                freeSpace = { 10L shl 30 },
            )
        val planner = SessionPlanner(paths, recipe, prefixes, settings) { ScreenSize(1904, 3040) }
        val library = GameLibrary(paths, Dispatchers.IO, scope) { _, _ -> }
        val logs = LogStore(null, paths, Dispatchers.IO)
        val controller =
            SessionController(
                context = null,
                paths = paths,
                runtime = runtime,
                planner = planner,
                prefixes = prefixes,
                library = library,
                logs = logs,
                scope = scope,
                io = Dispatchers.IO,
                isAlive = isAlive,
                startSession = startSession,
                resumeSession = resumeSession,
                killServer = killServer,
                killServerForce = killServerForce,
                killPid = killPid,
                sweepProcesses = sweepProcesses,
                clearSessionTask = clearSessionTask,
                reportTimeoutMs = 500L,
                endGraceMs = 150L,
                killGraceMs = 150L,
                finalizeDrainMs = 50L,
            )
        return Harness(runtime, library, controller)
    }

    private fun buildArchive(dest: File): File {
        val manifest =
            RuntimeManifest(
                name = RUNTIME_NAME,
                abi = "arm64-v8a",
                minSdk = 30,
                wine = WineInfo("11.0", "deadbeef", "wine-11.0", listOf("aarch64")),
                loader = "lib/wine/aarch64-unix/wine",
                server = "bin/wineserver",
                libraryPath = listOf("lib", "lib/wine/aarch64-unix"),
                files = PAYLOAD.size,
                bytes = PAYLOAD.values.sumOf { it.encodeToByteArray().size.toLong() },
            )
        val tar = TarWriter()
        tar.file(
            RuntimeManifest.FILE_NAME,
            AmphoraJson.encodeToString(RuntimeManifest.serializer(), manifest),
            MODE_FILE,
        )
        for ((rel, text) in PAYLOAD) {
            tar.file(rel, text, if (rel in EXECUTABLES) MODE_EXEC else MODE_FILE)
        }
        tar.end()
        XZOutputStream(dest.outputStream(), LZMA2Options(1)).use { it.write(tar.bytes()) }
        return dest
    }

    private fun fileSha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

    private fun pe(): ByteArray {
        val buffer = ByteBuffer.allocate(0x200).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put(0, 'M'.code.toByte()).put(1, 'Z'.code.toByte()).putInt(0x3c, 0x80)
        buffer.put(0x80, 'P'.code.toByte()).put(0x81, 'E'.code.toByte()).putShort(0x84, 0x8664.toShort())
        return buffer.array()
    }

    private companion object {
        const val RUNTIME_NAME = "amphora-wine-11.0-session-test"
        const val PACING_LINE =
            "pacing frames=1500 windowS=25.0 avgFps=60.0 low1Fps=52.1 p50Ms=16.67 p95Ms=17.10 p99Ms=19.20 " +
                "jitterP95Ms=0.80 avgWatts=na powerSamples=0 onAc=true tempStartC=33.0 tempEndC=35.5"
        val PAYLOAD =
            linkedMapOf(
                "lib/wine/aarch64-unix/wine" to "loader",
                "bin/wineserver" to "server",
                "share/wine/wine.inf" to "; inf\n",
            )
        val EXECUTABLES = setOf("lib/wine/aarch64-unix/wine", "bin/wineserver")
    }
}
