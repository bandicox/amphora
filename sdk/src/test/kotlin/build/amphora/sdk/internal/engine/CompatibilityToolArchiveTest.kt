package build.amphora.sdk.internal.engine

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream

class CompatibilityToolArchiveTest {
    @Test
    fun readsAndroidArm64ManifestFromRootOfTarXz() {
        val file = archive(manifestJson(), "amphora-runtime.json")
        try {
            val manifest = CompatibilityToolArchive.readManifest(file, currentSdk = 35)
            assertEquals("proton-ge-arm64-test", manifest.name)
            assertEquals("arm64-v8a", manifest.abi)
            assertEquals(30, manifest.minSdk)
            assertEquals("11.0", manifest.wine.version)
        } finally {
            file.delete()
        }
    }

    @Test
    fun readsTxzAsEquivalentXzCompressedTar() {
        val file = archive(manifestJson(), "amphora-runtime.json", suffix = ".txz")
        try {
            val manifest = CompatibilityToolArchive.readManifest(file, currentSdk = 35)
            assertEquals("proton-ge-arm64-test", manifest.name)
            assertTrue(file.name.endsWith(".txz"))
        } finally {
            file.delete()
        }
    }

    @Test
    fun rejectsGameNativeWcpWithSpecificFormatMessage() {
        val file = archive("""{"type":"Proton","versionName":"11.0-3"}""", "profile.json")
        try {
            val error = runCatching {
                CompatibilityToolArchive.readManifest(file, currentSdk = 35)
            }.exceptionOrNull()
            assertTrue(error is IOException)
            assertTrue(error?.message.orEmpty().contains("WCP"))
            assertTrue(error?.message.orEmpty().contains("cannot be imported directly"))
        } finally {
            file.delete()
        }
    }

    @Test
    fun rejectsDesktopLinuxProtonTarget() {
        val file = archive(manifestJson().replace("android-arm64-bionic", "linux-x86_64-gnu"), "amphora-runtime.json")
        try {
            val error = runCatching { CompatibilityToolArchive.readManifest(file, currentSdk = 35) }.exceptionOrNull()
            assertTrue(error is IOException)
            assertTrue(error?.message.orEmpty().contains("target"))
        } finally {
            file.delete()
        }
    }

    @Test
    fun rejectsManifestOutsideArchiveRoot() {
        val file = archive(manifestJson(), "nested/amphora-runtime.json")
        try {
            val error = runCatching { CompatibilityToolArchive.readManifest(file, currentSdk = 35) }.exceptionOrNull()
            assertTrue(error is IOException)
            assertTrue(error?.message.orEmpty().contains("root"))
        } finally {
            file.delete()
        }
    }

    @Test
    fun rejectsHigherAndroidMinimumSdk() {
        val file = archive(manifestJson().replace("\"minSdk\": 30", "\"minSdk\": 99"), "amphora-runtime.json")
        try {
            val error = runCatching { CompatibilityToolArchive.readManifest(file, currentSdk = 35) }.exceptionOrNull()
            assertTrue(error is IOException)
            assertTrue(error?.message.orEmpty().contains("Android API"))
        } finally {
            file.delete()
        }
    }

    private fun manifestJson(): String = """
        {
          "target": "android-arm64-bionic",
          "name": "proton-ge-arm64-test",
          "abi": "arm64-v8a",
          "minSdk": 30,
          "wine": {
            "version": "11.0",
            "commit": "0123456789abcdef",
            "upstreamTag": "GE-Proton-test",
            "archs": ["aarch64", "arm64ec"]
          },
          "loader": "bin/wine",
          "server": "bin/wineserver",
          "libraryPath": ["lib"],
          "files": 1,
          "bytes": 10
        }
    """.trimIndent()

    private fun archive(manifest: String, entryName: String, suffix: String = ".tar.xz"): File {
        val file = File.createTempFile("amphora-compat-", suffix)
        XZOutputStream(FileOutputStream(file), LZMA2Options()).use { output ->
            writeTarEntry(output, entryName, manifest.encodeToByteArray())
            output.write(ByteArray(1024))
        }
        return file
    }

    private fun writeTarEntry(output: XZOutputStream, name: String, data: ByteArray) {
        val header = ByteArray(512)
        writeString(header, 0, 100, name)
        writeOctal(header, 100, 8, 420L)
        writeOctal(header, 108, 8, 0L)
        writeOctal(header, 116, 8, 0L)
        writeOctal(header, 124, 12, data.size.toLong())
        writeOctal(header, 136, 12, 0L)
        for (index in 148 until 156) header[index] = 32
        header[156] = '0'.code.toByte()
        writeString(header, 257, 6, "ustar\u0000")
        writeString(header, 263, 2, "00")
        val checksum = header.sumOf { it.toInt() and 0xFF }
        val checksumText = checksum.toString(8).padStart(6, '0') + "\u0000 "
        checksumText.encodeToByteArray().copyInto(header, 148)
        output.write(header)
        output.write(data)
        val padding = (512 - data.size % 512) % 512
        if (padding > 0) output.write(ByteArray(padding))
    }

    private fun writeString(header: ByteArray, offset: Int, length: Int, value: String) {
        val bytes = value.encodeToByteArray()
        bytes.copyInto(header, offset, endIndex = minOf(bytes.size, length))
    }

    private fun writeOctal(header: ByteArray, offset: Int, length: Int, value: Long) {
        val text = value.toString(8).padStart(length - 1, '0') + "\u0000"
        text.encodeToByteArray().copyInto(header, offset)
    }
}
