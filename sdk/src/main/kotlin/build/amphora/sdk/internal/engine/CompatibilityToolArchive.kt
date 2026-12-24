package build.amphora.sdk.internal.engine

import android.os.Build
import build.amphora.sdk.engine.RuntimeManifest
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tukaani.xz.XZInputStream

/**
 * Reads only the root runtime manifest from an XZ-compressed tar archive.
 *
 * The .txz suffix is an accepted alias for .tar.xz; the bytes, not the filename,
 * determine whether the archive is XZ-compressed tar. GameNative/Winlator WCP
 * packages are also XZ/tar containers, but have a different profile.json contract
 * and cannot be installed as Amphora runtimes without a dedicated adapter.
 *
 * The archive is not installed here. The Rust RuntimeStore performs the
 * authoritative SHA-256, path, file-count, byte-count, manifest and extraction
 * checks before making any imported runtime visible.
 */
internal object CompatibilityToolArchive {
    private const val TAR_BLOCK_SIZE = 512
    private const val MAX_MANIFEST_BYTES = 1024L * 1024L
    private const val MAX_SCAN_BYTES = 4L * 1024L * 1024L * 1024L
    private const val MAX_TAR_ENTRIES = 250_000
    private const val MAX_RUNTIME_FILES = 200_000
    private const val MAX_RUNTIME_BYTES = 8L * 1024L * 1024L * 1024L
    private val xzMagic = byteArrayOf(0xFD.toByte(), 0x37, 0x7A, 0x58, 0x5A, 0x00)
    private val json = Json { ignoreUnknownKeys = true }

    fun readManifest(archive: File, currentSdk: Int = Build.VERSION.SDK_INT): RuntimeManifest {
        if (!archive.isFile || archive.length() < xzMagic.size) {
            throw IOException("Select a valid XZ-compressed tar archive (.tar.xz or .txz)")
        }
        FileInputStream(archive).use { input ->
            val magic = ByteArray(xzMagic.size)
            readExact(input, magic)
            if (!magic.contentEquals(xzMagic)) {
                throw IOException("Compatibility tools must be XZ-compressed tar archives (.tar.xz or .txz)")
            }
        }

        val manifestText = XZInputStream(BufferedInputStream(FileInputStream(archive))).use(::findManifest)
        val root = try {
            Json.parseToJsonElement(manifestText).jsonObject
        } catch (error: Exception) {
            throw IOException("amphora-runtime.json is not valid JSON", error)
        }

        if (root["target"]?.jsonPrimitive?.contentOrNull != RuntimeManifest.TARGET_ANDROID) {
            throw IOException("Unsupported compatibility tool target; expected android-arm64-bionic")
        }
        if (root["abi"]?.jsonPrimitive?.contentOrNull != "arm64-v8a") {
            throw IOException("Unsupported compatibility tool ABI; expected arm64-v8a")
        }
        val declaredMinSdk = root["minSdk"]?.jsonPrimitive?.intOrNull
            ?: throw IOException("Runtime manifest is missing a valid minSdk")
        if (declaredMinSdk < 30 || declaredMinSdk > currentSdk) {
            throw IOException(
                "Compatibility tool requires Android API $declaredMinSdk; this device supports API $currentSdk",
            )
        }

        val manifest = try {
            json.decodeFromString<RuntimeManifest>(manifestText)
        } catch (error: SerializationException) {
            throw IOException("Runtime manifest is missing required Amphora fields", error)
        } catch (error: IllegalArgumentException) {
            throw IOException("Runtime manifest contains invalid values", error)
        }

        if (!SAFE_RUNTIME_NAME.matches(manifest.name)) {
            throw IOException("Runtime manifest has an unsafe or invalid runtime name")
        }
        if (manifest.wine.version.isBlank() || manifest.loader.isBlank() || manifest.server.isBlank()) {
            throw IOException("Runtime manifest is missing Wine, loader, or wineserver metadata")
        }
        if (manifest.files !in 1..MAX_RUNTIME_FILES || manifest.bytes !in 1..MAX_RUNTIME_BYTES) {
            throw IOException("Runtime manifest exceeds supported file-count or unpacked-size limits")
        }
        if (!isSafeRelativePath(manifest.loader) || !isSafeRelativePath(manifest.server) ||
            manifest.libraryPath.isEmpty() || manifest.libraryPath.any { !isSafeRelativePath(it) }
        ) {
            throw IOException("Runtime manifest contains an invalid library or executable path")
        }
        return manifest
    }

