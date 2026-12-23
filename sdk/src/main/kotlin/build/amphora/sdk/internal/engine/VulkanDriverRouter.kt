package build.amphora.sdk.internal.engine

import build.amphora.sdk.engine.InstalledRuntime
import build.amphora.sdk.engine.RuntimeManifest
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Which bundled Vulkan HAL backend the runtime routes a device to. */
internal enum class VulkanBackend {
    /** Mesa Turnip driver for Adreno 7xx/8xx. */
    TURNIP,

    /** FristOneRR Mesa PanVK driver for supported Mali-G57 devices. */
    PANVK,

    /** Mesa Vulkan wrapper over the vendor HAL for other GPUs. */
    WRAPPER,
}

/** Resolved Vulkan HAL backend and on-disk library path for a session. */
internal data class SelectedVulkanDriver(val backend: VulkanBackend, val halFile: File)

/**
 * Deterministic GPU routing:
 * 1. Adreno 7xx/8xx -> Turnip.
 * 2. Allowlisted Mali-G57 -> bundled FristOneRR PanVK, only when the runtime contains it.
 * 3. Other GPUs -> Vulkan Wrapper, falling back to Turnip for older wrapper-less runtimes.
 *
 * PanVK is deliberately restricted to Mali-G57 until broader device validation exists.
 */
internal object VulkanDriverRouter {
    internal const val DEFAULT_WRAPPER_PATH = "lib/libvulkan_wrapper.so"
    internal const val WRAPPER_SO_NAME = "libvulkan_wrapper.so"
    internal const val PANVK_SO_NAME = "libvulkan_panfrost.so"

    internal const val WRAPPER_CACHE_SUBDIR = "wrapper"
    internal const val WRAPPER_MESA_SUBDIR = "wrapper-mesa"
    internal const val WRAPPER_D3D_SUBDIR = "wrapper-d3d"
    internal const val PANVK_MESA_SUBDIR = "panvk-mesa"
    internal const val PANVK_D3D_SUBDIR = "panvk-d3d"

    /** GPU renderer prefixes verified by the upstream FristOneRR PanVK support table. */
    internal val PANVK_ALLOWLIST: Set<String> = setOf("Mali-G57")

    fun select(runtime: InstalledRuntime, gpu: String?, adreno: Int?): SelectedVulkanDriver? {
        val mesa = runtime.manifest.mesa ?: return null
        val turnipFile = File(runtime.dir, mesa.vulkanDriver)

        if (adreno != null && adreno in 700..899) {
            return SelectedVulkanDriver(VulkanBackend.TURNIP, turnipFile)
        }

        if (isPanvkSupportedGpu(gpu)) {
            val panvkPath = readPanvkPath(runtime)
            val panvkFile = panvkPath?.let { File(runtime.dir, it) }
            if (panvkFile?.isFile == true) {
                return SelectedVulkanDriver(VulkanBackend.PANVK, panvkFile)
            }
        }

        val wrapperRel = mesa.vulkanWrapper ?: DEFAULT_WRAPPER_PATH
        val wrapperFile = File(runtime.dir, wrapperRel)
        if (wrapperFile.isFile) {
            return SelectedVulkanDriver(VulkanBackend.WRAPPER, wrapperFile)
        }
        return SelectedVulkanDriver(VulkanBackend.TURNIP, turnipFile)
    }

    /**
     * PanVK metadata is an optional manifest extension. Read it from the verified
     * runtime archive directly instead of widening the public MesaInfo data-class ABI.
     */
    private fun readPanvkPath(runtime: InstalledRuntime): String? =
        runCatching {
            val runtimeRoot = runtime.dir.canonicalFile
            val manifestFile = File(runtimeRoot, RuntimeManifest.FILE_NAME)
            if (!manifestFile.isFile) {
                null
            } else {
                val relativePath =
                    Json.parseToJsonElement(manifestFile.readText()).jsonObject["mesa"]?.jsonObject
                        ?.get("vulkanPanvk")
                        ?.jsonPrimitive
                        ?.contentOrNull
                        ?.takeIf { path ->
                            path.isNotBlank() &&
                                !File(path).isAbsolute &&
                                path.split('/').none { it.isBlank() || it == "." || it == ".." }
                        }
                relativePath?.takeIf { path ->
                    val candidate = File(runtimeRoot, path).canonicalFile
                    candidate.toPath().startsWith(runtimeRoot.toPath()) && candidate.isFile
                }
            }
        }.getOrNull()

    internal fun isPanvkSupportedGpu(gpu: String?): Boolean {
        val renderer = gpu?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return PANVK_ALLOWLIST.any { renderer.contains(it, ignoreCase = true) }
    }

    /** True when [halPath] points to the bundled Vulkan compatibility wrapper. */
    fun isWrapperHal(halPath: String?): Boolean =
        halPath != null && File(halPath).name == WRAPPER_SO_NAME

    /** True when [halPath] points to the bundled PanVK HAL. */
    fun isPanvkHal(halPath: String?): Boolean =
        halPath != null && File(halPath).name == PANVK_SO_NAME

    /** Driver-specific cache identity used to prevent cache reuse across unlike Vulkan backends. */
    fun cacheDiscriminator(halPath: String?): String? = when {
        isWrapperHal(halPath) -> "wrapper"
        isPanvkHal(halPath) -> "panvk"
        else -> null
    }
}
