package build.amphora.sdk.internal.engine

import build.amphora.sdk.engine.ImportedVulkanDriver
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

    /** User-imported ARM64 Vulkan HAL. */
    CUSTOM,
}

/** Resolved Vulkan HAL backend and on-disk library path for a session. */
internal data class SelectedVulkanDriver(
    val backend: VulkanBackend,
    val halFile: File,
    val warning: String? = null,
    val driverId: String? = null,
    val libraryDirectories: List<File> = emptyList(),
)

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

    internal const val DRIVER_SETTING_ID = "graphics.vulkanDriver"
    internal const val DRIVER_AUTO = "auto"
    internal const val DRIVER_PANVK = "panvk"
    internal const val DRIVER_TURNIP = "turnip"
    internal const val DRIVER_WRAPPER = "wrapper"
    internal const val DRIVER_IMPORTED = "imported"

    internal const val WRAPPER_CACHE_SUBDIR = "wrapper"
    internal const val WRAPPER_MESA_SUBDIR = "wrapper-mesa"
    internal const val WRAPPER_D3D_SUBDIR = "wrapper-d3d"
    internal const val PANVK_MESA_SUBDIR = "panvk-mesa"
    internal const val PANVK_D3D_SUBDIR = "panvk-d3d"

    /** GPU renderer prefixes verified by the upstream FristOneRR PanVK support table. */
    internal val PANVK_ALLOWLIST: Set<String> = setOf("Mali-G57")

    fun select(
        runtime: InstalledRuntime,
        gpu: String?,
        adreno: Int?,
        preference: String = DRIVER_AUTO,
        importedDriver: ImportedVulkanDriver? = null,
    ): SelectedVulkanDriver? {
        val mesa = runtime.manifest.mesa ?: return null
        if (preference == DRIVER_AUTO) {
            return selectAutomatic(runtime, mesa.vulkanDriver, mesa.vulkanWrapper, gpu, adreno)
        }

        val selected = when (preference) {
            DRIVER_PANVK ->
                readPanvkPath(runtime)?.let { SelectedVulkanDriver(VulkanBackend.PANVK, File(runtime.dir, it)) }
            DRIVER_TURNIP ->
                File(runtime.dir, mesa.vulkanDriver)
                    .takeIf { it.isFile }
                    ?.let { SelectedVulkanDriver(VulkanBackend.TURNIP, it) }
            DRIVER_WRAPPER -> {
                val relativePath = mesa.vulkanWrapper ?: DEFAULT_WRAPPER_PATH
                File(runtime.dir, relativePath)
                    .takeIf { it.isFile }
                    ?.let { SelectedVulkanDriver(VulkanBackend.WRAPPER, it) }
            }
            DRIVER_IMPORTED -> importedDriver?.let { imported ->
                val root = imported.directory.canonicalFile
                val hal = File(root, imported.entry).canonicalFile
                if (!hal.isFile || !hal.toPath().startsWith(root.toPath())) {
                    null
                } else {
                    SelectedVulkanDriver(
                        backend = VulkanBackend.CUSTOM,
                        halFile = hal,
                        driverId = imported.id,
                        libraryDirectories = imported.libraryDirectories.filter { directory ->
                            directory.isDirectory && directory.canonicalFile.toPath().startsWith(root.toPath())
                        },
                    )
                }
            }
            else -> return selectAutomatic(runtime, mesa.vulkanDriver, mesa.vulkanWrapper, gpu, adreno)
        }

        if (selected == null) {
            val automatic = selectAutomatic(runtime, mesa.vulkanDriver, mesa.vulkanWrapper, gpu, adreno) ?: return null
            val requested = when (preference) {
                DRIVER_PANVK -> "PanVK"
                DRIVER_TURNIP -> "Turnip"
                DRIVER_WRAPPER -> "Vulkan Wrapper"
                DRIVER_IMPORTED -> "Imported driver"
                else -> preference
            }
            return automatic.copy(
                warning = "Requested Vulkan driver $requested is not bundled or is invalid in this runtime; " +
                    "Auto selected ${automatic.backend.name}.",
            )
        }

        val compatibilityWarning = when {
            selected.backend == VulkanBackend.PANVK && !isPanvkSupportedGpu(gpu) ->
                "PanVK was forced on GPU '${gpu ?: "unknown"}'; the tested allowlist is Mali-G57."
            selected.backend == VulkanBackend.TURNIP && (adreno == null || adreno !in 700..899) ->
                "Turnip was forced on GPU '${gpu ?: "unknown"}'; this runtime's tested target is Adreno 7xx/8xx."
            selected.backend == VulkanBackend.CUSTOM &&
                importedDriver?.supportedGpu.orEmpty().isNotEmpty() &&
                importedDriver!!.supportedGpu.none { supported ->
                    gpu?.contains(supported, ignoreCase = true) == true
                } ->
                "Imported driver does not list GPU '${gpu ?: "unknown"}' as supported."
            selected.backend == VulkanBackend.CUSTOM ->
                "Imported driver compatibility is unverified; ELF header validation does not prove Vulkan HAL support."
            else -> null
        }
        return selected.copy(warning = compatibilityWarning)
    }

    private fun selectAutomatic(
        runtime: InstalledRuntime,
        turnipRelativePath: String,
        wrapperRelativePath: String?,
        gpu: String?,
        adreno: Int?,
    ): SelectedVulkanDriver? {
        val turnipFile = File(runtime.dir, turnipRelativePath)
        if (adreno != null && adreno in 700..899 && turnipFile.isFile) {
            return SelectedVulkanDriver(VulkanBackend.TURNIP, turnipFile)
        }

        val panvkFile = readPanvkPath(runtime)?.let { File(runtime.dir, it) }
        if (isPanvkSupportedGpu(gpu) && panvkFile?.isFile == true) {
            return SelectedVulkanDriver(VulkanBackend.PANVK, panvkFile)
        }

        val wrapperRelative = wrapperRelativePath ?: DEFAULT_WRAPPER_PATH
        val wrapperFile = File(runtime.dir, wrapperRelative)
        if (wrapperFile.isFile) {
            return SelectedVulkanDriver(VulkanBackend.WRAPPER, wrapperFile)
        }
        return turnipFile.takeIf { it.isFile }?.let { SelectedVulkanDriver(VulkanBackend.TURNIP, it) }
    }

    /**
     * PanVK metadata is an optional manifest extension. Read it from the verified
     * runtime archive directly instead of widening the public MesaInfo data-class ABI.
     */
    private fun readPanvkPath(runtime: InstalledRuntime): String? = runCatching {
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
    fun isWrapperHal(halPath: String?): Boolean = halPath != null && File(halPath).name == WRAPPER_SO_NAME

    /** True when [halPath] points to the bundled PanVK HAL. */
    fun isPanvkHal(halPath: String?): Boolean = halPath != null && File(halPath).name == PANVK_SO_NAME

    /** Driver-specific cache identity used to prevent cache reuse across unlike Vulkan backends. */
    fun cacheDiscriminator(halPath: String?): String? = when {
        isWrapperHal(halPath) -> "wrapper"
        isPanvkHal(halPath) -> "panvk"
        else -> null
    }
}
