package build.amphora.sdk.internal.engine

import build.amphora.core.ArchiveDigest
import build.amphora.core.ArchiveException
import build.amphora.core.CancelToken
import build.amphora.core.ExtractLimits
import build.amphora.core.ExtractObserver
import build.amphora.core.ExtractPhase
import build.amphora.core.ExtractProgress
import build.amphora.core.extractAddonArchive
import build.amphora.core.extractArchive
import build.amphora.sdk.internal.engine.TarWriter.Companion.MODE_EXEC
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream

/**
 * `amphora-core`'s archive extractor called through the UniFFI bindings on the JVM.
 */
class CoreArchiveTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `extracts read-only tree keeping owner execute bit and reports verify then extract`() {
        val payload = ByteArray(300_000) { (it % 251).toByte() }
        val archive =
            xz(
                TarWriter()
                    .dir("bin/")
                    .file("bin/wine", "loader", MODE_EXEC)
                    .file("lib/wine/aarch64-windows/ntdll.dll", payload)
                    .file("share/fonts/msyh.ttc", "font")
                    .end(),
            )
        val progress = mutableListOf<ExtractProgress>()
        val rust = File(temp.root, "rust")

        val summary = extract(archive, rust, observer = observer { progress += it })

        assertEquals(3uL, summary.files)
        assertEquals((6 + payload.size + 4).toULong(), summary.bytes)
        assertEquals("loader", File(rust, "bin/wine").readText())
        assertTrue(PosixFilePermission.OWNER_EXECUTE in Files.getPosixFilePermissions(File(rust, "bin/wine").toPath()))
        assertFalse(PosixFilePermission.OWNER_WRITE in Files.getPosixFilePermissions(File(rust, "bin/wine").toPath()))
        assertFalse(
            PosixFilePermission.OWNER_EXECUTE in
                Files.getPosixFilePermissions(File(rust, "share/fonts/msyh.ttc").toPath()),
        )
        val size = archive.length().toULong()
        assertEquals(ExtractProgress(ExtractPhase.VERIFY, size, size), progress.first())
        assertEquals(ExtractProgress(ExtractPhase.EXTRACT, size, size), progress.last())
    }

    @Test
    fun `addon extractor strips top-level prefix and supports GNU long names`() {
        val longRel = "sub/" + "a".repeat(120) + ".dll"
        val fullPath = "addon-1.0/$longRel"
        val tar = TarWriter().dir("addon-1.0/")
        tar.entry("././@LongLink", type = 'L', content = "$fullPath\u0000".encodeToByteArray())
        tar.file(fullPath.take(100), "dll-bytes")
        tar.end()
        val archive = xz(tar)
        val dest = File(temp.root, "addon")

        val summary = extractAddonArchive(
            archive.path,
            dest.path,
            digestOf(archive),
            ExtractLimits(10u, 1uL shl 20),
            "addon-1.0",
            observer {},
            CancelToken(),
        )
        assertEquals(1uL, summary.files)
        assertEquals("dll-bytes", File(dest, longRel).readText())
    }

    @Test
    fun `maps rejected archives and digest mismatches to typed exceptions`() {
        val escaping = xz(TarWriter().file("../escape", "x").end())
        val rejected = assertThrows(ArchiveException.Rejected::class.java) { extract(escaping, File(temp.root, "a")) }
        assertEquals("../escape", rejected.entry)
        assertFalse(File(temp.root, "a").exists())

        val good = xz(TarWriter().file("a", "x").end())
        assertThrows(ArchiveException.DigestMismatch::class.java) {
            extract(good, File(temp.root, "b"), digest = ArchiveDigest("0".repeat(64), good.length().toULong()))
        }
    }

    @Test
    fun `a cancelled token stops the extraction and removes its output`() {
        val archive = xz(TarWriter().file("a", "x").end())
        val token = CancelToken().apply { cancel() }
        assertThrows(ArchiveException.Cancelled::class.java) { extract(archive, File(temp.root, "c"), cancel = token) }
        assertFalse(File(temp.root, "c").exists())
    }

    private fun extract(
        archive: File,
        dest: File,
        digest: ArchiveDigest = digestOf(archive),
        observer: ExtractObserver = observer {},
        cancel: CancelToken = CancelToken(),
    ) = extractArchive(archive.path, dest.path, digest, ExtractLimits(10u, 1uL shl 20), observer, cancel)

    private fun observer(onProgress: (ExtractProgress) -> Unit) = object : ExtractObserver {
        override fun onProgress(progress: ExtractProgress) = onProgress(progress)
    }

    private fun xz(tar: TarWriter): File {
        val file = temp.newFile()
        XZOutputStream(file.outputStream(), LZMA2Options()).use { it.write(tar.bytes()) }
        return file
    }

    private fun digestOf(file: File): ArchiveDigest {
        val sha = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
        return ArchiveDigest(sha.joinToString("") { "%02x".format(it) }, file.length().toULong())
    }
}