    private fun findManifest(input: InputStream): String {
        val header = ByteArray(TAR_BLOCK_SIZE)
        var entries = 0
        var scannedBytes = 0L
        var foundWcpProfile = false
        while (true) {
            val hasHeader = readBlockOrEof(input, header)
            if (!hasHeader) break
            if (header.all { it == 0.toByte() }) break
            entries++
            if (entries > MAX_TAR_ENTRIES) throw IOException("Compatibility tool archive contains too many entries")
            validateHeaderChecksum(header)

            val name = field(header, 0, 100)
            val prefix = field(header, 345, 155)
            val path = if (prefix.isEmpty()) name else "$prefix/$name"
            val normalizedPath = path.removePrefix("./")
            val size = parseOctal(header, 124, 12)
            if (size < 0 || size > MAX_RUNTIME_BYTES) {
                throw IOException("Compatibility tool archive has an invalid tar entry size")
            }
            val type = header[156].toInt().toChar()
            val isRegularFile = type == '\u0000' || type == '0'

            if (normalizedPath == RuntimeManifest.FILE_NAME) {
                if (!isRegularFile) throw IOException("Runtime manifest is not a regular file")
                if (size <= 0 || size > MAX_MANIFEST_BYTES) {
                    throw IOException("Runtime manifest is empty or exceeds the 1 MiB limit")
                }
                val bytes = ByteArray(size.toInt())
                readExact(input, bytes)
                skipExact(input, padding(size))
                return bytes.decodeToString(throwOnInvalidSequence = true)
            }

            if (normalizedPath == "profile.json" && isRegularFile) {
                foundWcpProfile = true
            }

            val skipped = size + padding(size)
            scannedBytes += skipped
            if (scannedBytes > MAX_SCAN_BYTES) {
                throw IOException("Runtime manifest was not found near the start of the archive")
            }
            skipExact(input, skipped)
        }
        if (foundWcpProfile) {
            throw IOException(
                "Detected a GameNative/Winlator WCP package (root profile.json). " +
                    "WCP uses a different runtime layout and cannot be imported directly. " +
                    "Renaming it to .tar.xz will not make it Amphora-compatible.",
            )
        }
        throw IOException("Archive is missing the root amphora-runtime.json manifest")
    }

    private fun field(header: ByteArray, offset: Int, length: Int): String {
        var end = offset
        val limit = offset + length
        while (end < limit && header[end] != 0.toByte()) end++
        return header.copyOfRange(offset, end).toString(Charsets.UTF_8)
    }

    private fun parseOctal(header: ByteArray, offset: Int, length: Int): Long {
        val text = field(header, offset, length).trim()
        if (text.isEmpty()) return 0L
        var value = 0L
        for (char in text) {
            if (char !in '0'..'7') throw IOException("Unsupported tar numeric field")
            if (value > (Long.MAX_VALUE - (char - '0')) / 8L) {
                throw IOException("Tar entry size overflows")
            }
            value = value * 8L + (char - '0')
        }
        return value
    }

    private fun validateHeaderChecksum(header: ByteArray) {
        val declared = parseOctal(header, 148, 8)
        var actual = 0L
        for (index in header.indices) {
            actual += if (index in 148..155) 32 else header[index].toInt() and 0xFF
        }
        if (actual != declared) throw IOException("Tar header checksum mismatch")
    }

    private fun padding(size: Long): Long = (TAR_BLOCK_SIZE - (size % TAR_BLOCK_SIZE)) % TAR_BLOCK_SIZE

    private fun readBlockOrEof(input: InputStream, block: ByteArray): Boolean {
        var offset = 0
        while (offset < block.size) {
            val count = input.read(block, offset, block.size - offset)
            if (count < 0) {
                if (offset == 0) return false
                throw IOException("Truncated tar header")
            }
            if (count > 0) offset += count
        }
        return true
    }

    private fun readExact(input: InputStream, target: ByteArray) {
        var offset = 0
        while (offset < target.size) {
            val count = input.read(target, offset, target.size - offset)
            if (count < 0) throw IOException("Truncated compatibility tool archive")
            if (count > 0) offset += count
        }
    }

    private fun skipExact(input: InputStream, bytes: Long) {
        var remaining = bytes
        val buffer = ByteArray(16 * 1024)
        while (remaining > 0) {
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (count < 0) throw IOException("Truncated compatibility tool archive")
            if (count > 0) remaining -= count.toLong()
        }
    }

    private fun isSafeRelativePath(path: String): Boolean =
        path.isNotBlank() && !path.startsWith('/') && !path.contains('\\') &&
            path.split('/').all { it.isNotBlank() && it != "." && it != ".." }

    private val SAFE_RUNTIME_NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,95}")
}
