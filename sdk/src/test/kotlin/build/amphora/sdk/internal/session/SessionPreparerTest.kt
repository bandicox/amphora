package build.amphora.sdk.internal.session

import build.amphora.sdk.container.PrefixStore
import build.amphora.sdk.engine.Component
import build.amphora.sdk.engine.FossilizeInfo
import build.amphora.sdk.engine.InstalledRuntime
import build.amphora.sdk.engine.MesaInfo
import build.amphora.sdk.engine.Recipe
import build.amphora.sdk.engine.RuntimeArtifact
import build.amphora.sdk.engine.RuntimeManifest
import build.amphora.sdk.engine.WineInfo
import build.amphora.sdk.internal.AmphoraPaths
import build.amphora.sdk.internal.container.PrefixInitializer
import build.amphora.sdk.library.AddResult
import build.amphora.sdk.library.BuiltinTool
import build.amphora.sdk.library.Game
import build.amphora.sdk.library.GameLibrary
import build.amphora.sdk.library.PeArch
import build.amphora.sdk.logs.LogStore
import build.amphora.sdk.session.LaunchStep
import build.amphora.sdk.session.LaunchTarget
import build.amphora.sdk.settings.SettingsRepository
import build.amphora.sdk.settings.SettingsStore
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SessionPreparerTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var paths: AmphoraPaths
    private lateinit var recipe: Recipe
    private lateinit var planner: SessionPlanner
    private lateinit var prefixes: PrefixStore
    private lateinit var logs: LogStore
    private lateinit var installed: InstalledRuntime

    @Before
    fun setUp() {
        paths = AmphoraPaths(temp.newFolder("files"), temp.newFolder("cache"), temp.newFolder("sideload"))
        recipe =
            Recipe(
                id = "test-recipe",
                runtime = RuntimeArtifact("test-runtime", "http://127.0.0.1:1/rt.tar.xz", "ab", 0, 0, 0),
                components = setOf(Component.Wine),
            )
        prefixes =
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
        val settings = SettingsRepository(SettingsStore(paths, Dispatchers.IO), recipe)
        planner = SessionPlanner(paths, recipe, prefixes, settings) { ScreenSize(1904, 3040) }
        logs = LogStore(null, paths, Dispatchers.IO)
        installed = fakeRuntime()
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `prepare reports prefix and shader steps in order`() = runTest {
        val steps = mutableListOf<LaunchStep>()
        val preparer =
            preparer(
                FakeShaderBackend(
                    sync = { onStart, _ ->
                        onStart()
                        ShaderCacheSync.SyncOutcome("downloaded", bucket = "dxvk3-vkd3d3")
                    },
                    replay = { onStart ->
                        onStart()
                        FossilizeReplayer.ReplayOutcome(ran = true, replayedFiles = 1)
                    },
                ),
            )
        preparer.prepare(LaunchTarget.Play(game())) { steps += it }
        assertEquals(
            listOf(LaunchStep.Template, LaunchStep.Prefix, LaunchStep.Shaders, LaunchStep.Shaders),
            steps,
        )
    }

    @Test
    fun `prepare writes the shader sync and replay outcomes to the session log`() = runTest {
        val preparer =
            preparer(
                FakeShaderBackend(
                    sync = { _, _ ->
                        ShaderCacheSync.SyncOutcome(
                            "downloaded",
                            bucket = "dxvk3-vkd3d3",
                            downloaded = true,
                            bytes = 4096,
                            sha256 = "abcdef0123456789",
                            durationMs = 42,
                        )
                    },
                    replay = {
                        FossilizeReplayer.ReplayOutcome(
                            ran = true,
                            replayedFiles = 2,
                            exitCode = 0,
                            completed = 7,
                            total = 9,
                            durationMs = 12,
                        )
                    },
                ),
            )
        val prepared = preparer.prepare(LaunchTarget.Play(game()))
        val lines = File(prepared.spec.logFile).readLines()
        val mode = prepared.config.shaderCloud
        assertTrue(
            "amphora: shader-cache sync: mode=$mode bucket=dxvk3-vkd3d3 status=downloaded " +
                "bytes=4096 sha=abcdef012345 42ms" in lines,
        )
        assertTrue("amphora: fossilize-replay: files=2 exit=0 progress=7/9 12ms" in lines)
    }

    @Test
    fun `shader sync and replay outcomes never fail the launch`() = runTest {
        val preparer =
            preparer(
                FakeShaderBackend(
                    sync = { _, _ -> ShaderCacheSync.SyncOutcome("error", durationMs = 5) },
                    replay = { FossilizeReplayer.ReplayOutcome(ran = false, reason = "missing binary") },
                ),
            )
        val prepared = preparer.prepare(LaunchTarget.Play(game()))
        assertTrue(prepared.spec.id.isNotEmpty())
        val lines = File(prepared.spec.logFile).readLines()
        assertTrue(
            lines.any { it.startsWith("amphora: shader-cache sync: mode=") && it.contains("status=error") },
        )
        assertTrue("amphora: fossilize-replay: skipped (missing binary)" in lines)
    }

    @Test
    fun `prepare skips shader stages for built-in tools`() = runTest {
        val backend = FakeShaderBackend()
        val prepared = preparer(backend).prepare(LaunchTarget.Tool(BuiltinTool.Notepad))
        assertEquals(emptyList<String>(), backend.events)
        val text = File(prepared.spec.logFile).readText()
        assertFalse(text.contains("shader-cache sync"))
        assertFalse(text.contains("fossilize-replay"))
    }

    @Test
    fun `prepare exports the read-only fossilize pool into the session env`() = runTest {
        val pool = FossilizeReplayer.poolDir(paths.gameCache("cool")).apply { mkdirs() }
        val foz = File(pool, "local.foz").apply { writeBytes(ByteArray(128)) }
        val prepared = preparer().prepare(LaunchTarget.Play(game()))
        assertTrue("plan must record shaders", prepared.spec.env.containsKey("FOSSILIZE_DUMP_PATH"))
        assertEquals(foz.path, prepared.spec.env["FOSSILIZE_DUMP_PATH_READ_ONLY"])
    }

    @Test
    fun `prepare cancels a pending upload job for the game being launched`() = runTest {
        val backend = FakeShaderBackend()
        preparer(backend).prepare(LaunchTarget.Play(game()))
        assertEquals(listOf("cancel-scheduled:cool", "sync:cool", "replay"), backend.events)
    }

    @Test
    fun `a launch cancelled during the shader sync skips the replay and writes no session log`() = runTest {
        lateinit var launch: Job
        val backend =
            FakeShaderBackend(
                sync = { _, _ ->
                    launch.cancel()
                    ShaderCacheSync.SyncOutcome("cancelled")
                },
            )
        launch = launch { preparer(backend).prepare(LaunchTarget.Play(game())) }
        launch.join()
        assertTrue(launch.isCancelled)
        assertEquals(listOf("cancel-scheduled:cool", "sync:cool"), backend.events)
        assertTrue(paths.logs.listFiles().orEmpty().none { it.isFile })
    }

    @Test
    fun `a relaunch cancels and joins the game's in-flight upload before syncing`() = runTest {
        val library = GameLibrary(paths, Dispatchers.IO, scope) { _, _ -> }
        val game = addGame(library)
        val uploading = CountDownLatch(1)
        val request =
            ShaderCacheSync.UploadRequest(
                baseUrl = "https://cache.test",
                bucket = "vk",
                gameId = game.id,
                exeSha256 = game.exeSha256,
                exeName = "Sample.exe",
                runtimeName = "test-runtime",
                cacheDirPath = paths.gameCache(game.id).path,
            )
        val backend =
            FakeShaderBackend(
                inspect = { ShaderCacheSync.PendingUpload("ready", request = request, fileCount = 1, totalBytes = 64) },
                upload = { _, isCancelled ->
                    uploading.countDown()
                    // A transfer in flight polls for cancellation between chunks, like uploadDelta.
                    while (!isCancelled()) Thread.sleep(1)
                    ShaderCacheSync.UploadOutcome(status = "cancelled")
                },
            )
        val shaders = coordinator(backend, library, baseUrl = "https://cache.test")
        shaders.uploadAfterSession(game.id, File(temp.root, "ended.log")) {}
        assertTrue(uploading.await(10, TimeUnit.SECONDS))
        preparer(shaders = shaders).prepare(LaunchTarget.Play(game))
        val id = game.id
        assertEquals(
            listOf(
                "inspect:$id",
                "schedule:$id",
                "upload:$id",
                "upload-done:$id",
                "cancel-scheduled:$id",
                "sync:$id",
                "replay",
            ),
            backend.events,
        )
    }

    @Test
    fun `prepare fails when the runtime is gone`() = runTest {
        try {
            preparer(installedRuntime = { null }).prepare(LaunchTarget.Tool(BuiltinTool.Notepad))
            fail("expected IOException")
        } catch (e: IOException) {
            assertEquals("Runtime was removed", e.message)
        }
    }

    @Test
    fun `prepare propagates cancellation`() = runTest {
        val cancelled = Job().apply { cancel() }
        try {
            preparer(io = cancelled).prepare(LaunchTarget.Tool(BuiltinTool.Notepad))
            fail("expected CancellationException")
        } catch (_: CancellationException) {
        }
    }

    @Test
    fun `real sync and replay paths produce deterministic skipped lines`() = runTest {
        val preparer = preparer(ShaderCacheCoordinator.DefaultBackend(null))
        val prepared = preparer.prepare(LaunchTarget.Play(game()))
        val mode = prepared.config.shaderCloud
        val lines = File(prepared.spec.logFile).readLines()
        // No shaderCacheUrl in the recipe and an empty pool: both stages report cleanly, launch continues.
        assertTrue(
            lines.any {
                it.startsWith("amphora: shader-cache sync: mode=$mode") && it.contains("status=no_url")
            },
        )
        assertTrue("amphora: fossilize-replay: skipped (up to date)" in lines)
    }

    private fun preparer(
        backend: ShaderCacheCoordinator.Backend = FakeShaderBackend(),
        io: CoroutineContext = Dispatchers.IO,
        installedRuntime: () -> InstalledRuntime? = { installed },
        shaders: ShaderCacheCoordinator = coordinator(backend, installedRuntime = installedRuntime),
    ) = SessionPreparer(
        context = null,
        paths = paths,
        planner = planner,
        prefixes = prefixes,
        logs = logs,
        io = io,
        installedRuntime = installedRuntime,
        shaders = shaders,
    )

    private fun coordinator(
        backend: ShaderCacheCoordinator.Backend,
        library: GameLibrary = GameLibrary(paths, Dispatchers.IO, scope) { _, _ -> },
        baseUrl: String? = recipe.shaderCacheUrl,
        installedRuntime: () -> InstalledRuntime? = { installed },
    ) = ShaderCacheCoordinator(
        paths = paths,
        library = library,
        scope = scope,
        io = Dispatchers.IO,
        baseUrl = baseUrl,
        installedRuntime = installedRuntime,
        shaderCloudMode = { "sync" },
        backend = backend,
    )

    private suspend fun addGame(library: GameLibrary): Game {
        val exe = File(temp.newFolder("Games", "Sample"), "Sample.exe").apply { writeBytes(pe()) }
        return (library.add(exe) as AddResult.Added).game
    }

    private fun pe(): ByteArray {
        val buffer = ByteBuffer.allocate(0x200).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put(0, 'M'.code.toByte()).put(1, 'Z'.code.toByte()).putInt(0x3c, 0x80)
        buffer.put(0x80, 'P'.code.toByte()).put(0x81, 'E'.code.toByte()).putShort(0x84, 0x8664.toShort())
        return buffer.array()
    }

    private fun fakeRuntime(): InstalledRuntime {
        val dir = temp.newFolder("runtime")
        File(dir, "lib/libVkLayer_fossilize.so").apply {
            parentFile?.mkdirs()
            writeText("layer")
        }
        File(dir, "lib/hw/vulkan.turnip.so").apply {
            parentFile?.mkdirs()
            writeText("hal")
        }
        File(dir, "bin/fossilize-replay").apply {
            parentFile?.mkdirs()
            writeText("replay")
        }
        return InstalledRuntime(
            manifest =
            RuntimeManifest(
                name = "test-runtime",
                abi = "arm64-v8a",
                minSdk = 30,
                wine = WineInfo("11.0", "deadbeef", "wine-11.0", listOf("aarch64")),
                mesa = MesaInfo(version = "25.0", vulkanDriver = "lib/hw/vulkan.turnip.so"),
                fossilize = FossilizeInfo(commit = "abc"),
                loader = "lib/wine/aarch64-unix/wine",
                server = "bin/wineserver",
                libraryPath = listOf("lib"),
                files = 3,
                bytes = 3,
            ),
            dir = dir,
        )
    }

    private fun game(id: String = "cool"): Game {
        val exe = File(temp.newFolder("game-$id"), "Cool.exe").apply { writeBytes(ByteArray(16)) }
        return Game(
            id = id,
            title = "Cool Game",
            exePath = exe.path,
            exeSha256 = "a".repeat(64),
            exeSize = exe.length(),
            arch = PeArch.Arm64ec,
            addedAt = 1L,
        )
    }
}
