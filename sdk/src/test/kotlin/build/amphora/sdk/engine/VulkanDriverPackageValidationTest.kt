package build.amphora.sdk.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VulkanDriverPackageValidationTest {
    @Test
    fun `accepts safe relative library paths`() {
        assertEquals(
            "lib/libvulkan_panfrost.so",
            VulkanDriverPackageValidation.archivePath("lib/libvulkan_panfrost.so"),
        )
    }

    @Test
    fun `rejects archive traversal and absolute paths`() {
        listOf("../outside.so", "lib/../../outside.so", "/absolute.so", "C:/driver.so", "lib\\\\driver.so")
            .forEach { path ->
                val rejected = runCatching { VulkanDriverPackageValidation.archivePath(path) }.isFailure
                assertTrue("Expected path to be rejected: $path", rejected)
            }
    }

    @Test
    fun `accepts only ELF64 little endian AArch64 shared object headers`() {
        val header = ByteArray(24)
        header[0] = 0x7f
        header[1] = 0x45
        header[2] = 0x4c
        header[3] = 0x46
        header[4] = 2
        header[5] = 1
        header[16] = 3
        header[18] = 183.toByte()
        header[20] = 1

        assertTrue(VulkanDriverPackageValidation.isArm64SharedLibrary(header))
        assertFalse(VulkanDriverPackageValidation.isArm64SharedLibrary(header.copyOf(20)))

        val wrongMachine = header.copyOf().apply { this[18] = 62 }
        assertFalse(VulkanDriverPackageValidation.isArm64SharedLibrary(wrongMachine))

        val executable = header.copyOf().apply { this[16] = 2 }
        assertFalse(VulkanDriverPackageValidation.isArm64SharedLibrary(executable))
    }
}
