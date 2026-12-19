package build.amphora.sdk.container

import build.amphora.sdk.engine.Component
import build.amphora.sdk.engine.D3dInfo
import build.amphora.sdk.engine.InstalledRuntime
import build.amphora.sdk.engine.MesaInfo
import build.amphora.sdk.engine.Recipe
import build.amphora.sdk.engine.RuntimeArtifact
import build.amphora.sdk.engine.RuntimeManifest
import build.amphora.sdk.engine.WglInfo
import build.amphora.sdk.engine.WineInfo
import build.amphora.sdk.internal.AmphoraJson
import build.amphora.sdk.internal.AmphoraPaths
import build.amphora.sdk.internal.container.DriveMount
import build.amphora.sdk.internal.container.PrefixDrives
import build.amphora.sdk.internal.container.PrefixInitializer
import build.amphora.sdk.internal.container.PrefixMonoSetup
import build.amphora.sdk.internal.container.PrefixVersionSetter
import build.amphora.sdk.internal.container.PrepareStep
import build.amphora.sdk.internal.container.TemplateRecord
import build.amphora.sdk.internal.container.WineRegistry
import build.amphora.sdk.internal.container.linkDirect3d
import build.amphora.sdk.internal.container.linkFonts
import build.amphora.sdk.internal.container.linkIdenticalFiles
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PrefixStoreTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var paths: AmphoraPaths
    private lateinit var runtime: InstalledRuntime
    private lateinit var primaryStorage: File
    private lateinit var sdCardStorage: File
    private lateinit var defaultMounts: List<DriveMount>
    private val wine = FakeWine()
    private lateinit var savedLocale: Locale

    @Before
    fun setUp() {
        savedLocale = Locale.getDefault()
        Locale.setDefault(Locale.ENGLISH)
        paths = AmphoraPaths(temp.newFolder("files"), temp.newFolder("cache"), null)
        runtime = installRuntime(RUNTIME)
        primaryStorage = temp.newFolder("storage", "emulated", "0")
        sdCardStorage = temp.newFolder("storage", "1234-ABCD")
        defaultMounts = PrefixDrives.assign(primaryStorage)
    }

    @After
    fun tearDown() {
        Locale.setDefault(savedLocale)
    }

    @Test
    fun `the template is what Wine made, with runtime files replaced by links`() = runTest {
        val store = store()
        assertNull(store.template())

        store.prepare("default", runtime, defaultMounts)

        val tree = File(paths.template("test"), "tree")
        for ((path, source) in SYSTEM_FILES) {
            val file = File(tree, path)
            assertTrue(path, Files.isSymbolicLink(file.toPath()))
            assertEquals(path, File(runtime.dir, source).canonicalFile, file.canonicalFile)
            assertFalse("$path is a relative link", Files.readSymbolicLink(file.toPath()).isAbsolute)
        }
        for (path in listOf("system.reg", "user.reg", "userdef.reg", ".update-timestamp", "drive_c/windows/win.ini")) {
            assertTrue(path, Files.isRegularFile(File(tree, path).toPath(), LinkOption.NOFOLLOW_LINKS))
        }
        assertFalse("the server's socket directory is not part of it", File(tree, ".wineserver").exists())
        assertTrue(File(paths.template("test"), "wineboot.log").isFile)

        val info = store.template()!!
        assertEquals("test", info.recipe)
        assertEquals(RUNTIME, info.runtime)
        assertEquals(SYSTEM_FILES.size + FONT_FILES.size + 2, info.links)
        assertEquals(5, info.files)
    }

    @Test
    fun `fonts from share fonts and share wine fonts are linked before wineboot, skipping fon`() = runTest {
        val store = store()
        val dir = store.prepare("g1", runtime, defaultMounts)

        assertEquals(
            "fonts must be linked before wineboot runs",
            setOf("arial.ttf", "tahoma.ttf"),
            wine.fontsAtInit,
        )
        val tree = File(paths.template("test"), "tree")
        for (root in listOf(tree, dir)) {
            for ((path, source) in FONT_FILES) {
                val file = File(root, path)
                assertTrue(path, Files.isSymbolicLink(file.toPath()))
                assertEquals(path, File(runtime.dir, source).canonicalFile, file.canonicalFile)
                assertFalse("$path is a relative link", Files.readSymbolicLink(file.toPath()).isAbsolute)
            }
            assertFalse("bitmap .fon files are not linked", File(root, "drive_c/windows/Fonts/vgasys.fon").exists())
        }
    }

    @Test
    fun `a runtime without share fonts still links Wine's own fonts`() {
        File(runtime.dir, "share/fonts").deleteRecursively()
        val tree = temp.newFolder("tree")
        assertEquals(1, linkFonts(tree, runtime))
        assertTrue(Files.isSymbolicLink(File(tree, "drive_c/windows/Fonts/tahoma.ttf").toPath()))
        assertFalse(File(tree, "drive_c/windows/Fonts/vgasys.fon").exists())
    }

    @Test
    fun `a prefix from an older template format is stale and rebuilt`() = runTest {
        val store = store()
        val dir = store.prepare("g1", runtime, defaultMounts)
        val old =
            AmphoraJson.decodeFromString(PrefixRecord.serializer(), File(dir, PrefixRecord.FILE).readText())
                .copy(templateFormat = TemplateRecord.FORMAT - 1)
        File(dir, PrefixRecord.FILE).writeText(AmphoraJson.encodeToString(PrefixRecord.serializer(), old))

        assertTrue(store.info("g1").stale)
        store.prepare("g1", runtime, defaultMounts)
        assertFalse(store.info("g1").stale)
        val rebuilt = AmphoraJson.decodeFromString(PrefixRecord.serializer(), File(dir, PrefixRecord.FILE).readText())
        assertEquals(TemplateRecord.FORMAT, rebuilt.templateFormat)
    }

    @Test
    fun `a prefix is a copy of the template that links into the runtime`() = runTest {
        val store = store()
        val steps = ArrayList<PrepareStep>()

        val dir = store.prepare("g1", runtime, defaultMounts) { steps += it }

        assertEquals(paths.prefix("g1"), dir)
        assertEquals(listOf(PrepareStep.Template, PrepareStep.Prefix), steps)
        for ((path, source) in SYSTEM_FILES) {
            val file = File(dir, path)
            assertTrue(path, Files.isSymbolicLink(file.toPath()))
            assertEquals(path, File(runtime.dir, source).canonicalFile, file.canonicalFile)
            assertFalse("$path is a relative link", Files.readSymbolicLink(file.toPath()).isAbsolute)
        }
        assertSystemRegMatchesTemplate(systemReg(1), File(dir, "system.reg"))
        assertEquals("[windows]", File(dir, "drive_c/windows/win.ini").readText())
        assertEquals(
            "C: is this prefix's",
            File(dir, "drive_c").canonicalFile,
            File(dir, "dosdevices/c:").canonicalFile,
        )
        assertEquals("/", Files.readSymbolicLink(File(dir, "dosdevices/z:").toPath()).toString())
        assertEquals(primaryStorage.canonicalFile, File(dir, "dosdevices/d:").canonicalFile)
        assertFalse(File(dir, ".wineserver").exists())
        assertEquals("nothing is left of the staging directory", listOf("g1"), paths.prefixes.list()!!.toList())

        val record = AmphoraJson.decodeFromString(PrefixRecord.serializer(), File(dir, PrefixRecord.FILE).readText())
        assertEquals("g1", record.id)
        assertEquals("test", record.recipe)
        assertEquals(RUNTIME, record.runtime)
        assertTrue(record.thin)
    }

    @Test
    fun `users live outside the prefix`() = runTest {
        val dir = store().prepare("g1", runtime, defaultMounts)

        val users = File(dir, "drive_c/users")
        assertTrue(Files.isSymbolicLink(users.toPath()))
        assertEquals(paths.userdata("g1").canonicalFile, users.canonicalFile)
        assertTrue(File(paths.userdata("g1"), "steamuser/Documents").isDirectory)
        assertTrue(File(paths.userdata("g1"), "Public").isDirectory)
    }

    @Test
    fun `Wine runs once, however many prefixes are made`() = runTest {
        val store = store()
        store.prepare("default", runtime, defaultMounts)
        store.prepare("g1", runtime, defaultMounts)
        store.prepare("g2", runtime, defaultMounts)
        store.prepare("g1", runtime, defaultMounts)

        assertEquals(1, wine.runs)
        assertEquals(setOf("default", "g1", "g2"), paths.prefixes.list()!!.toSet())
    }

    @Test
    fun `preparing a current prefix leaves it alone`() = runTest {
        val store = store()
        val dir = store.prepare("g1", runtime, defaultMounts)
        File(dir, "system.reg").writeText("REGEDIT4 system, changed by the game")
        File(dir, "drive_c/Program Files").mkdirs()
        File(dir, "drive_c/Program Files/installed.dll").writeText("x")
        val steps = ArrayList<PrepareStep>()

        store.prepare("g1", runtime, defaultMounts) { steps += it }

        assertEquals(emptyList<PrepareStep>(), steps)
        assertEquals("REGEDIT4 system, changed by the game", File(dir, "system.reg").readText())
        assertTrue(File(dir, "drive_c/Program Files/installed.dll").isFile)
        assertEquals(primaryStorage.canonicalFile, File(dir, "dosdevices/d:").canonicalFile)
    }

    @Test
    fun `removable storage volumes mount as E and are cleaned up when ejected`() = runTest {
        val store = store()
        val withSd = PrefixDrives.assign(primaryStorage, listOf(sdCardStorage))
        val dir = store.prepare("default", runtime, withSd)

        assertEquals(primaryStorage.canonicalFile, File(dir, "dosdevices/d:").canonicalFile)
        assertEquals(sdCardStorage.canonicalFile, File(dir, "dosdevices/e:").canonicalFile)

        // Ejecting the SD card removes E: while keeping D: mounted.
        store.prepare("default", runtime, defaultMounts)
        assertEquals(primaryStorage.canonicalFile, File(dir, "dosdevices/d:").canonicalFile)
        assertFalse(Files.exists(File(dir, "dosdevices/e:").toPath(), LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun `reset drops the prefix and keeps the saves`() = runTest {
        val store = store()
        val dir = store.prepare("g1", runtime, defaultMounts)
        File(dir, "drive_c/users/steamuser/Documents/save.dat").writeText("level 7")
        File(dir, "system.reg").writeText("changed")

        store.reset("g1")
        assertFalse(dir.exists())
        assertEquals("level 7", File(paths.userdata("g1"), "steamuser/Documents/save.dat").readText())

        store.prepare("g1", runtime, defaultMounts)
        assertSystemRegMatchesTemplate(systemReg(1), File(dir, "system.reg"))
        assertEquals("level 7", File(dir, "drive_c/users/steamuser/Documents/save.dat").readText())
        assertTrue("the runtime is untouched", File(runtime.dir, "lib/wine/aarch64-windows/kernel32.dll").isFile)
    }

    @Test
    fun `delete removes the prefix and its users`() = runTest {
        val store = store()
        val dir = store.prepare("g1", runtime, defaultMounts)
        val gameFile = File(primaryStorage, "Games/Game.exe").apply {
            parentFile!!.mkdirs()
            writeText("MZ")
        }

        store.delete("g1")

        assertFalse(dir.exists())
        assertFalse(paths.userdata("g1").exists())
        assertTrue("the game's own files are not ours to delete", gameFile.isFile)
        assertTrue(File(runtime.dir, "lib/wine/aarch64-windows/kernel32.dll").isFile)
    }

    @Test
    fun `a new recipe rebuilds the template and the prefix, and keeps the saves`() = runTest {
        val dir = store().prepare("g1", runtime, defaultMounts)
        File(dir, "drive_c/users/steamuser/Documents/save.dat").writeText("level 7")
        File(dir, "system.reg").writeText("changed")
        val next = installRuntime("amphora-wine-11.0-next")

        val newer = store(recipe("test-2", next.manifest.name))
        assertTrue("made for another recipe", newer.info("g1").stale)
        val steps = ArrayList<PrepareStep>()
        newer.prepare("g1", next, defaultMounts) { steps += it }

        assertEquals(listOf(PrepareStep.Template, PrepareStep.Prefix), steps)
        assertEquals(2, wine.runs)
        assertEquals("the old template is gone", listOf("test-2"), paths.templates.list()!!.toList())
        assertSystemRegMatchesTemplate(systemReg(1), File(dir, "system.reg"))
        assertEquals(
            File(next.dir, "lib/wine/aarch64-windows/kernel32.dll").canonicalFile,
            File(dir, "drive_c/windows/system32/kernel32.dll").canonicalFile,
        )
        assertEquals("level 7", File(dir, "drive_c/users/steamuser/Documents/save.dat").readText())
        assertFalse(newer.info("g1").stale)
    }

    @Test
    fun `reinstalling the runtime rebuilds the template and the prefix`() = runTest {
        val store = store()
        val dir = store.prepare("g1", runtime, defaultMounts)
        File(dir, "system.reg").writeText("changed")
        File(runtime.dir, "share/wine/wine.inf").setLastModified(1_800_000_000_000)

        store.prepare("g1", runtime, defaultMounts)

        assertEquals(2, wine.runs)
        assertSystemRegMatchesTemplate(systemReg(1), File(dir, "system.reg"))
    }

    @Test
    fun `a stale-prefix rebuild replays game registry keys, and the new template still wins`() = runTest {
        val store = store()
        val dir = store.prepare("g1", runtime, defaultMounts)
        assertTrue(File(dir, WineRegistry.BASELINE_FILE).isFile)

        // What a game writes: its own vendor keys in both views, extra values
        // into a template vendor key, and keys Wine and the OS own, which must
        // never be replayed.
        File(dir, "system.reg").appendText(
            """
            |[Software\\Capcom\\SF6] 2
            |"Installed"="yes"
            |"Renderer"="vulkan"
            |[Software\\Capcom\\DMC5] 2
            |#class="dmc"
            |"Serial"="ABCD-1234"
            |[Software\\Capcom\\DMC5\\Activated] 2
            |[Software\\Wine\\Private] 2
            |"x"="y"
            |[Software\\Microsoft\\Wow64\\x86] 2
            |"x"="y"
            |[Software\\Microsoft\\Windows\\CurrentVersion\\Run] 2
            |"Game"="game.exe"
            |[Software\\Classes\\CLSID\\{game}] 2
            |@="noise"
            |[Software\\Microsoft\\Windows NT\\CurrentVersion\\GDR] 2
            |"x"="y"
            |[System\\CurrentControlSet\\Game] 2
            |"x"="y"
            |
            """.trimMargin() + "\n",
        )
        File(dir, "user.reg").appendText(
            "\n[Software\\\\Wow6432Node\\\\Unigine\\\\Heaven] 2\n\"Preset\"=\"high\"\n",
        )

        wine.generation = 2
        File(runtime.dir, "share/wine/wine.inf").setLastModified(1_800_000_000_000)
        store.prepare("g1", runtime, defaultMounts)

        val system = WineRegistry.parse(File(dir, "system.reg").readText())
        val sf6 = regSection(system, "Software\\Capcom\\SF6")!!
        assertEquals("the game's own change wins", "vulkan", szOf(sf6, "renderer"))
        assertEquals("what the game did not touch follows the new template", "pack2", szOf(sf6, "texture"))
        assertEquals("yes", szOf(sf6, "installed"))
        val dmc5 = regSection(system, "Software\\Capcom\\DMC5")
        assertEquals("ABCD-1234", szOf(dmc5, "serial"))
        assertEquals(listOf("#class=\"dmc\""), dmc5!!.options)
        assertTrue(
            "an empty leaf key is kept",
            regSection(system, "Software\\Capcom\\DMC5\\Activated")!!.values.isEmpty(),
        )
        for (
        gone in listOf(
            "Software\\Wine\\Private",
            "Software\\Microsoft\\Wow64\\x86",
            "Software\\Microsoft\\Windows\\CurrentVersion\\Run",
            "Software\\Classes\\CLSID\\{game}",
            "Software\\Microsoft\\Windows NT\\CurrentVersion\\GDR",
            "System\\CurrentControlSet\\Game",
        )
        ) {
            assertNull(gone, regSection(system, gone))
        }
        assertEquals(
            "the OS's own key stays the template's",
            "Microsoft Windows 10",
            szOf(regSection(system, "Software\\Microsoft\\Windows NT\\CurrentVersion"), "productname"),
        )
        val user = WineRegistry.parse(File(dir, "user.reg").readText())
        assertEquals("high", szOf(regSection(user, "Software\\Wow6432Node\\Unigine\\Heaven"), "preset"))

        // The baseline was rewritten from the new template's scope.
        val scope =
            WineRegistry.decodeBaseline(File(dir, WineRegistry.BASELINE_FILE).readText())
                .scope("system.reg")!!
        assertEquals("dx12", szString(scope["software\\capcom\\sf6"]?.get("renderer")))
        assertEquals(2, wine.runs)
    }

    @Test
    fun `a pre-baseline prefix replays vendor keys via the two-way fallback`() = runTest {
        val store = store()
        val dir = store.prepare("g1", runtime, defaultMounts)
        assertTrue(File(dir, WineRegistry.BASELINE_FILE).delete())

        File(dir, "system.reg").appendText(
            """
            |[Software\\Capcom\\SF6] 2
            |"Installed"="yes"
            |[Software\\Capcom\\SF6\\DLC] 2
            |"Id"=dword:0000002a
            |[Software\\Microsoft\\Xbox\\Games] 2
            |"Id"="1"
            |[Software\\Wine\\Private] 2
            |"x"="y"
            |
            """.trimMargin() + "\n",
        )
        File(dir, "user.reg").appendText(
            "\n[Software\\\\Wow6432Node\\\\Unigine\\\\Heaven] 2\n\"Preset\"=\"high\"\n",
        )

        wine.generation = 2
        File(runtime.dir, "share/wine/wine.inf").setLastModified(1_800_000_000_000)
        store.prepare("g1", runtime, defaultMounts)

        val system = WineRegistry.parse(File(dir, "system.reg").readText())
        // A whole section that exists in the new template is template noise: the
        // game's extra values there cannot be told apart without a baseline.
        val sf6 = regSection(system, "Software\\Capcom\\SF6")!!
        assertNull(szOf(sf6, "installed"))
        assertEquals("dx12", szOf(sf6, "renderer"))
        assertNotNull(regSection(system, "Software\\Capcom\\SF6\\DLC"))
        for (gone in listOf("Software\\Microsoft\\Xbox\\Games", "Software\\Wine\\Private")) {
            assertNull(gone, regSection(system, gone))
        }
        val user = WineRegistry.parse(File(dir, "user.reg").readText())
        assertEquals("high", szOf(regSection(user, "Software\\Wow6432Node\\Unigine\\Heaven"), "preset"))
    }

    @Test
    fun `a baseline without a scope for a file falls back for that file instead of replaying everything`() = runTest {
        val store = store()
        val dir = store.prepare("g1", runtime, defaultMounts)
        // What a rebuild records when the template's system.reg could not be read.
        File(dir, WineRegistry.BASELINE_FILE).writeText(
            WineRegistry.encodeBaseline(WineRegistry.parse(File(dir, "user.reg").readText()), null),
        )
        File(dir, "system.reg").appendText("\n[Software\\\\Capcom\\\\DMC5] 2\n\"Serial\"=\"ABCD\"\n")
        File(dir, "user.reg").appendText("\n[Software\\\\Unigine\\\\Heaven] 2\n\"Preset\"=\"high\"\n")

        wine.generation = 2
        File(runtime.dir, "share/wine/wine.inf").setLastModified(1_800_000_000_000)
        store.prepare("g1", runtime, defaultMounts)

        val system = WineRegistry.parse(File(dir, "system.reg").readText())
        assertEquals(
            "an empty scope would have replayed the old template's dx11 over the new template",
            "dx12",
            szOf(regSection(system, "Software\\Capcom\\SF6"), "renderer"),
        )
        assertEquals("ABCD", szOf(regSection(system, "Software\\Capcom\\DMC5"), "serial"))
        val user = WineRegistry.parse(File(dir, "user.reg").readText())
        assertEquals("high", szOf(regSection(user, "Software\\Unigine\\Heaven"), "preset"))
    }

    @Test
    fun `an unreadable template registry records no scope for it, and no baseline when neither is readable`() =
        runTest {
            wine.unreadable = setOf("system.reg")
            val dir = store().prepare("g1", runtime, defaultMounts)
            val baseline = WineRegistry.decodeBaseline(File(dir, WineRegistry.BASELINE_FILE).readText())
            assertNull(baseline.scope("system.reg"))
            assertNotNull(baseline.scope("user.reg"))

            wine.unreadable = setOf("system.reg", "user.reg")
            wine.generation = 2
            File(runtime.dir, "share/wine/wine.inf").setLastModified(1_800_000_000_000)
            store().prepare("g1", runtime, defaultMounts)
            assertFalse(File(dir, WineRegistry.BASELINE_FILE).exists())
        }

    @Test
    fun `reset throws the game's registry keys away with the prefix`() = runTest {
        val store = store()
        val dir = store.prepare("g1", runtime, defaultMounts)
        File(dir, "system.reg").appendText("\n[Software\\\\Capcom\\\\DMC5] 2\n\"Serial\"=\"ABCD\"\n")

        store.reset("g1")
        store.prepare("g1", runtime, defaultMounts)

        val system = WineRegistry.parse(File(dir, "system.reg").readText())
        assertNull(regSection(system, "Software\\Capcom\\DMC5"))
    }

    @Test
    fun `a corrupt registry or baseline never fails a rebuild`() = runTest {
        val store = store()
        val dir = store.prepare("g1", runtime, defaultMounts)
        File(dir, "system.reg").writeText("this is not a registry file")
        File(dir, WineRegistry.BASELINE_FILE).writeText("{corrupt")
        File(dir, "user.reg").appendText("\n[Software\\\\Unigine\\\\Heaven] 2\n\"Preset\"=\"high\"\n")

        wine.generation = 2
        File(runtime.dir, "share/wine/wine.inf").setLastModified(1_800_000_000_000)
        store.prepare("g1", runtime, defaultMounts)

        assertSystemRegMatchesTemplate(systemReg(2), File(dir, "system.reg"))
        val user = WineRegistry.parse(File(dir, "user.reg").readText())
        assertEquals(
            "a corrupt baseline still falls back",
            "high",
            szOf(regSection(user, "Software\\Unigine\\Heaven"), "preset"),
        )
    }

    private fun assertSystemRegMatchesTemplate(templateText: String, file: File) {
        val expected = WineRegistry.parse(templateText)
        val parsed = WineRegistry.parse(file.readText())
        val actualByKey = parsed.sections.associateBy { it.key }
        for (section in expected.sections) {
            val got = actualByKey[section.key]
            assertTrue("missing template section ${section.key}", got != null)
            assertEquals("section ${section.key} values", section.values, got!!.values)
        }
        val guid = WineRegistry.readStringValue(parsed, "Software\\Microsoft\\Cryptography", "MachineGuid")
        assertTrue("system.reg should contain a minted MachineGuid", !guid.isNullOrBlank())
    }

    private fun regSection(file: WineRegistry.RegistryFile, path: String): WineRegistry.RegistrySection? =
        file.sections.find { it.components.joinToString("\\").equals(path, ignoreCase = true) }

    private fun valueOf(section: WineRegistry.RegistrySection?, name: String): WineRegistry.RegistryValue? =
        section?.values?.get(name.lowercase())?.value

    private fun szOf(section: WineRegistry.RegistrySection?, name: String): String? = szString(valueOf(section, name))

    private fun szString(value: WineRegistry.RegistryValue?): String? =
        value?.data?.toString(Charsets.UTF_16LE)?.removeSuffix("\u0000")

    @Test
    fun `a prefix Wine filled itself is replaced, and its users are kept`() = runTest {
        val dir = paths.prefix("default")
        wine.initialize(dir.apply { mkdirs() }, runtime, File(temp.root, "old.log"))
        File(dir, "drive_c/users/steamuser/Documents/save.dat").writeText("level 7")
        File(dir, PrefixRecord.FILE).apply { parentFile!!.mkdirs() }
            .writeText("""{"id":"default","recipe":"2026.11-m1","runtime":"$RUNTIME","createdAt":1}""")
        val store = store()
        assertTrue(store.info("default").stale)
        assertTrue(store.info("default").bytes > 100)

        store.prepare("default", runtime, defaultMounts)

        assertTrue(Files.isSymbolicLink(File(dir, "drive_c/windows/system32/kernel32.dll").toPath()))
        assertEquals("level 7", File(paths.userdata("default"), "steamuser/Documents/save.dat").readText())
        assertEquals("level 7", File(dir, "drive_c/users/steamuser/Documents/save.dat").readText())
        assertFalse(store.info("default").stale)
        assertTrue("the old prefix is gone, not parked", paths.trash.list().isNullOrEmpty())
    }

    @Test
    fun `existing user data is never overwritten by the template`() = runTest {
        File(paths.userdata("g1"), "steamuser/Documents").mkdirs()
        File(paths.userdata("g1"), "steamuser/Documents/save.dat").writeText("level 7")
        // Something the user put where the template has a directory.
        File(paths.userdata("g1"), "Public").writeText("not a directory")

        val dir = store().prepare("g1", runtime, defaultMounts)

        assertEquals("level 7", File(dir, "drive_c/users/steamuser/Documents/save.dat").readText())
        assertEquals("not a directory", File(paths.userdata("g1"), "Public").readText())
        assertTrue("missing directories are added", File(paths.userdata("g1"), "steamuser/Saved Games").isDirectory)
    }

    @Test
    fun `a failed initialization leaves no template and keeps Wine's log`() = runTest {
        wine.failure = "wineboot exited with code 1"
        val store = store()

        val error = assertThrows(IOException::class.java) { runBlockingPrepare(store) }

        assertEquals("Failed to initialize Windows environment: wineboot exited with code 1", error.message)
        assertNull(store.template())
        assertEquals(listOf("wineboot-failed.log"), paths.templates.list()!!.toList())
        assertEquals("wine output", File(paths.templates, "wineboot-failed.log").readText())
        assertFalse(paths.prefix("default").exists())

        wine.failure = null
        store.prepare("default", runtime, defaultMounts)
        assertNotNull(store.template())
        assertEquals(listOf("test"), paths.templates.list()!!.toList())
    }

    @Test
    fun `the template is not started without room for Wine's copies`() = runTest {
        val store = store(freeSpace = (5L shl 20) - 1)
        val big = runtime.copy(manifest = runtime.manifest.copy(bytes = 5L shl 20))

        val error =
            assertThrows(IOException::class.java) { runBlocking { store.prepare("default", big, defaultMounts) } }

        assertEquals(
            "Failed to initialize Windows environment: insufficient storage (needs ~5 MiB temporary space, 4 MiB available)",
            error.message,
        )
        assertEquals(0, wine.runs)
        assertNull(store.template())
    }

    @Test
    fun `info describes a prefix before and after it exists`() = runTest {
        val store = store()
        val before = store.info("g1")
        assertNull(before.record)
        assertFalse(before.initialized)
        assertFalse(before.stale)
        assertEquals(0, before.files)

        val dir = store.prepare("g1", runtime, defaultMounts)
        File(dir, "drive_c/users/steamuser/Documents/save.dat").writeText("level 7")
        val after = store.info("g1")

        assertTrue(after.initialized)
        assertFalse(after.stale)
        assertEquals("registry, timestamp, win.ini and the records", 7, after.files)
        // System files, fonts, C:, Z:, D: and users.
        assertEquals(SYSTEM_FILES.size + FONT_FILES.size + 4, after.links)
        assertEquals(paths.userdata("g1"), after.userdata)
        assertEquals(1, after.userdataFiles)
        assertEquals(7L, after.userdataBytes)
    }

    @Test
    fun `list shows the default prefix first, and user data without a prefix`() = runTest {
        val store = store()
        assertEquals(emptyList<String>(), store.list().map { it.id })

        store.prepare("g2", runtime, defaultMounts)
        store.prepare("default", runtime, defaultMounts)
        store.prepare("g1", runtime, defaultMounts)
        store.reset("g1")

        val list = store.list()
        assertEquals(listOf("default", "g1", "g2"), list.map { it.id })
        assertEquals(listOf(true, false, true), list.map { it.initialized })
    }

    @Test
    fun `ids that are not a plain name are refused`() = runTest {
        val store = store()
        for (id in listOf("", ".", "..", ".hidden", "a/b", "../x", "a b", "../evil")) {
            assertThrows(id, IllegalArgumentException::class.java) { runBlockingPrepare(store, id) }
            assertThrows(id, IllegalArgumentException::class.java) { runBlocking { store.info(id) } }
        }
    }

    @Test
    fun `linking prefers the store file of the same name and leaves the rest alone`() = runTest {
        val storeDir = temp.newFolder("store")
        File(storeDir, "a").mkdirs()
        File(storeDir, "a/first.dll").writeText("same bytes")
        File(storeDir, "a/wanted.dll").writeText("same bytes")
        File(storeDir, "a/other.dll").writeText("some bytes")
        File(storeDir, "a/empty").writeText("")
        val tree = temp.newFolder("tree")
        File(tree, "sub").mkdirs()
        File(tree, "sub/Wanted.DLL").writeText("same bytes")
        File(tree, "sub/renamed.dll").writeText("some bytes")
        File(tree, "sub/unique.dll").writeText("mine bytes")
        File(tree, "sub/empty").writeText("")
        File(tree, "top.reg").writeText("same bytes")

        assertEquals(2, linkIdenticalFiles(tree, storeDir))

        assertEquals(File(storeDir, "a/wanted.dll").canonicalFile, File(tree, "sub/Wanted.DLL").canonicalFile)
        assertEquals(File(storeDir, "a/other.dll").canonicalFile, File(tree, "sub/renamed.dll").canonicalFile)
        for (kept in listOf("sub/unique.dll", "sub/empty", "top.reg")) {
            assertFalse(kept, Files.isSymbolicLink(File(tree, kept).toPath()))
        }
        assertEquals("same bytes", File(storeDir, "a/wanted.dll").readText())
    }

    @Test
    fun `Direct3D DLLs of the runtime take the place of Wine's in system32 and syswow64`() {
        val dxvk = D3dInfo("v3.1.1", "a78a467", "lib/wine/dxvk", listOf("d3d11", "dxgi"))
        val vkd3d = D3dInfo("v3.0.1", "cae2e00", "lib/wine/vkd3d-proton", listOf("d3d12"))
        val with = runtime.copy(manifest = runtime.manifest.copy(dxvk = dxvk, vkd3d = vkd3d))
        for (info in listOf(dxvk, vkd3d)) {
            for (arch in listOf("aarch64-windows", "i386-windows")) {
                for (name in info.dlls) {
                    File(with.dir, "${info.dir}/$arch/$name.dll").apply {
                        parentFile!!.mkdirs()
                    }.writeText("$arch $name")
                }
            }
        }
        val tree = temp.newFolder("tree")
        File(tree, "drive_c/windows/system32").mkdirs()
        File(tree, "drive_c/windows/syswow64").mkdirs()
        File(tree, "drive_c/windows/system32/d3d11.dll").writeText("Wine's")
        File(tree, "drive_c/windows/system32/user32.dll").writeText("Wine's")

        assertEquals(6, linkDirect3d(tree, with))

        assertEquals("aarch64-windows d3d11", File(tree, "drive_c/windows/system32/d3d11.dll").readText())
        assertEquals("i386-windows dxgi", File(tree, "drive_c/windows/syswow64/dxgi.dll").readText())
        assertEquals("i386-windows d3d12", File(tree, "drive_c/windows/syswow64/d3d12.dll").readText())
        val link = File(tree, "drive_c/windows/system32/d3d12.dll").toPath()
        assertFalse("a relative link", Files.readSymbolicLink(link).isAbsolute)
        assertEquals("Wine's", File(tree, "drive_c/windows/system32/user32.dll").readText())
    }

    @Test
    fun `a runtime without Direct3D implementations links none, and one that lacks a file it names fails`() {
        val tree = temp.newFolder("tree")
        File(tree, "drive_c/windows/system32").mkdirs()
        assertEquals(0, linkDirect3d(tree, runtime))

        val dxvk = D3dInfo("v3.1.1", "a78a467", "lib/wine/dxvk", listOf("d3d11"))
        val broken = runtime.copy(manifest = runtime.manifest.copy(dxvk = dxvk))
        assertThrows(IOException::class.java) { linkDirect3d(tree, broken) }
    }

    @Test
    fun `reset and delete are refused while a session is busy`() {
        var busy = false
        val store =
            PrefixStore(paths, recipe("test", RUNTIME), EmptyCoroutineContext, wine, freeSpace = { Long.MAX_VALUE }) {
                busy
            }
        runBlockingPrepare(store, "g1")
        File(paths.userdata("g1"), "save.dat").apply { parentFile!!.mkdirs() }.writeText("ok")

        busy = true
        assertThrows(IllegalStateException::class.java) { runBlocking { store.reset("g1") } }
        assertThrows(IllegalStateException::class.java) { runBlocking { store.delete("g1") } }
        assertTrue(File(paths.prefix("g1"), "system.reg").isFile)
        assertTrue(File(paths.userdata("g1"), "save.dat").isFile)

        busy = false
        runBlocking { store.delete("g1") }
        assertFalse(paths.prefix("g1").exists())
        assertFalse(paths.userdata("g1").exists())
    }

    @Test
    fun `linkDirect3d also links Mesa WGL DLLs into system32 and syswow64`() {
        val wglRuntime =
            InstalledRuntime(
                manifest =
                runtime.manifest.copy(
                    mesa =
                    MesaInfo(
                        version = "26.3.1",
                        vulkanDriver = "lib/libvulkan_freedreno.so",
                        wgl = WglInfo("lib/wine/mesa-wgl", listOf("opengl32", "libgallium_wgl")),
                    ),
                ),
                dir = runtime.dir,
            )
        for (arch in listOf("aarch64-windows", "i386-windows")) {
            for (dll in listOf("opengl32.dll", "libgallium_wgl.dll")) {
                File(runtime.dir, "lib/wine/mesa-wgl/$arch/$dll").apply {
                    parentFile!!.mkdirs()
                }.writeText("$arch:$dll")
            }
        }
        val tree = temp.newFolder("wgl-tree")
        File(tree, "drive_c/windows/system32").mkdirs()
        File(tree, "drive_c/windows/syswow64").mkdirs()

        assertEquals(4, linkDirect3d(tree, wglRuntime))
        for ((arch, sys) in listOf("aarch64-windows" to "system32", "i386-windows" to "syswow64")) {
            for (dll in listOf("opengl32.dll", "libgallium_wgl.dll")) {
                val link = File(tree, "drive_c/windows/$sys/$dll")
                assertTrue(link.path, Files.isSymbolicLink(link.toPath()))
                assertEquals(
                    File(runtime.dir, "lib/wine/mesa-wgl/$arch/$dll").canonicalFile,
                    link.canonicalFile,
                )
            }
        }
    }

    @Test
    fun `windowsVersion skips winecfg on default win10, runs only on transitions, and re-applies after reset`() =
        runTest {
            val applied = ArrayList<String>()
            var failNext = false
            val setter =
                PrefixVersionSetter { _, _, version, _ ->
                    if (failNext) throw IOException("winecfg boom")
                    applied += version
                }
            val store =
                PrefixStore(
                    paths,
                    recipe("test", RUNTIME),
                    EmptyCoroutineContext,
                    wine,
                    versionSetter = setter,
                    freeSpace = { Long.MAX_VALUE },
                )

            // Default win10 on a fresh prefix spawns nothing.
            store.prepare("g1", runtime, defaultMounts, windowsVersion = "win10")
            assertEquals(emptyList<String>(), applied)

            // Transition win10 -> win7 invokes winecfg once and stamps .amphora/winver.
            store.prepare("g1", runtime, defaultMounts, windowsVersion = "win7")
            assertEquals(listOf("win7"), applied)
            assertEquals("win7", File(paths.prefix("g1"), PrefixStore.WINVER_FILE).readText())

            // Re-preparing with win7 is a no-op.
            store.prepare("g1", runtime, defaultMounts, windowsVersion = "win7")
            assertEquals(listOf("win7"), applied)

            // Failed winecfg leaves the old stamp intact so a subsequent launch retries.
            failNext = true
            assertThrows(IOException::class.java) {
                runBlocking { store.prepare("g1", runtime, defaultMounts, windowsVersion = "winxp") }
            }
            assertEquals("win7", File(paths.prefix("g1"), PrefixStore.WINVER_FILE).readText())

            failNext = false
            store.prepare("g1", runtime, defaultMounts, windowsVersion = "winxp")
            assertEquals(listOf("win7", "winxp"), applied)
            assertEquals("winxp", File(paths.prefix("g1"), PrefixStore.WINVER_FILE).readText())

            // Switching back to win10 resets the prefix registry.
            store.prepare("g1", runtime, defaultMounts, windowsVersion = "win10")
            assertEquals(listOf("win7", "winxp", "win10"), applied)
            assertEquals("win10", File(paths.prefix("g1"), PrefixStore.WINVER_FILE).readText())

            // Resetting the prefix clears the stamp, so a non-default version is re-applied cleanly.
            store.reset("g1")
            store.prepare("g1", runtime, defaultMounts, windowsVersion = "win7")
            assertEquals(listOf("win7", "winxp", "win10", "win7"), applied)
        }

    @Test
    fun `without Wine Mono a prefix has no mono link and its setup never runs`() = runTest {
        val setups = ArrayList<String>()
        val store = monoStore({ null }) { prefix, _, _ -> setups += prefix.name }

        val dir = store.prepare("g1", runtime, defaultMounts)
        store.syncMono()

        val link = File(dir, PrefixStore.MONO_LINK).toPath()
        assertFalse(Files.exists(link, LinkOption.NOFOLLOW_LINKS))
        assertFalse(File(dir, "drive_c/windows/mono").exists())
        assertFalse(File(dir, PrefixStore.MONO_FILE).exists())
        assertEquals(emptyList<String>(), setups)
    }

    @Test
    fun `installed Wine Mono is linked where mscoree looks, and its support package registered once`() = runTest {
        val mono = fakeMono("10.4.1")
        val setups = ArrayList<String>()
        val store = monoStore({ mono }) { prefix, _, log ->
            // The package installs from the linked directory, so the link must be in place first.
            assertTrue(File(prefix, "${PrefixStore.MONO_LINK}/support/winemono-support.msi").isFile)
            assertEquals(File(prefix, PrefixStore.MONO_LOG), log)
            setups += prefix.name
        }

        val dir = store.prepare("g1", runtime, defaultMounts)
        val link = File(dir, PrefixStore.MONO_LINK)
        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertFalse("relative, like every link into app data", Files.readSymbolicLink(link.toPath()).isAbsolute)
        assertEquals(mono.canonicalFile, link.canonicalFile)
        assertTrue(File(link, "bin/libmono-2.0-x86_64.dll").isFile)
        assertEquals("10.4.1", File(dir, PrefixStore.MONO_FILE).readText())

        store.prepare("g1", runtime, defaultMounts)
        store.prepare("g2", runtime, defaultMounts)
        assertEquals("once per prefix", listOf("g1", "g2"), setups)
        assertEquals(
            "the template never sees Mono",
            false,
            File(paths.template("test"), "tree/drive_c/windows/mono").exists(),
        )
    }

    @Test
    fun `removing Wine Mono unlinks it from every prefix, and a new version is relinked`() = runTest {
        var mono: File? = fakeMono("10.4.1")
        val setups = ArrayList<String>()
        val store = monoStore({ mono }) { prefix, _, _ -> setups += prefix.name }
        val g1 = store.prepare("g1", runtime, defaultMounts)
        val g2 = store.prepare("g2", runtime, defaultMounts)

        mono = null
        store.syncMono()
        for (dir in listOf(g1, g2)) {
            assertFalse(Files.exists(File(dir, PrefixStore.MONO_LINK).toPath(), LinkOption.NOFOLLOW_LINKS))
            assertFalse("the empty mono directory goes too", File(dir, "drive_c/windows/mono").exists())
        }

        // Linked right away by a sync (no runtime needed); the support package waits for the next prepare.
        mono = fakeMono("10.5.0")
        store.syncMono()
        assertEquals(mono.canonicalFile, File(g1, PrefixStore.MONO_LINK).canonicalFile)
        assertEquals(listOf("g1", "g2"), setups)
        store.prepare("g1", runtime, defaultMounts)
        assertEquals(listOf("g1", "g2", "g1"), setups)
        assertEquals("10.5.0", File(g1, PrefixStore.MONO_FILE).readText())
    }

    @Test
    fun `a Mono installed into the prefix by hand is left alone`() = runTest {
        val mono = fakeMono("10.4.1")
        var setups = 0
        val store = monoStore({ mono }) { _, _, _ -> setups++ }
        val dir = store.prepare("g1", runtime, defaultMounts)
        assertEquals(1, setups)
        File(dir, PrefixStore.MONO_LINK).let {
            Files.delete(it.toPath())
            File(it, "bin").mkdirs()
        }
        File(dir, PrefixStore.MONO_FILE).delete()

        store.prepare("g1", runtime, defaultMounts)
        store.syncMono()

        val own = File(dir, PrefixStore.MONO_LINK).toPath()
        assertTrue(Files.isDirectory(own, LinkOption.NOFOLLOW_LINKS))
        assertFalse(Files.isSymbolicLink(own))
        assertEquals("no support package for a Mono we did not link", 1, setups)
    }

    @Test
    fun `a failed support package does not fail the launch and is not retried every launch`() = runTest {
        val mono = fakeMono("10.4.1")
        var runs = 0
        val store = monoStore({ mono }) { _, _, _ ->
            runs++
            throw IOException("msiexec exited with code 1603")
        }
        val dir = store.prepare("g1", runtime, defaultMounts)
        store.prepare("g1", runtime, defaultMounts)

        assertEquals(1, runs)
        assertTrue(Files.isSymbolicLink(File(dir, PrefixStore.MONO_LINK).toPath()))
        assertEquals("10.4.1 failed", File(dir, PrefixStore.MONO_FILE).readText())

        store.reset("g1")
        store.prepare("g1", runtime, defaultMounts)
        assertEquals("a rebuilt prefix tries again", 2, runs)
    }

    @Test
    fun `the Mono step fires when the support package registers, never on cached prepares`() = runTest {
        val mono = fakeMono("10.4.1")
        val store = monoStore({ mono }) { _, _, _ -> }
        val steps = ArrayList<PrepareStep>()

        store.prepare("g1", runtime, defaultMounts) { steps += it }
        assertEquals(listOf(PrepareStep.Template, PrepareStep.Prefix, PrepareStep.Mono), steps)

        steps.clear()
        store.prepare("g1", runtime, defaultMounts) { steps += it }
        assertEquals("the stamp matches, nothing is configured", emptyList<PrepareStep>(), steps)
    }

    @Test
    fun `a stale rebuild re-runs Mono support and replays vendor keys, never MSI or Mono state`() = runTest {
        val mono = fakeMono("10.4.1")
        val setups = ArrayList<String>()
        val store = monoStore({ mono }) { prefix, _, _ -> setups += prefix.name }
        val dir = store.prepare("g1", runtime, defaultMounts)
        assertEquals(listOf("g1"), setups)

        // What winemono-support.msi wrote into the registry, plus the game's
        // own keys; the rebuild must drop the former, keep the latter.
        File(dir, "system.reg").appendText(
            """
            |[Software\\Capcom\\SF6] 2
            |"Installed"="yes"
            |[Software\\Microsoft\\Windows\\CurrentVersion\\Installer\\Products\\{mono}] 2
            |"ProductName"="Wine Mono Support"
            |[Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\{mono}] 2
            |"DisplayName"="Wine Mono Support"
            |[Software\\Microsoft\\Windows\\CurrentVersion\\SharedDLLs] 2
            |"winemono"=dword:00000001
            |[Software\\Microsoft\\.NETFramework] 2
            |"InstallRoot"="C:\\windows\\Microsoft.NET\\Framework\\"
            |[Software\\Microsoft\\NET Framework Setup\\NDP\\v4\\Full] 2
            |"Install"=dword:00000001
            |[Software\\Microsoft\\XNA\\Framework] 2
            |"Installed"="1"
            |[Software\\Mono] 2
            |"x"="y"
            |[Software\\Microsoft\\Wow64\\x86] 2
            |"x"="y"
            |[Software\\Microsoft\\Microsoft Games\\Halo] 2
            |"Serial"="H"
            |
            """.trimMargin() + "\n",
        )
        File(dir, "user.reg").appendText(
            "\n[Software\\\\Wow6432Node\\\\Microsoft\\\\Windows\\\\CurrentVersion\\\\Uninstall\\\\{mono}] 2\n" +
                "\"DisplayName\"=\"Wine Mono Support\"\n" +
                "[Software\\\\Wow6432Node\\\\Unigine\\\\Heaven] 2\n\"Preset\"=\"high\"\n",
        )

        wine.generation = 2
        File(runtime.dir, "share/wine/wine.inf").setLastModified(1_800_000_000_000)
        store.prepare("g1", runtime, defaultMounts)

        assertEquals(
            "the rebuilt prefix lost .amphora/mono and C:\\windows\\Microsoft.NET, so msiexec runs again",
            listOf("g1", "g1"),
            setups,
        )
        val system = WineRegistry.parse(File(dir, "system.reg").readText())
        assertEquals("yes", szOf(regSection(system, "Software\\Capcom\\SF6"), "installed"))
        assertEquals("H", szOf(regSection(system, "Software\\Microsoft\\Microsoft Games\\Halo"), "serial"))
        for (
        gone in listOf(
            "Software\\Microsoft\\Windows\\CurrentVersion\\Installer\\Products\\{mono}",
            "Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\{mono}",
            "Software\\Microsoft\\Windows\\CurrentVersion\\SharedDLLs",
            "Software\\Microsoft\\.NETFramework",
            "Software\\Microsoft\\NET Framework Setup",
            "Software\\Microsoft\\XNA\\Framework",
            "Software\\Mono",
            "Software\\Microsoft\\Wow64\\x86",
        )
        ) {
            assertNull(gone, regSection(system, gone))
        }
        val user = WineRegistry.parse(File(dir, "user.reg").readText())
        assertNull(
            regSection(user, "Software\\Wow6432Node\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\{mono}"),
        )
        assertEquals("high", szOf(regSection(user, "Software\\Wow6432Node\\Unigine\\Heaven"), "preset"))
    }

    @Test
    fun `exportRegistry and importRegistry preserve game keys across live and fresh prefixes`() = runTest {
        val store = store()
        val srcDir = store.prepare("src-game", runtime, defaultMounts)
        File(srcDir, "user.reg").appendText(
            """

[Software\\TeamCherry\\HollowKnight] 1700000100
"SaveSlot1"="completed"

[Software\\Wine\\EvilOverride] 1700000100
"Tamper"="must-not-export"
            """.trimIndent() + "\n",
        )

        val snapshot = store.exportRegistry("src-game")
        assertFalse(snapshot.isEmpty)
        assertNotNull(snapshot.userReg)
        assertTrue(snapshot.userReg!!.contains("TeamCherry"))
        assertFalse("Wine keys must be excluded from export", snapshot.userReg!!.contains("EvilOverride"))

        // Import into a brand-new uninitialized prefix (stages under userdata/.amphora-pending-reg).
        val tampered = PrefixRegistrySnapshot(
            userReg = snapshot.userReg + "\n[Software\\\\Wine\\\\Injected] 1700000200\n\"Bad\"=\"no\"\n",
        )
        store.importRegistry("fresh-game", tampered)
        // Exporting before first launch still reads the sanitized pending snapshot.
        val beforeInit = store.exportRegistry("fresh-game")
        assertTrue(beforeInit.userReg!!.contains("TeamCherry"))
        assertFalse(beforeInit.userReg!!.contains("Injected"))

        // First prefix creation replays staged registry keys and clears pending dir.
        val freshDir = store.prepare("fresh-game", runtime, defaultMounts)
        val freshUser = WineRegistry.parse(File(freshDir, "user.reg").readText())
        assertEquals("completed", szOf(regSection(freshUser, "Software\\TeamCherry\\HollowKnight"), "SaveSlot1"))
        assertNull(regSection(freshUser, "Software\\Wine\\Injected"))
        assertFalse(File(paths.userdata("fresh-game"), ".amphora-pending-reg").exists())

        // Direct import into an already initialized prefix updates live user.reg immediately.
        val update = PrefixRegistrySnapshot(
            userReg =
            "WINE REGISTRY Version 2\n\n" +
                "[Software\\\\TeamCherry\\\\HollowKnight] 1700000300\n\"SaveSlot2\"=\"steel\"\n",
        )
        store.importRegistry("fresh-game", update)
        val updatedUser = WineRegistry.parse(File(freshDir, "user.reg").readText())
        assertEquals("completed", szOf(regSection(updatedUser, "Software\\TeamCherry\\HollowKnight"), "SaveSlot1"))
        assertEquals("steel", szOf(regSection(updatedUser, "Software\\TeamCherry\\HollowKnight"), "SaveSlot2"))
    }

    @Test
    fun `importRegistry rejects malformed systemReg without mutating existing userReg`() = runTest {
        val store = store()
        val dir = store.prepare("atomic-reg", runtime, defaultMounts)
        val beforeUser = File(dir, "user.reg").readText()
        val beforeSystem = File(dir, "system.reg").readText()

        val bad =
            PrefixRegistrySnapshot(
                userReg =
                "WINE REGISTRY Version 2\n\n" +
                    "[Software\\\\TeamCherry\\\\HollowKnight] 1700000400\n\"SaveSlot1\"=\"mutated\"\n",
                systemReg = "NOT A VALID REGISTRY HEADER\n[broken",
            )
        assertThrows(IOException::class.java) {
            runBlocking { store.importRegistry("atomic-reg", bad) }
        }
        assertEquals(beforeUser, File(dir, "user.reg").readText())
        assertEquals(beforeSystem, File(dir, "system.reg").readText())
    }

    private fun monoStore(mono: () -> File?, setup: PrefixMonoSetup) = PrefixStore(
        paths,
        recipe("test", RUNTIME),
        EmptyCoroutineContext,
        wine,
        versionSetter = { _, _, _, _ -> },
        freeSpace = { Long.MAX_VALUE },
        mono = mono,
        monoSetup = setup,
    )

    /** An installed add-on directory with the files mscoree probes for. */
    private fun fakeMono(version: String): File {
        val dir = paths.mono(version)
        for (path in listOf("bin/libmono-2.0-x86_64.dll", "bin/libmono-2.0-x86.dll", "support/winemono-support.msi")) {
            File(dir, path).apply { parentFile!!.mkdirs() }.writeText(path)
        }
        return dir
    }

    private fun runBlockingPrepare(store: PrefixStore, id: String = "default") {
        runBlocking { store.prepare(id, runtime, defaultMounts) }
    }

    private fun store(recipe: Recipe = recipe("test", RUNTIME), freeSpace: Long = Long.MAX_VALUE) =
        PrefixStore(paths, recipe, EmptyCoroutineContext, wine, freeSpace = { freeSpace })

    private fun recipe(id: String, runtime: String) = Recipe(
        id = id,
        runtime = RuntimeArtifact(runtime, "https://example.invalid/$runtime.tar.gz", "0".repeat(64), 1, 1, 1),
        components = setOf(Component.Wine),
    )

    /** A runtime tree with a few system files of distinct content. */
    private fun installRuntime(name: String): InstalledRuntime {
        val dir = paths.runtime(name)
        for (
        source in SYSTEM_FILES.values.toSet() + FONT_FILES.values +
            listOf("lib/wine/i386-windows/kernel32.dll", "share/wine/fonts/vgasys.fon")
        ) {
            File(dir, source).apply { parentFile!!.mkdirs() }.writeText("$name:$source")
        }
        File(dir, "share/wine/wine.inf").apply { parentFile!!.mkdirs() }.writeText("[Version]")
        val manifest =
            RuntimeManifest(
                name = name,
                abi = "arm64-v8a",
                minSdk = 30,
                wine = WineInfo("11.0", "0", "wine-11.0", listOf("aarch64")),
                loader = "lib/wine/aarch64-unix/wine",
                server = "bin/wineserver",
                libraryPath = listOf("lib"),
                files = 1,
                bytes = 1,
            )
        return InstalledRuntime(manifest, dir)
    }

    /** Fills a prefix the way wineboot does: copies of runtime files, a registry, a few files of its own. */
    private class FakeWine : PrefixInitializer {
        var runs = 0
        var failure: String? = null
        var fontsAtInit: Set<String> = emptySet()

        /** Which "version" of the registry Wine writes; bumping it simulates a template update. */
        var generation = 1

        /** `.reg` files written as something that is not a registry. */
        var unreadable: Set<String> = emptySet()

        override suspend fun initialize(prefix: File, runtime: InstalledRuntime, log: File) {
            runs++
            fontsAtInit =
                File(prefix, "drive_c/windows/Fonts")
                    .listFiles()
                    ?.filter { Files.isSymbolicLink(it.toPath()) }
                    ?.mapTo(HashSet()) { it.name }
                    .orEmpty()
            log.writeText("wine output")
            failure?.let { throw IOException(it) }
            for ((path, source) in SYSTEM_FILES) {
                File(runtime.dir, source).copyTo(File(prefix, path).apply { parentFile!!.mkdirs() })
            }
            File(prefix, "system.reg").writeText(systemReg(generation))
            File(prefix, "user.reg").writeText(userReg(generation))
            File(prefix, "userdef.reg").writeText(USERDEF_REG)
            for (name in unreadable) File(prefix, name).writeText("not a registry")
            File(prefix, ".update-timestamp").writeText("1794516340\n")
            File(prefix, "drive_c/windows/win.ini").writeText("[windows]")
            for (dir in listOf("steamuser/Documents", "steamuser/Saved Games", "Public")) {
                File(prefix, "drive_c/users/$dir").mkdirs()
            }
            File(prefix, "dosdevices").mkdirs()
            Files.createSymbolicLink(File(prefix, "dosdevices/c:").toPath(), File("../drive_c").toPath())
            Files.createSymbolicLink(File(prefix, "dosdevices/z:").toPath(), File("/").toPath())
            File(prefix, ".wineserver/server-1-2").mkdirs()
            File(prefix, ".wineserver/server-1-2/lock").writeText("")
        }
    }

    private companion object {
        const val RUNTIME = "amphora-wine-11.0-test"

        /** A `system.reg` like Wine writes it; [generation] marks the template "version". */
        fun systemReg(generation: Int) = """WINE REGISTRY Version 2
;; All keys relative to \\Machine

#arch=win64
[Software\\Wine] 1700000000
#time=1dc9a1c8a2c3bb0
"Version"="11.0"

[Software\\Microsoft\\Windows NT\\CurrentVersion] 1700000000
#time=1dc9a1c8a2c3bb0
"ProductName"="Microsoft Windows 10"
"CurrentBuild"="19045"

[Software\\Capcom\\SF6] 1700000000
#time=1dc9a1c8a2c3bb0
"Renderer"="dx${10 + generation}"
"Texture"="pack$generation"

[System\\CurrentControlSet] 1700000000
#time=1dc9a1c8a2c3bb0
"Start"=dword:00000002
"""

        fun userReg(generation: Int) = """WINE REGISTRY Version 2
;; All keys relative to \\User\\S-1-5-21-test

#arch=win64
[Software\\Wine] 1700000000
#time=1dc9a1c8a2c3bb0
"Theme"="dark"

[Environment] 1700000000
#time=1dc9a1c8a2c3bb0
"WINEARCH"="win64"

[Software\\Wow6432Node\\Microsoft\\Windows\\CurrentVersion] 1700000000
#time=1dc9a1c8a2c3bb0
"BuildGuid"="build-$generation"
"""

        val USERDEF_REG = """WINE REGISTRY Version 2
;; All keys relative to \\User\\.Default
"""

        /** Prefix path → the runtime file Wine copies there. */
        val SYSTEM_FILES =
            mapOf(
                "drive_c/windows/system32/kernel32.dll" to "lib/wine/aarch64-windows/kernel32.dll",
                "drive_c/windows/system32/drivers/winebus.sys" to "lib/wine/aarch64-windows/winebus.sys",
                "drive_c/windows/system32/l_intl.nls" to "share/wine/nls/l_intl.nls",
                "drive_c/windows/winsxs/arm64_common-controls/comctl32.dll" to
                    "lib/wine/aarch64-windows/comctl32_v6.dll",
            )

        /** Prefix path → the runtime font linked before wineboot. */
        val FONT_FILES =
            mapOf(
                "drive_c/windows/Fonts/arial.ttf" to "share/fonts/arial.ttf",
                "drive_c/windows/Fonts/tahoma.ttf" to "share/wine/fonts/tahoma.ttf",
            )
    }
}
