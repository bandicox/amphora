package build.amphora.sdk.internal.session

import build.amphora.sdk.engine.InstalledRuntime
import build.amphora.sdk.engine.RuntimeManifest
import build.amphora.sdk.engine.WineInfo
import build.amphora.sdk.internal.AmphoraPaths
import build.amphora.sdk.library.AddResult
import build.amphora.sdk.library.Game
import build.amphora.sdk.library.GameLibrary
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class ShaderCacheCoordinatorTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var paths: AmphoraPaths
    private lateinit var installed: InstalledRuntime
    private lateinit var logFile: File

    @Before
    fun setUp() {
        paths = AmphoraPaths(temp.newFolder("files"), temp.newFolder("cache"), temp.newFolder("sideload"))
        installed =
            InstalledRuntime(
                manifest =
                RuntimeManifest(
                    name = "test-runtime",
                    abi = "arm64-v8a",
                    minSdk = 30,
                    wine = WineInfo("11.0", "deadbeef", "wine-11.0", listOf("aarch64")),
                    loader = "lib/wine/aarch64-unix/wine",
                    server = "bin/wineserver",
                    libraryPath = listOf("lib"),
                    files = 0,
                    bytes = 0,
                ),
                dir = temp.newFolder("runtime"),
            )
        logFile = temp.newFile("session.log")
    }

    @After
    fun tearDown() {
        ioScope.cancel()
    }

    @Test
    fun `removing a game cancels and joins its in-flight upload before the cache is deleted`() = runTest {
        val uploading = CountDownLatch(1)
        lateinit var shaders: ShaderCacheCoordinator
        lateinit var backend: FakeShaderBackend
        val library =
            GameLibrary(paths, Dispatchers.IO, ioScope) { game, _ ->
                // AmphoraSdk's removal hook: stop uploads first, then trash the cache.
                shaders.cancelUploads(game.id)
                backend.events += "cache-deleted:${game.id}"
                paths.gameCache(game.id).deleteRecursively()
            }
        val game = addGame(library)
        backend =
            FakeShaderBackend(
                inspect = { pending(game) },
                upload = { request, isCancelled ->
                    uploading.countDown()
                    while (!isCancelled()) Thread.sleep(1)
                    // A late write after cancellation would land here if remove did not join.
                    File(request.cacheDirPath, "fossilize").mkdirs()
                    ShaderCacheSync.UploadOutcome(status = "cancelled")
                },
            )
        shaders = coordinator(backend, library, ioScope)
        shaders.uploadAfterSession(game.id, logFile) {}
        assertTrue(uploading.await(10, TimeUnit.SECONDS))
        assertNull(library.remove(game.id))
        val id = game.id
        assertEquals(
            listOf(
                "inspect:$id",
                "schedule:$id",
                "upload:$id",
                "upload-done:$id",
                "cancel-scheduled:$id",
                "cache-deleted:$id",
            ),
            backend.events,
        )
        assertFalse("no orphan cache directory", paths.gameCache(id).exists())
    }

    @Test
    fun `an upload never schedules or runs for a game removed while it was inspected`() = runTest {
        val library = GameLibrary(paths, Dispatchers.IO, ioScope) { _, _ -> }
        val game = addGame(library)
        val backend =
            FakeShaderBackend(
                inspect = {
                    runBlocking { library.remove(game.id) }
                    pending(game)
                },
                schedule = { _, _ -> true },
            )
        coordinator(backend, library, this).uploadAfterSession(game.id, logFile) {}
        advanceUntilIdle()
        assertEquals(listOf("inspect:${game.id}"), backend.events)
    }

    @Test
    fun `upload failures are logged and never escape to the host scope`() = runTest {
        val library = GameLibrary(paths, Dispatchers.IO, ioScope) { _, _ -> }
        val game = addGame(library)
        val backend = FakeShaderBackend(inspect = { error("disk on fire") })
        // runTest fails on any uncaught exception in its children: the coordinator's scope here.
        coordinator(backend, library, this).uploadAfterSession(game.id, logFile) {}
        coordinator(
            FakeShaderBackend(),
            library,
            this,
            shaderCloudMode = { throw IllegalStateException("settings unreadable") },
        ).uploadAfterSession(game.id, logFile) {}
        advanceUntilIdle()
        assertEquals(listOf("inspect:${game.id}"), backend.events)
    }

    @Test
    fun `cancelling without an upload in flight still drops the scheduled job`() = runTest {
        val backend = FakeShaderBackend()
        coordinator(backend, GameLibrary(paths, Dispatchers.IO, ioScope) { _, _ -> }, this)
            .cancelUploads("g1")
        assertEquals(listOf("cancel-scheduled:g1"), backend.events)
    }

    @Test
    fun `nothing is uploaded without a configured cloud`() = runTest {
        val library = GameLibrary(paths, Dispatchers.IO, ioScope) { _, _ -> }
        val game = addGame(library)
        val backend = FakeShaderBackend(inspect = { pending(game) })
        coordinator(backend, library, this, baseUrl = " ").uploadAfterSession(game.id, logFile) {}
        advanceUntilIdle()
        assertEquals(emptyList<String>(), backend.events)
    }

    private fun coordinator(
        backend: ShaderCacheCoordinator.Backend,
        library: GameLibrary,
        scope: CoroutineScope,
        baseUrl: String = "https://cache.test",
        shaderCloudMode: suspend (Game) -> String = { "sync" },
    ) = ShaderCacheCoordinator(
        paths = paths,
        library = library,
        scope = scope,
        io = EmptyCoroutineContext,
        baseUrl = baseUrl,
        installedRuntime = { installed },
        shaderCloudMode = shaderCloudMode,
        backend = backend,
    )

    private fun pending(game: Game) = ShaderCacheSync.PendingUpload(
        "ready",
        request =
        ShaderCacheSync.UploadRequest(
            baseUrl = "https://cache.test",
            bucket = "vk",
            gameId = game.id,
            exeSha256 = game.exeSha256,
            exeName = "Sample.exe",
            runtimeName = "test-runtime",
            cacheDirPath = paths.gameCache(game.id).path,
        ),
        fileCount = 1,
        totalBytes = 64,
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
}
