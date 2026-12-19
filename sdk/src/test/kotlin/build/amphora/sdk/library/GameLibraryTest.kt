package build.amphora.sdk.library

import build.amphora.sdk.engine.Component
import build.amphora.sdk.engine.Recipe
import build.amphora.sdk.engine.RuntimeArtifact
import build.amphora.sdk.internal.AmphoraPaths
import build.amphora.sdk.settings.EffectiveConfig
import build.amphora.sdk.settings.SettingsRepository
import build.amphora.sdk.settings.SettingsStore
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.Locale
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GameLibraryTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var savedLocale: Locale

    @Before
    fun setUp() {
        savedLocale = Locale.getDefault()
        Locale.setDefault(Locale.ENGLISH)
    }

    @After
    fun tearDown() {
        Locale.setDefault(savedLocale)
    }

    @Test
    fun `a meaningful exe name is the title`() {
        assertEquals("HollowKnight", title("/sdcard/Games/Hollow Knight/HollowKnight.exe"))
        assertEquals("Celeste", title("/sdcard/Games/Celeste/Celeste.EXE"))
        assertEquals("MyGame", title("/g/MyGame/MyGame-Win64-Shipping.exe"))
        assertEquals("Game2", title("/sdcard/Games/X/game2.exe"))
    }

    @Test
    fun `build and architecture suffixes are trimmed and ascii words are spaced`() {
        assertEquals("Veloren", title("/storage/emulated/0/Games/veloren-voxygen.exe"))
        assertEquals("Hades", title("/storage/emulated/0/Games/Hades-Win64-Shipping.exe"))
        assertEquals("Computerz", title("/storage/emulated/0/Games/computerz_cn.exe"))
        assertEquals("Hollow Knight", title("/sdcard/Games/hollow_knight/Game.exe"))
    }

    @Test
    fun `cjk and already formatted names are kept`() {
        assertEquals("黑神话悟空", title("/storage/emulated/0/Games/黑神话悟空.exe"))
        assertEquals("Hollow Knight", title("/storage/emulated/0/Games/Hollow Knight.exe"))
        assertEquals("FexTest", title("/storage/emulated/0/Games/FexTest.exe"))
    }

    @Test
    fun `a title is never borrowed from a shared storage folder`() {
        assertEquals("Game", title("/storage/emulated/0/Games/game.exe"))
        assertEquals("Main", title("/storage/emulated/0/Games/Bin64/main.exe"))
        assertEquals("Celeste", title("/storage/emulated/0/Games/Celeste/Start-Win64.exe"))
    }

    @Test
    fun `a generic exe name takes the name of its folder`() {
        assertEquals("Hollow Knight", title("/sdcard/Games/Hollow Knight/Game.exe"))
        assertEquals("Terraria", title("/sdcard/Games/Terraria/LAUNCHER.exe"))
        assertEquals("Outer Wilds", title("/sdcard/Games/Outer Wilds/Game-Win64-Shipping.exe"))
        assertEquals("Doom", title("/sdcard/Games/Doom/start_x86.exe"))
        assertEquals("Doom", title("/sdcard/Games/Doom/main.x64.exe"))
    }

    @Test
    fun `generic folders are skipped on the way up`() {
        assertEquals("Satisfactory", title("/sdcard/Games/Satisfactory/bin/x64/Game.exe"))
        assertEquals("Satisfactory", title("/sdcard/Games/Satisfactory/Win64/Shipping/Client.exe"))
    }

    @Test
    fun `an exe name made only of platform tags is generic`() {
        assertEquals("Outer Wilds", title("/sdcard/Games/Outer Wilds/Win64.exe"))
        assertEquals("Outer Wilds", title("/sdcard/Games/Outer Wilds/x64.exe"))
        assertEquals("Outer Wilds", title("/sdcard/Games/Outer Wilds/Win64-Shipping.exe"))
    }

    @Test
    fun `without a meaningful folder the exe name stays`() {
        assertEquals("Game", title("/Game.exe"))
        assertEquals("Game", title("/bin/x64/Game.exe"))
        assertEquals("Game", title("Game.exe"))
    }

    @Test
    fun `the AppID is read from steam_appid next to the exe`() {
        assertEquals(440L, appId("440"))
        assertEquals("whitespace and newlines are trimmed", 1_245_620L, appId("  1245620\r\n"))
        assertEquals("64 bytes are still read", 440L, appId("440".padEnd(64)))
    }

    @Test
    fun `invalid AppIDs are ignored`() {
        for (text in listOf("", "0", "-1", "abc", "440 extra", "1e3", "99999999999999999999")) {
            assertNull(text, appId(text))
        }
        assertNull("more than 64 bytes", appId("440".padEnd(65)))
    }

    @Test
    fun `no directory, no file or a directory in its place means no AppID`() {
        assertNull(GameLibrary.detectAppId(null))
        assertNull(GameLibrary.detectAppId(temp.newFolder("empty")))
        val dir = temp.newFolder("odd")
        File(dir, "steam_appid.txt").mkdir()
        assertNull(GameLibrary.detectAppId(dir))
        assertNull(GameLibrary.detectAppId(File(temp.root, "missing")))
    }

    @Test
    fun `nested binaries infer game root without climbing into storage roots and find root steam_appid`() = runTest {
        val gameRoot = temp.newFolder("storage", "Games", "Cyberpunk")
        File(gameRoot, "steam_appid.txt").writeText("1091500\n")
        val binDir = File(gameRoot, "bin/x64").apply { mkdirs() }
        val exe = File(binDir, "Cyberpunk2077.exe").apply { writeBytes(pe()) }

        val library = library(backgroundScope)
        val added = library.add(exe) as AddResult.Added
        assertEquals(gameRoot.canonicalFile, added.game.directory.canonicalFile)
        assertEquals(binDir.canonicalFile, added.game.exeDirectory.canonicalFile)
        assertEquals(1091500L, added.game.detectedAppId)

        val downloadBin = temp.newFolder("Download", "x86")
        val standalone = File(downloadBin, "hello.exe")
        assertEquals(downloadBin, Game.inferRoot(standalone))
    }

    @Test
    fun `a passed AppID is stored even without steam_appid and wins over it`() = runTest {
        val dir = temp.newFolder("Games", "TeamFortress2")
        val exe = File(dir, "hl2.exe").apply { writeBytes(pe()) }
        val library = library(backgroundScope)

        val added = library.add(exe, detectedAppId = 440L) as AddResult.Added
        assertEquals(440L, added.game.detectedAppId)

        File(dir, "steam_appid.txt").writeText("70\n")
        val exe2 = File(dir, "tf2.exe").apply { writeBytes(pe()) }
        val added2 = library.add(exe2, detectedAppId = 440L) as AddResult.Added
        assertEquals(440L, added2.game.detectedAppId)
    }

    @Test
    fun `a non-positive passed AppID falls back to steam_appid detection`() = runTest {
        val dir = temp.newFolder("Games", "Portal")
        File(dir, "steam_appid.txt").writeText("400\n")
        val exe = File(dir, "portal.exe").apply { writeBytes(pe()) }
        val library = library(backgroundScope)

        val added = library.add(exe, detectedAppId = 0L) as AddResult.Added
        assertEquals(400L, added.game.detectedAppId)
    }

    @Test
    fun `refresh keeps a passed AppID without steam_appid and takes one that appears`() = runTest {
        val dir = temp.newFolder("Games", "TeamFortress2")
        val exe = File(dir, "hl2.exe").apply { writeBytes(pe()) }
        val library = library(backgroundScope)
        val id = (library.add(exe, detectedAppId = 440L) as AddResult.Added).game.id

        assertNull(library.refresh(id))
        assertEquals(440L, library.find(id)?.detectedAppId)

        File(dir, "steam_appid.txt").writeText("70\n")
        assertNull(library.refresh(id))
        assertEquals(70L, library.find(id)?.detectedAppId)
    }

    @Test
    fun `a passed AppID resolves into the effective config`() = runTest {
        val dir = temp.newFolder("Games", "TeamFortress2")
        val exe = File(dir, "hl2.exe").apply { writeBytes(pe()) }
        val paths = AmphoraPaths(temp.newFolder("files"), temp.newFolder("cache"), null)
        val library = GameLibrary(paths, EmptyCoroutineContext, backgroundScope) { _, _ -> }

        val added = library.add(exe, detectedAppId = 440L) as AddResult.Added

        val repo = SettingsRepository(SettingsStore(paths, EmptyCoroutineContext), recipe())
        val config = EffectiveConfig.build(repo.resolve(added.game), emptyMap(), added.game.detectedAppId)
        assertEquals(440L, config.steamAppId)
        assertEquals("440", config.envMap()["SteamAppId"])
        assertEquals("440", config.envMap()["SteamGameId"])
    }

    @Test
    fun `the same file under another spelling of its path is the same game`() = runTest {
        val dir = temp.newFolder("storage", "Games")
        val exe = File(dir, "Game.exe").apply { writeBytes(pe()) }
        val link = File(temp.root, "sdcard")
        Files.createSymbolicLink(link.toPath(), requireNotNull(dir.parentFile).toPath())
        val library = library(backgroundScope)

        val added = library.add(exe) as AddResult.Added
        assertEquals(exe.canonicalPath, added.game.exePath)
        for (other in listOf(File(link, "Games/Game.exe"), File(dir, "../Games/./Game.exe"))) {
            assertEquals(AddResult.AlreadyAdded(added.game), library.add(other))
        }
        assertEquals(1, library.games.value?.size)
    }

    @Test
    fun `remove is refused while a session is busy`() = runTest {
        val dir = temp.newFolder("busy")
        val exe = File(dir, "Game.exe").apply { writeBytes(pe()) }
        var busy = true
        val library =
            GameLibrary(
                AmphoraPaths(temp.newFolder("files"), temp.newFolder("cache"), null),
                EmptyCoroutineContext,
                backgroundScope,
                sessionBusy = { busy },
            ) { _, _ -> }

        val added = library.add(exe) as AddResult.Added
        assertEquals("Cannot remove game while a session is running", library.remove(added.game.id))
        assertEquals(1, library.games.value?.size)

        busy = false
        assertNull(library.remove(added.game.id))
        assertEquals(0, library.games.value?.size)
    }

    @Test
    fun `setHidden persists across reloads without disturbing other fields`() = runTest {
        val dir = temp.newFolder("hide")
        val exe = File(dir, "Game.exe").apply { writeBytes(pe()) }
        val paths = AmphoraPaths(temp.newFolder("files"), temp.newFolder("cache"), null)
        val first = GameLibrary(paths, EmptyCoroutineContext, backgroundScope) { _, _ -> }

        val added = first.add(exe, title = "My Custom Title") as AddResult.Added
        assertEquals("My Custom Title", added.game.title)
        assertEquals(false, added.game.hidden)

        assertNull(first.setHidden(added.game.id, true))
        assertEquals(true, first.find(added.game.id)?.hidden)

        val reloaded = GameLibrary(paths, EmptyCoroutineContext, backgroundScope) { _, _ -> }
        assertEquals("Game is no longer in the library", reloaded.setHidden("missing", true))
        assertEquals(true, reloaded.find(added.game.id)?.hidden)
        assertEquals("My Custom Title", reloaded.find(added.game.id)?.title)

        assertNull(reloaded.setHidden(added.game.id, false))
        assertEquals(false, reloaded.find(added.game.id)?.hidden)
    }

    @Test
    fun `setExecutable preserves identity and recomputes PE metadata`() = runTest {
        val dir = temp.newFolder("Games", "Gal")
        val exe1 = File(dir, "Startup.exe").apply { writeBytes(pe(machine = 0x014c)) }
        val exe2 = File(dir, "Game_chs.exe").apply { writeBytes(pe(machine = 0x8664) + byteArrayOf(1, 2, 3, 4)) }
        val library = library(backgroundScope)

        val added = (library.add(exe1, title = "My Gal") as AddResult.Added).game
        library.recordPlay(added.id, startedAt = 1_000L, seconds = 320L)
        val before = requireNotNull(library.find(added.id))
        assertEquals(PeArch.X86, before.arch)

        assertNull(library.setExecutable(added.id, exe2))
        val after = requireNotNull(library.find(added.id))
        assertEquals(before.id, after.id)
        assertEquals(before.title, after.title)
        assertEquals(before.prefixId, after.prefixId)
        assertEquals(320L, after.playSeconds)
        assertEquals(exe2.canonicalPath, after.exePath)
        assertEquals(PeArch.X64, after.arch)
        assertEquals(exe2.length(), after.exeSize)
        assert(after.exeSha256 != before.exeSha256)
    }

    @Test
    fun `setExecutable rejects busy, missing, non-PE, root mismatch, and duplicate exe`() = runTest {
        val dir = temp.newFolder("Games", "Dual")
        val exe1 = File(dir, "A.exe").apply { writeBytes(pe()) }
        val exe2 = File(dir, "B.exe").apply { writeBytes(pe() + byteArrayOf(7)) }
        val notPe = File(dir, "readme.txt").apply { writeText("hello") }
        val otherDir = temp.newFolder("Games", "Other")
        val outside = File(otherDir, "C.exe").apply { writeBytes(pe() + byteArrayOf(9)) }
        var busy = false
        val library =
            GameLibrary(
                AmphoraPaths(temp.newFolder("files"), temp.newFolder("cache"), null),
                EmptyCoroutineContext,
                backgroundScope,
                sessionBusy = { busy },
            ) { _, _ -> }

        val g1 = (library.add(exe1) as AddResult.Added).game
        val g2 = (library.add(exe2) as AddResult.Added).game

        busy = true
        assertEquals("Cannot change executable while a session is running", library.setExecutable(g1.id, outside))
        busy = false

        assertEquals("File not found or unreadable", library.setExecutable(g1.id, File(dir, "nope.exe")))
        assertEquals("Not a valid Windows executable", library.setExecutable(g1.id, notPe))
        assertEquals("Executable is already used by ${g2.title}", library.setExecutable(g1.id, exe2))
        assertEquals(
            "Game root directory does not contain this executable",
            library.setExecutable(g1.id, outside, rootDir = dir),
        )
        // Without explicit rootDir, retargeting outside clears rootPath and follows inferRoot(outside).
        assertNull(library.setExecutable(g1.id, outside))
        assertEquals(otherDir.canonicalFile, library.find(g1.id)?.directory?.canonicalFile)
    }

    @Test
    fun `setExecutable keeps drive D on the game folder when the new exe sits in a subfolder`() = runTest {
        val root = temp.newFolder("Games", "Foo")
        val bin = File(root, "bin/x64").apply { mkdirs() }
        val main = File(bin, "Foo.exe").apply { writeBytes(pe()) }
        val tools = File(root, "Tools").apply { mkdirs() }
        val tool = File(tools, "Editor.exe").apply { writeBytes(pe() + byteArrayOf(5)) }
        val library = library(backgroundScope)

        val game = (library.add(main) as AddResult.Added).game
        assertNull(game.rootPath)
        assertEquals(root.canonicalFile, game.directory.canonicalFile)

        assertNull(library.setExecutable(game.id, tool))
        val switched = requireNotNull(library.find(game.id))
        assertEquals(root.canonicalPath, switched.rootPath)
        assertEquals(root.canonicalFile, switched.directory.canonicalFile)

        // Back to an exe whose inferred root is the pinned one: the pin is dropped again.
        assertNull(library.setExecutable(game.id, main, rootDir = null))
        val restored = requireNotNull(library.find(game.id))
        assertNull(restored.rootPath)
        assertEquals(root.canonicalFile, restored.directory.canonicalFile)
    }

    @Test
    fun `setExecutable keeps a rename that lands while hashing`() = runTest {
        val dir = temp.newFolder("Games", "Race")
        val exe1 = File(dir, "A.exe").apply { writeBytes(pe()) }
        val exe2 = File(dir, "B.exe").apply { writeBytes(pe() + byteArrayOf(3)) }
        val library = library(backgroundScope)
        val game = (library.add(exe1) as AddResult.Added).game
        assertNull(library.setHidden(game.id, true))

        assertNull(library.setExecutable(game.id, exe2))
        val after = requireNotNull(library.find(game.id))
        assertEquals(true, after.hidden)
        assertEquals(exe2.canonicalPath, after.exePath)
    }

    private fun library(scope: CoroutineScope) = GameLibrary(
        AmphoraPaths(temp.newFolder("files"), temp.newFolder("cache"), null),
        EmptyCoroutineContext,
        scope,
    ) {
            _,
            _,
        ->
    }

    private fun recipe() = Recipe(
        id = "test",
        runtime = RuntimeArtifact("runtime", "https://example.invalid/runtime.tar.gz", "0".repeat(64), 1, 1, 1),
        components = setOf(Component.Wine),
    )

    /** The least PeInfo takes for a Windows executable (default x86_64). */
    private fun pe(machine: Int = 0x8664): ByteArray {
        val buffer = ByteBuffer.allocate(0x200).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put(0, 'M'.code.toByte()).put(1, 'Z'.code.toByte()).putInt(0x3c, 0x80)
        buffer.put(0x80, 'P'.code.toByte()).put(0x81, 'E'.code.toByte()).putShort(0x84, machine.toShort())
        return buffer.array()
    }

    private fun title(path: String) = GameLibrary.suggestTitle(File(path))

    private fun appId(content: String): Long? {
        val dir = temp.newFolder()
        File(dir, "steam_appid.txt").writeText(content)
        return GameLibrary.detectAppId(dir)
    }
}
