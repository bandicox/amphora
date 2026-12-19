package build.amphora.sdk.internal.container

import build.amphora.sdk.container.PrefixRecord
import build.amphora.sdk.container.PrefixStore
import build.amphora.sdk.engine.Component
import build.amphora.sdk.engine.D3dInfo
import build.amphora.sdk.engine.InstalledRuntime
import build.amphora.sdk.engine.Recipe
import build.amphora.sdk.engine.RuntimeArtifact
import build.amphora.sdk.engine.RuntimeManifest
import build.amphora.sdk.engine.WineInfo
import build.amphora.sdk.internal.AmphoraJson
import build.amphora.sdk.internal.AmphoraPaths
import build.amphora.sdk.internal.io.deleteTree
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFilePermission
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PrefixCarryFilesTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var paths: AmphoraPaths
    private lateinit var primaryStorage: File
    private lateinit var defaultMounts: List<DriveMount>
    private lateinit var wine: PeFakeWine
    private lateinit var runtimeV1: InstalledRuntime
    private lateinit var runtimeV2: InstalledRuntime

    @Before
    fun setUp() {
        paths = AmphoraPaths(temp.newFolder("files"), temp.newFolder("cache"), null)
        primaryStorage = temp.newFolder("storage")
        defaultMounts = listOf(DriveMount('d', primaryStorage))
        wine = PeFakeWine()
        runtimeV1 = installRuntime("amphora-wine-11.0-v1")
        runtimeV2 = installRuntime("amphora-wine-11.0-v2")
    }

    @Test
    fun `vc_redist native PE overrides builtin symlink while untouched builtins follow new runtime`() = runTest {
        val store1 = store(recipe("r1", runtimeV1.manifest.name))
        val dir = store1.prepare("g1", runtimeV1, defaultMounts)

        val msvcp = File(dir, "drive_c/windows/system32/msvcp140.dll")
        assertTrue(Files.isSymbolicLink(msvcp.toPath()))
        val nativePayload = peNative("msvcp140-vc-redist")
        Files.delete(msvcp.toPath())
        msvcp.writeBytes(nativePayload)

        val store2 = store(recipe("r2", runtimeV2.manifest.name))
        store2.prepare("g1", runtimeV2, defaultMounts)

        assertFalse("native vc_redist DLL stays a real file", Files.isSymbolicLink(msvcp.toPath()))
        assertArrayEquals(nativePayload, msvcp.readBytes())

        val kernel32 = File(dir, "drive_c/windows/system32/kernel32.dll")
        assertTrue("untouched kernel32 remains a symlink", Files.isSymbolicLink(kernel32.toPath()))
        assertEquals(
            File(runtimeV2.dir, "lib/wine/aarch64-windows/kernel32.dll").canonicalFile,
            kernel32.canonicalFile,
        )
    }

    @Test
    fun `cow-copied wine builtins and placeholders are dropped regardless of filename`() = runTest {
        val store1 = store(recipe("r1", runtimeV1.manifest.name))
        val dir = store1.prepare("g1", runtimeV1, defaultMounts)

        // Simulate COW copy of kernel32.dll, renamed builtin .bak, and placeholder fake DLL.
        val kernel32 = File(dir, "drive_c/windows/system32/kernel32.dll")
        Files.delete(kernel32.toPath())
        kernel32.writeBytes(peBuiltin("old-v1-kernel32"))

        val renamedBackup = File(dir, "drive_c/windows/system32/msvcp140.dll.bak")
        renamedBackup.writeBytes(peBuiltin("old-v1-msvcp-backup"))

        val placeholder = File(dir, "drive_c/windows/system32/stale_fake.dll")
        placeholder.writeBytes(pePlaceholder("old-v1-placeholder"))

        store(recipe("r2", runtimeV2.manifest.name)).prepare("g1", runtimeV2, defaultMounts)

        assertTrue("COW builtin reverts to new runtime symlink", Files.isSymbolicLink(kernel32.toPath()))
        assertEquals(
            File(runtimeV2.dir, "lib/wine/aarch64-windows/kernel32.dll").canonicalFile,
            kernel32.canonicalFile,
        )
        assertFalse("renamed Wine builtin backup is dropped", renamedBackup.exists())
        assertFalse("Wine placeholder DLL is dropped", placeholder.exists())
    }

    @Test
    fun `each new prefix gets a unique MachineGuid that survives prefix rebuilds`() = runTest {
        val store1 = store(recipe("r1", runtimeV1.manifest.name))
        val dir1 = store1.prepare("g1", runtimeV1, defaultMounts)
        val dir2 = store1.prepare("g2", runtimeV1, defaultMounts)

        val guid1 = WineRegistry.readStringValue(
            WineRegistry.parse(File(dir1, WineRegistry.REG_SYSTEM).readText()),
            "Software\\Microsoft\\Cryptography",
            "MachineGuid",
        )
        val guid2 = WineRegistry.readStringValue(
            WineRegistry.parse(File(dir2, WineRegistry.REG_SYSTEM).readText()),
            "Software\\Microsoft\\Cryptography",
            "MachineGuid",
        )
        assertTrue("g1 should receive a non-blank UUID", !guid1.isNullOrBlank())
        assertTrue("g2 should receive a non-blank UUID", !guid2.isNullOrBlank())
        assertFalse("distinct prefixes must not share MachineGuid", guid1 == guid2)

        store(recipe("r2", runtimeV2.manifest.name)).prepare("g1", runtimeV2, defaultMounts)
        val guid1After = WineRegistry.readStringValue(
            WineRegistry.parse(File(dir1, WineRegistry.REG_SYSTEM).readText()),
            "Software\\Microsoft\\Cryptography",
            "MachineGuid",
        )
        assertEquals("rebuild must preserve the game's MachineGuid", guid1, guid1After)
    }

    @Test
    fun `graphics DLLs and non-builtin runtime symlinks always follow the new template`() = runTest {
        val store1 = store(recipe("r1", runtimeV1.manifest.name))
        val dir = store1.prepare("g1", runtimeV1, defaultMounts)

        // 1. Native d3d11.dll placed over DXVK symlink (template target is not Wine-marked).
        val d3d11 = File(dir, "drive_c/windows/system32/d3d11.dll")
        assertTrue(Files.isSymbolicLink(d3d11.toPath()))
        Files.delete(d3d11.toPath())
        d3d11.writeBytes(peNative("stale-custom-d3d11"))

        // 2. Native d3d10.dll placed over a Wine builtin symlink (blocked by GRAPHICS_DLLS).
        val d3d10 = File(dir, "drive_c/windows/system32/d3d10.dll")
        assertTrue(Files.isSymbolicLink(d3d10.toPath()))
        Files.delete(d3d10.toPath())
        d3d10.writeBytes(peNative("stale-dxvk-d3d10"))

        // 3. Native DLL placed over a non-Wine-marked runtime symlink (e.g. future nvapi bundle).
        val nvapi = File(dir, "drive_c/windows/system32/nvapi64.dll")
        assertTrue(Files.isSymbolicLink(nvapi.toPath()))
        Files.delete(nvapi.toPath())
        nvapi.writeBytes(peNative("stale-nvapi"))

        store(recipe("r2", runtimeV2.manifest.name)).prepare("g1", runtimeV2, defaultMounts)

        assertTrue("d3d11 reverts to DXVK symlink", Files.isSymbolicLink(d3d11.toPath()))
        assertEquals(
            File(runtimeV2.dir, "lib/wine/dxvk/aarch64-windows/d3d11.dll").canonicalFile,
            d3d11.canonicalFile,
        )
        assertTrue("d3d10 reverts to runtime symlink via GRAPHICS_DLLS", Files.isSymbolicLink(d3d10.toPath()))
        assertEquals(
            File(runtimeV2.dir, "lib/wine/aarch64-windows/d3d10.dll").canonicalFile,
            d3d10.canonicalFile,
        )
        assertTrue("non-Wine runtime symlink wins automatically", Files.isSymbolicLink(nvapi.toPath()))
        assertEquals(
            File(runtimeV2.dir, "lib/wine/extra/aarch64-windows/nvapi64.dll").canonicalFile,
            nvapi.canonicalFile,
        )
    }

    @Test
    fun `added files, empty directories, and read-only permissions are preserved`() = runTest {
        val dir = store(recipe("r1", runtimeV1.manifest.name)).prepare("g1", runtimeV1, defaultMounts)

        val progFile = File(dir, "drive_c/Program Files/Vendor/a.dat").apply {
            parentFile!!.mkdirs()
            writeText("payload-a")
        }
        val dataFile = File(dir, "drive_c/ProgramData/Vendor/lic.bin").apply {
            parentFile!!.mkdirs()
            writeText("license-key")
        }
        val extraDll = File(dir, "drive_c/windows/system32/extra.dll").apply {
            writeBytes(peNative("extra-third-party"))
        }
        val emptyDir = File(dir, "drive_c/Program Files/Vendor/EmptyDir").apply { mkdirs() }
        Files.setPosixFilePermissions(
            dataFile.toPath(),
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.GROUP_READ, PosixFilePermission.OTHERS_READ),
        )

        store(recipe("r2", runtimeV2.manifest.name)).prepare("g1", runtimeV2, defaultMounts)

        assertEquals("payload-a", progFile.readText())
        assertEquals("license-key", dataFile.readText())
        assertArrayEquals(peNative("extra-third-party"), extraDll.readBytes())
        assertTrue("empty user directory is kept", emptyDir.isDirectory)
        assertFalse(
            "0444 read-only bit survives atomic move",
            PosixFilePermission.OWNER_WRITE in Files.getPosixFilePermissions(dataFile.toPath()),
        )
    }

    @Test
    fun `modified template real files follow the new template`() = runTest {
        val dir = store(recipe("r1", runtimeV1.manifest.name)).prepare("g1", runtimeV1, defaultMounts)
        val winIni = File(dir, "drive_c/windows/win.ini")
        winIni.writeText("[windows]\ncustom=1\n")

        wine.winIniVersion = 2
        store(recipe("r2", runtimeV2.manifest.name)).prepare("g1", runtimeV2, defaultMounts)

        assertEquals("[windows]\nver=2\n", winIni.readText())
    }

    @Test
    fun `excluded subtrees including mixed-case variants are never carried and mono relinks`() = runTest {
        val monoDir = paths.mono("10.4.1").apply {
            File(this, "bin/libmono-2.0-x86_64.dll").apply { parentFile!!.mkdirs() }.writeText("mono")
        }
        val store1 = store(recipe("r1", runtimeV1.manifest.name), mono = { monoDir })
        val dir = store1.prepare("g1", runtimeV1, defaultMounts)

        val excludedFiles =
            listOf(
                "drive_c/Windows/TEMP/cache.tmp",
                "drive_c/windows/logs/setup.log",
                "drive_c/windows/winsxs/manifests/old.manifest",
                "drive_c/windows/Installer/pkg.msi",
                "drive_c/windows/Microsoft.NET/Framework64/mscorlib.dll",
                "drive_c/windows/assembly/gac.dat",
                "drive_c/ProgramData/Package Cache/bundle.exe",
            ).map { rel ->
                File(dir, rel).apply {
                    parentFile!!.mkdirs()
                    writeBytes(peNative(rel))
                }
            }
        val keptProgramData = File(dir, "drive_c/ProgramData/MyGame/config.ini").apply {
            parentFile!!.mkdirs()
            writeText("ok=1")
        }

        val store2 = store(recipe("r2", runtimeV2.manifest.name), mono = { monoDir })
        store2.prepare("g1", runtimeV2, defaultMounts)

        for (file in excludedFiles) {
            assertFalse("excluded file must not carry: ${file.path}", file.exists())
        }
        assertEquals("non-excluded ProgramData sibling still carries", "ok=1", keptProgramData.readText())
        assertTrue(
            "mono symlink is restored by applyMono",
            Files.isSymbolicLink(File(dir, PrefixStore.MONO_LINK).toPath()),
        )
    }

    @Test
    fun `case-differing system32 override merges into template canonical casing without duplicates`() = runTest {
        val dir = store(recipe("r1", runtimeV1.manifest.name)).prepare("g1", runtimeV1, defaultMounts)
        val sys32 = File(dir, "drive_c/windows/system32")
        val lower = File(sys32, "msvcp140.dll")
        Files.delete(lower.toPath())

        // Write with uppercase filename (and uppercase directory if the host FS is case-sensitive).
        val targetDir = File(dir, "drive_c/windows/System32").apply { mkdirs() }
        val upper = File(targetDir, "MSVCP140.DLL")
        val payload = peNative("upper-case-vc-redist")
        upper.writeBytes(payload)

        store(recipe("r2", runtimeV2.manifest.name)).prepare("g1", runtimeV2, defaultMounts)

        val entries = Files.list(sys32.toPath()).use { stream ->
            stream.map { it.fileName.toString() }.filter { it.equals("msvcp140.dll", ignoreCase = true) }.toList()
        }
        assertEquals(listOf("msvcp140.dll"), entries)
        assertFalse(Files.isSymbolicLink(lower.toPath()))
        assertArrayEquals(payload, lower.readBytes())
        // On case-sensitive filesystems, no duplicate System32 sibling may exist beside system32.
        val winDirs = Files.list(File(dir, "drive_c/windows").toPath()).use { stream ->
            stream.map { it.fileName.toString() }.filter { it.equals("system32", ignoreCase = true) }.toList()
        }
        assertEquals(listOf("system32"), winDirs)
    }

    @Test
    fun `type conflicts yield to template and userdata is never touched by carry`() = runTest {
        val dir = store(recipe("r1", runtimeV1.manifest.name)).prepare("g1", runtimeV1, defaultMounts)

        // Old prefix has a real directory where the template has a symlink (kernel32.dll).
        val kernel32 = File(dir, "drive_c/windows/system32/kernel32.dll")
        Files.delete(kernel32.toPath())
        kernel32.mkdirs()
        File(kernel32, "nested.txt").writeText("inside-dir")

        // Old prefix has a real file where the template has a directory (drive_c/windows/Fonts).
        val fonts = File(dir, "drive_c/windows/Fonts")
        fonts.deleteRecursively()
        fonts.writeText("not-a-directory")

        val userSave = File(dir, "drive_c/users/steamuser/Documents/save.bin").apply {
            parentFile!!.mkdirs()
            writeText("save-v1")
        }

        store(recipe("r2", runtimeV2.manifest.name)).prepare("g1", runtimeV2, defaultMounts)

        assertTrue("template symlink beats old directory", Files.isSymbolicLink(kernel32.toPath()))
        assertTrue("template directory beats old file", Files.isDirectory(fonts.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertEquals("userdata survives untouched", "save-v1", userSave.readText())
    }

    @Test
    fun `non-thin prefix or missing record does not carry files`() = runTest {
        val dir = store(recipe("r1", runtimeV1.manifest.name)).prepare("g1", runtimeV1, defaultMounts)
        val extra = File(dir, "drive_c/Program Files/Vendor/legacy.dat").apply {
            parentFile!!.mkdirs()
            writeText("legacy")
        }
        // Remove prefix.json so old record is null (simulating a pre-thin Wine-filled prefix).
        assertTrue(File(dir, PrefixRecord.FILE).delete())

        store(recipe("r2", runtimeV2.manifest.name)).prepare("g1", runtimeV2, defaultMounts)

        assertFalse("files from a non-thin prefix are not carried", extra.exists())
    }

    @Test
    fun `reset clears carried files permanently`() = runTest {
        val store1 = store(recipe("r1", runtimeV1.manifest.name))
        val dir = store1.prepare("g1", runtimeV1, defaultMounts)
        val extra = File(dir, "drive_c/Program Files/Vendor/keep.dat").apply {
            parentFile!!.mkdirs()
            writeText("v1")
        }

        store1.reset("g1")
        store(recipe("r2", runtimeV2.manifest.name)).prepare("g1", runtimeV2, defaultMounts)

        assertFalse("reset must not let carried files resurrect", extra.exists())
    }

    @Test
    fun `rollback restores all moved files when rebuild fails before commit`() = runTest {
        val store1 = store(recipe("r1", runtimeV1.manifest.name))
        val dir = store1.prepare("g1", runtimeV1, defaultMounts)

        val extra = File(dir, "drive_c/Program Files/Vendor/important.bin").apply {
            parentFile!!.mkdirs()
            writeText("precious")
        }
        val msvcp = File(dir, "drive_c/windows/system32/msvcp140.dll")
        val vcPayload = peNative("vc-redist-rollback")
        Files.delete(msvcp.toPath())
        msvcp.writeBytes(vcPayload)

        val templates = PrefixTemplates(paths, recipe("r2", runtimeV2.manifest.name), wine, { Long.MAX_VALUE })
        val template2 = templates.ensure(runtimeV2)
        val failingBuilder = PrefixBuilder(paths, beforeCommit = { throw IOException("simulated disk failure") })
        val oldRecord =
            PrefixRecord("g1", "r1", runtimeV1.manifest.name, 1L, thin = true, stamp = 1L, templateFormat = 2)
        val newRecord =
            PrefixRecord(
                "g1",
                "r2",
                runtimeV2.manifest.name,
                2L,
                thin = true,
                stamp = template2.stamp,
                templateFormat = 2,
            )

        val threw =
            try {
                failingBuilder.rebuild(templates.tree, newRecord, old = oldRecord)
                false
            } catch (_: IOException) {
                true
            }
        assertTrue("rebuild must propagate the commit failure", threw)
        assertEquals("added file rolled back intact", "precious", extra.readText())
        assertFalse("vc_redist DLL rolled back as real file", Files.isSymbolicLink(msvcp.toPath()))
        assertArrayEquals(vcPayload, msvcp.readBytes())
        assertFalse(
            "failed staging directory is cleaned up",
            File(paths.prefixes, "${PrefixBuilder.STAGING}g1").exists(),
        )
    }

    @Test
    fun `staging survives recovery conflicts and is retried when the obstruction is removed`() = runTest {
        val live = store(recipe("r1", runtimeV1.manifest.name)).prepare("g1", runtimeV1, defaultMounts)
        val file = File(live, "drive_c/custom.dat").apply { writeText("live") }
        val staged = File(paths.prefixes, "${PrefixBuilder.STAGING}g1/drive_c/custom.dat").apply {
            parentFile!!.mkdirs()
            writeText("only copy")
        }
        val builder = PrefixBuilder(paths)
        builder.cleanUp()
        assertEquals("only copy", staged.readText())
        assertEquals("live", file.readText())
        assertTrue(file.delete())
        builder.cleanUp()
        assertEquals("only copy", file.readText())
        assertFalse(staged.exists())
    }

    @Test
    fun `cleanUp recovers files from an interrupted staging rebuild and never resurrects after reset`() = runTest {
        val store1 = store(recipe("r1", runtimeV1.manifest.name))
        val dir = store1.prepare("g1", runtimeV1, defaultMounts)

        // Simulate a mid-carry crash: user file already moved into .staging-g1, missing from dir.
        val leftover = File(paths.prefixes, "${PrefixBuilder.STAGING}g1")
        val strandedFile = File(leftover, "drive_c/Program Files/Vendor/stranded.dat").apply {
            parentFile!!.mkdirs()
            writeText("recovered-data")
        }
        val strandedDll = File(leftover, "drive_c/windows/system32/msvcp140.dll").apply {
            parentFile!!.mkdirs()
            writeBytes(peNative("recovered-vc"))
        }
        assertTrue(strandedFile.isFile)
        assertTrue(strandedDll.isFile)

        store(recipe("r2", runtimeV2.manifest.name)).prepare("g1", runtimeV2, defaultMounts)

        assertFalse("leftover staging deleted", leftover.exists())
        assertEquals("recovered-data", File(dir, "drive_c/Program Files/Vendor/stranded.dat").readText())
        assertArrayEquals(peNative("recovered-vc"), File(dir, "drive_c/windows/system32/msvcp140.dll").readBytes())

        // Now simulate leftover staging after reset() deleted dir: must NOT resurrect.
        store1.reset("g1")
        File(leftover, "drive_c/Program Files/Vendor/ghost.dat").apply {
            parentFile!!.mkdirs()
            writeText("should-not-resurrect")
        }
        store(recipe("r2", runtimeV2.manifest.name)).prepare("g1", runtimeV2, defaultMounts)
        assertFalse(leftover.exists())
        assertFalse(File(dir, "drive_c/Program Files/Vendor/ghost.dat").exists())
    }

    @Test
    fun `cleanUp rolls forward complete staging after trash-before-commit crash and reset wipes staging`() = runTest {
        val store1 = store(recipe("r1", runtimeV1.manifest.name))
        val dir = store1.prepare("g1", runtimeV1, defaultMounts)
        val template2 = PrefixTemplates(paths, recipe("r2", runtimeV2.manifest.name), wine, { Long.MAX_VALUE })
            .ensure(runtimeV2)

        // Simulate crash right after renameIntoTrash(dir) and before staging.renameTo(dir):
        // dir is gone, while .staging-g1 has a complete prefix.json matching id="g1" + carried user file.
        deleteTree(dir)
        val staging = File(paths.prefixes, "${PrefixBuilder.STAGING}g1")
        File(staging, "drive_c/Program Files/Vendor/rolled.dat").apply {
            parentFile!!.mkdirs()
            writeText("survived-commit-window")
        }
        File(staging, "system.reg").writeText("WINE REGISTRY Version 2\n")
        File(staging, "dosdevices").mkdirs()
        val validRecord =
            PrefixRecord(
                id = "g1",
                recipe = "r2",
                runtime = runtimeV2.manifest.name,
                createdAt = 10L,
                thin = true,
                stamp = template2.stamp,
                templateFormat = template2.format,
            )
        File(staging, PrefixRecord.FILE).apply {
            parentFile!!.mkdirs()
            writeText(AmphoraJson.encodeToString(PrefixRecord.serializer(), validRecord))
        }

        store(recipe("r2", runtimeV2.manifest.name)).prepare("g1", runtimeV2, defaultMounts)

        assertFalse("staging rolled forward into prefix", staging.exists())
        assertEquals("survived-commit-window", File(dir, "drive_c/Program Files/Vendor/rolled.dat").readText())

        // Complete staging with mismatched record id must be discarded, not rolled forward.
        val badStaging = File(paths.prefixes, "${PrefixBuilder.STAGING}g2")
        File(badStaging, PrefixRecord.FILE).apply {
            parentFile!!.mkdirs()
            writeText(AmphoraJson.encodeToString(PrefixRecord.serializer(), validRecord.copy(id = "other")))
        }
        PrefixBuilder(paths).cleanUp()
        assertFalse(badStaging.exists())
        assertFalse(File(paths.prefixes, "g2").exists())

        // reset() must also delete a complete leftover staging so it cannot resurrect later.
        File(staging, PrefixRecord.FILE).apply {
            parentFile!!.mkdirs()
            writeText(AmphoraJson.encodeToString(PrefixRecord.serializer(), validRecord))
        }
        File(staging, "drive_c/Program Files/Vendor/reset-ghost.dat").apply {
            parentFile!!.mkdirs()
            writeText("ghost")
        }
        store1.reset("g1")
        assertFalse("reset removes leftover staging too", staging.exists())
        store(recipe("r2", runtimeV2.manifest.name)).prepare("g1", runtimeV2, defaultMounts)
        assertFalse(File(dir, "drive_c/Program Files/Vendor/reset-ghost.dat").exists())
    }

    @Test
    fun `double rename failure keeps complete staging and next prepare rolls forward without data loss`() = runTest {
        val store1 = store(recipe("r1", runtimeV1.manifest.name))
        val dir = store1.prepare("g1", runtimeV1, defaultMounts)
        val save = File(dir, "drive_c/Program Files/Vendor/precious.sav").apply {
            parentFile!!.mkdirs()
            writeText("never-lose-me")
        }

        val templates = PrefixTemplates(paths, recipe("r2", runtimeV2.manifest.name), wine, { Long.MAX_VALUE })
        val template2 = templates.ensure(runtimeV2)
        val oldRecord =
            PrefixRecord("g1", "r1", runtimeV1.manifest.name, 1L, thin = true, stamp = 1L, templateFormat = 2)
        val newRecord =
            PrefixRecord(
                "g1",
                "r2",
                runtimeV2.manifest.name,
                2L,
                thin = true,
                stamp = template2.stamp,
                templateFormat = template2.format,
            )
        // Both staging->dir and trashed->dir fail; dir is absent so staging must stay for roll-forward.
        val failingBuilder = PrefixBuilder(paths, moveIntoPlace = { _, _ -> false })
        val threw =
            try {
                failingBuilder.rebuild(templates.tree, newRecord, old = oldRecord)
                false
            } catch (_: IOException) {
                true
            }
        assertTrue(threw)
        val staging = File(paths.prefixes, "${PrefixBuilder.STAGING}g1")
        assertFalse("prefix dir was moved to trash", dir.exists())
        assertTrue("complete staging is preserved on double-rename failure", staging.isDirectory)

        // Next prepare rolls forward staging intact.
        store(recipe("r2", runtimeV2.manifest.name)).prepare("g1", runtimeV2, defaultMounts)
        assertFalse(staging.exists())
        assertEquals("never-lose-me", save.readText())
    }

    @Test
    fun `consecutive stale rebuilds are idempotent and leave trash empty`() = runTest {
        val dir = store(recipe("r1", runtimeV1.manifest.name)).prepare("g1", runtimeV1, defaultMounts)
        val extra = File(dir, "drive_c/Program Files/Vendor/app.cfg").apply {
            parentFile!!.mkdirs()
            writeText("cfg=1")
        }
        val msvcp = File(dir, "drive_c/windows/system32/msvcp140.dll")
        val payload = peNative("msvcp-idempotent")
        Files.delete(msvcp.toPath())
        msvcp.writeBytes(payload)

        val runtimeV3 = installRuntime("amphora-wine-11.0-v3")
        store(recipe("r2", runtimeV2.manifest.name)).prepare("g1", runtimeV2, defaultMounts)
        store(recipe("r3", runtimeV3.manifest.name)).prepare("g1", runtimeV3, defaultMounts)

        assertEquals("cfg=1", extra.readText())
        assertFalse(Files.isSymbolicLink(msvcp.toPath()))
        assertArrayEquals(payload, msvcp.readBytes())
        assertEquals(
            File(runtimeV3.dir, "lib/wine/aarch64-windows/kernel32.dll").canonicalFile,
            File(dir, "drive_c/windows/system32/kernel32.dll").canonicalFile,
        )
        assertTrue("trash is empty after clean rebuilds", paths.trash.list().orEmpty().isEmpty())
    }

    private fun store(recipe: Recipe, mono: () -> File? = { null }) = PrefixStore(
        paths,
        recipe,
        EmptyCoroutineContext,
        wine,
        versionSetter = { _, _, _, _ -> },
        freeSpace = { Long.MAX_VALUE },
        mono = mono,
        monoSetup = { _, _, _ -> },
    )

    private fun recipe(id: String, runtime: String) = Recipe(
        id = id,
        runtime = RuntimeArtifact(runtime, "https://example.invalid/$runtime.tar.xz", "0".repeat(64), 1, 1, 1),
        components = setOf(Component.Wine, Component.Dxvk),
    )

    private fun installRuntime(name: String): InstalledRuntime {
        val dir = paths.runtime(name)
        for ((_, rel) in BUILTIN_FILES) {
            File(dir, rel).apply { parentFile!!.mkdirs() }.writeBytes(peBuiltin("$name:$rel"))
        }
        File(dir, "lib/wine/dxvk/aarch64-windows/d3d11.dll")
            .apply { parentFile!!.mkdirs() }
            .writeBytes(peNative("$name:dxvk:d3d11"))
        File(dir, "lib/wine/extra/aarch64-windows/nvapi64.dll")
            .apply { parentFile!!.mkdirs() }
            .writeBytes(peNative("$name:extra:nvapi64"))
        File(dir, "share/fonts/arial.ttf").apply { parentFile!!.mkdirs() }.writeText("$name:arial")
        File(dir, "share/wine/wine.inf").apply { parentFile!!.mkdirs() }.writeText("[Version]")
        val manifest =
            RuntimeManifest(
                name = name,
                abi = "arm64-v8a",
                minSdk = 31,
                wine = WineInfo("11.0", "0", "wine-11.0", listOf("aarch64")),
                dxvk = D3dInfo("3.1.1", "0", "lib/wine/dxvk", listOf("d3d11")),
                loader = "lib/wine/aarch64-unix/wine",
                server = "bin/wineserver",
                libraryPath = listOf("lib"),
                files = 1,
                bytes = 1,
            )
        return InstalledRuntime(manifest, dir)
    }

    private class PeFakeWine : PrefixInitializer {
        var winIniVersion = 1

        override suspend fun initialize(prefix: File, runtime: InstalledRuntime, log: File) {
            log.writeText("wineboot ok")
            for ((prefixRel, runtimeRel) in BUILTIN_FILES) {
                File(runtime.dir, runtimeRel).copyTo(File(prefix, prefixRel).apply { parentFile!!.mkdirs() })
            }
            // Non-Wine-marked runtime DLL linked identically by linkIdenticalFiles.
            File(runtime.dir, "lib/wine/extra/aarch64-windows/nvapi64.dll").copyTo(
                File(prefix, "drive_c/windows/system32/nvapi64.dll"),
            )
            File(prefix, "system.reg").writeText("WINE REGISTRY Version 2\n")
            File(prefix, "user.reg").writeText("WINE REGISTRY Version 2\n")
            File(prefix, "userdef.reg").writeText("WINE REGISTRY Version 2\n")
            File(prefix, ".update-timestamp").writeText("1794516340\n")
            File(prefix, "drive_c/windows/win.ini").writeText("[windows]\nver=$winIniVersion\n")
            File(prefix, "drive_c/users/steamuser/Documents").mkdirs()
            File(prefix, "dosdevices").mkdirs()
            Files.createSymbolicLink(File(prefix, "dosdevices/c:").toPath(), File("../drive_c").toPath())
            Files.createSymbolicLink(File(prefix, "dosdevices/z:").toPath(), File("/").toPath())
        }
    }

    private companion object {
        val BUILTIN_FILES =
            mapOf(
                "drive_c/windows/system32/kernel32.dll" to "lib/wine/aarch64-windows/kernel32.dll",
                "drive_c/windows/system32/msvcp140.dll" to "lib/wine/aarch64-windows/msvcp140.dll",
                "drive_c/windows/system32/d3d10.dll" to "lib/wine/aarch64-windows/d3d10.dll",
                "drive_c/windows/system32/d3d11.dll" to "lib/wine/aarch64-windows/d3d11.dll",
            )

        fun peBuiltin(body: String): ByteArray = peWithStub("Wine builtin DLL\u0000", body)

        fun pePlaceholder(body: String): ByteArray = peWithStub("Wine placeholder DLL\u0000", body)

        fun peNative(body: String): ByteArray = peWithStub("This program cannot be run in DOS mode.", body)

        private fun peWithStub(stub: String, body: String): ByteArray {
            val stubBytes = stub.encodeToByteArray()
            val bodyBytes = body.encodeToByteArray()
            val header = ByteArray(0x60 + bodyBytes.size)
            header[0] = 'M'.code.toByte()
            header[1] = 'Z'.code.toByte()
            // e_lfanew = 0x60 at DOS header offset 0x3c (little-endian).
            header[0x3c] = 0x60
            stubBytes.copyInto(header, destinationOffset = 0x40, endIndex = minOf(stubBytes.size, 0x20))
            bodyBytes.copyInto(header, destinationOffset = 0x60)
            return header
        }
    }
}
