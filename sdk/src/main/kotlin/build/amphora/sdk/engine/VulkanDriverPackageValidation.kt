package build.amphora.sdk.engine

import java.io.IOException

/** Pure package checks shared with unit tests; these checks are not a Vulkan ABI certification. */
internal object VulkanDriverPackageValidation {
    fun archivePath(path: String): String {
        if (path.isBlank() || path.startsWith('/') || path.startsWith('\\') || path.contains('\\') ||
            path.contains(':') || path.contains('\u0000')
        ) {
            throw IOException("Unsafe path in driver archive")
        }
        val parts = path.split('/')
        if (parts.any { it.isBlank() || it == "." || it == ".." }) {
            throw IOException("Unsafe path in driver archive")
        }
        return parts.joinToString("/")
    }

    /** ELF64 little-endian ET_DYN for AArch64; checks the header only. */
    fun isArm64SharedLibrary(header: ByteArray): Boolean {
        if (header.size < 24) return false
        val isElf = header[0] == 0x7f.toByte() && header[1] == 0x45.toByte() &&
            header[2] == 0x4c.toByte() && header[3] == 0x46.toByte()
        val elfType = (header[16].toInt() and 0xff) or ((header[17].toInt() and 0xff) shl 8)
        val machine = (header[18].toInt() and 0xff) or ((header[19].toInt() and 0xff) shl 8)
        val version = (header[20].toInt() and 0xff) or
            ((header[21].toInt() and 0xff) shl 8) or
            ((header[22].toInt() and 0xff) shl 16) or
            ((header[23].toInt() and 0xff) shl 24)
        return isElf && header[4].toInt() == 2 && header[5].toInt() == 1 &&
            elfType == 3 && machine == 183 && version == 1
    }
}
