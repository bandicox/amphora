package build.amphora.sdk.internal.engine

import build.amphora.sdk.engine.FexInfo
import build.amphora.sdk.engine.InstalledRuntime
import build.amphora.sdk.internal.AmphoraPaths
import build.amphora.sdk.internal.session.FossilizeReplayer
import build.amphora.sdk.internal.session.SessionNetwork
import java.io.File
import java.nio.file.Files
import java.util.TimeZone

/**
 * Variables the engine owns for every Wine process of [prefixDir], whether a
 * session or the one-off prefix initialization; settings and user lines
 * cannot override them.
 */
internal fun engineEnv(
    paths: AmphoraPaths,
    runtime: InstalledRuntime,
    prefixDir: File,
    cacheDir: File? = null,
    recordShaders: Boolean = false,
    selectedDriver: SelectedVulkanDriver? = null,
    displayHz: Int = 60,
    timeZoneId: String? = TimeZone.getDefault().id,
): Map<String, String> = linkedMapOf<String, String>(
    "WINEPREFIX" to prefixDir.path,
    "LD_LIBRARY_PATH" to
        (runtime.libraryPath + selectedDriver?.libraryDirectories.orEmpty()).distinct().joinToString(":") { it.path },
    "HOME" to paths.home.path,
    // Proton's user name, so save paths under drive_c/users match Proton's.
    "USER" to "steamuser",
    "TMPDIR" to paths.tmp.path,
    // Prefix files are links into the runtime; the wineserver gives the prefix
    // its own copy before one is modified (12 §3.3).
    "WINE_COW_STORE" to runtime.dir.path,
    // Proton's fullscreen hack renders at the game's resolution and scales to the screen
    // inside the swapchain. Here the desktop has the game's size and the host scales the
    // layer (12 §3.1), so the swapchain must stay the one the driver made.
    "WINE_DISABLE_FULLSCREEN_HACK" to "1",
    // Amphora never ships Linux lsteamclient.dll; without this, Proton's ntdll redirects
    // steamclient64.dll's tier0_s64/vstdlib_s64 imports to ntdll.dll and crashes DllMain.
    "PROTON_DISABLE_LSTEAMCLIENT" to "1",
    // Host-maintained resolv.conf from Android LinkProperties so dnsapi.so works without libandroid.so.
    "WINE_ANDROID_RESOLV_CONF" to SessionNetwork.resolvFile(prefixDir).path,
    // Reported refresh rate for wineandroid.drv EnumDisplaySettings (honors numeric frame caps).
    "WINE_ANDROID_DISPLAY_HZ" to displayHz.coerceIn(24, 240).toString(),
).apply {
    // Pass the host IANA timezone id so ntdll resolves the exact Windows TZ Mapping without /etc/localtime.
    timeZoneId?.trim()?.takeIf { it.isNotEmpty() }?.let { put("TZ", it) }
    runtime.manifest.mesa?.let { mesa ->
        // Route Adreno 7xx/8xx to Turnip, allowlisted Mali-G57 to PanVK, and other GPUs to the wrapper.
        val driver = selectedDriver ?: SelectedVulkanDriver(VulkanBackend.TURNIP, File(runtime.dir, mesa.vulkanDriver))
        val isWrapper = driver.backend == VulkanBackend.WRAPPER
        val isPanvk = driver.backend == VulkanBackend.PANVK
        put("WINE_ANDROID_VULKAN_HAL", driver.halFile.path)
        if (mesa.wgl != null) {
            // Force Zink over Vulkan rather than allowing a silent fallback to softpipe.
            put("GALLIUM_DRIVER", "zink")
        }
        if (cacheDir != null) {
            when {
                isWrapper -> {
                    // Keep the wrapper's persistent VkPipelineCache and Zink/Mesa cache separate from Turnip.
                    put("WRAPPER_CACHE_DIR", File(cacheDir, VulkanDriverRouter.WRAPPER_CACHE_SUBDIR).path)
                    put("MESA_SHADER_CACHE_DIR", File(cacheDir, VulkanDriverRouter.WRAPPER_MESA_SUBDIR).path)
                }
                isPanvk -> {
                    // PanVK uses a distinct Mesa shader cache from Turnip and the vendor wrapper.
                    put("MESA_SHADER_CACHE_DIR", File(cacheDir, VulkanDriverRouter.PANVK_MESA_SUBDIR).path)
                }
                driver.backend == VulkanBackend.CUSTOM -> {
                    val customCache = File(cacheDir, "vulkan-${driver.driverId}")
                    put("AMPHORA_VULKAN_CUSTOM_CACHE_DIR", customCache.path)
                    put("MESA_SHADER_CACHE_DIR", File(customCache, "mesa").path)
                }
                else -> put("MESA_SHADER_CACHE_DIR", cacheDir.path)
            }
            // Mesa-DB packs compiled shaders into bounded DB parts while honoring
            // MESA_SHADER_CACHE_MAX_SIZE (unlike MESA_DISK_CACHE_SINGLE_FILE, which does not evict).
            put("MESA_DISK_CACHE_DATABASE", "1")
            runtime.manifest.fossilize?.takeIf { recordShaders && driver.backend != VulkanBackend.CUSTOM }?.let { foz ->
                val layerFile = File(runtime.dir, foz.layer)
                if (layerFile.isFile) {
                    put("WINE_ANDROID_VULKAN_LAYER", layerFile.path)
                    put("FOSSILIZE_DUMP_PATH", FossilizeReplayer.recordPrefix(cacheDir).path)
                    val readOnly = FossilizeReplayer.readOnlyPoolPaths(cacheDir)
                    if (readOnly.isNotEmpty()) {
                        put("FOSSILIZE_DUMP_PATH_READ_ONLY", readOnly.joinToString(":"))
                    }
                }
            }
        }
    }
    if (cacheDir != null) {
        val d3dCacheDir =
            when (selectedDriver?.backend) {
                VulkanBackend.WRAPPER -> File(cacheDir, VulkanDriverRouter.WRAPPER_D3D_SUBDIR)
                VulkanBackend.PANVK -> File(cacheDir, VulkanDriverRouter.PANVK_D3D_SUBDIR)
                VulkanBackend.CUSTOM -> File(cacheDir, "vulkan-${selectedDriver.driverId}/d3d")
                else -> cacheDir
            }
        if (selectedDriver?.backend == VulkanBackend.CUSTOM) {
            put("AMPHORA_VULKAN_CUSTOM_D3D_CACHE_DIR", d3dCacheDir.path)
        }
        val dosCache = dosPath(d3dCacheDir)
        if (runtime.manifest.vkd3d != null) put("VKD3D_SHADER_CACHE_PATH", dosCache)
        if (runtime.manifest.dxvk != null) put("DXVK_SHADER_CACHE_PATH", dosCache)
    }
    if (runtime.manifest.fex != null) {
        // FEX's defaults (Valve's, shipped in the runtime), as Proton sets it. FEX opens
        // the file from inside Windows, where a bare unix path would resolve against the
        // current drive (D: for a game), so it gets the Z: form.
        put("FEX_APP_CONFIG_LOCATION", dosPath(File(runtime.dir, FexInfo.CONFIG_DIR)) + "\\")
        if (cacheDir != null) {
            // Keep FEX's DiskCache in the per-game cache dir rather than userdata/AppData/Local
            // so clearing cache reclaims it cleanly; FEX requires a trailing backslash.
            put("FEX_DISKCACHEPATH", dosPath(File(cacheDir, "fex-emu")) + "\\")
        }
    }
    runtime.manifest.media?.let { media ->
        put("GST_PLUGIN_SYSTEM_PATH_1_0", File(runtime.dir, media.pluginDir).path)
        if (cacheDir != null) {
            put("WINE_GST_REGISTRY_DIR", cacheDir.path)
        }
    }
}

/**
 * DLL overrides the engine sets for every session, as Proton does for the
 * Direct3D implementations it puts into a prefix: native only, so a missing
 * file is an error instead of a silent fall back to Wine's own. Settings may
 * replace them (the WineD3D choices).
 */
internal fun engineDllOverrides(runtime: InstalledRuntime, prefixDir: File? = null): Map<String, String> =
    linkedMapOf<String, String>().apply {
        for (info in listOfNotNull(runtime.manifest.dxvk, runtime.manifest.vkd3d)) {
            for (dll in info.dlls) put(dll, "n")
        }
        runtime.manifest.mesa?.wgl?.let { wgl ->
            if ("opengl32" in wgl.dlls) put("opengl32", "n")
        }
        // Proton global defensive overrides:
        // - winebth.sys crashes winedevice.exe when Bluetooth probes the host
        // - opencl=n avoids Wine's stub unless a game ships its own native OpenCL DLL
        // - dotnetfx35*.exe=b replaces the broken .NET 3.5 installer with Wine's stub
        // - mshtml= suppresses Wine Gecko plaintext-HTTP installer popups (per-game fixes can override)
        put("winebth.sys", "")
        put("opencl", "n")
        put("dotnetfx35.exe", "b")
        put("dotnetfx35setup.exe", "b")
        put("mshtml", "")
        // Wine builds `icu.dll` as a PE forwarder referencing `icuuc68.dll` / `icuin68.dll`.
        // Without those companion DLLs in the runtime, modern .NET 6+ apps load `icu.dll`
        // and abort on the missing forward target; disabling `icu` lets .NET fall back
        // cleanly to Win32 NLS until a runtime bundles ICU.
        val win64Dir = File(runtime.dir, "lib/wine/aarch64-windows")
        if (File(win64Dir, "icu.dll").isFile && !File(win64Dir, "icuuc68.dll").isFile) {
            put("icu", "")
        }
        // Keep native d3dcompiler_47 active across thin-prefix rebuilds once installed into the prefix,
        // falling back to builtin if a different bitness lacks a native copy.
        if (prefixDir != null && hasNativePrefixDll(prefixDir, "d3dcompiler_47.dll")) {
            put("d3dcompiler_47", "n,b")
        }
    }

internal fun hasNativePrefixDll(prefixDir: File, dllName: String): Boolean {
    val candidates =
        listOf(
            File(prefixDir, "drive_c/windows/system32/$dllName"),
            File(prefixDir, "drive_c/windows/syswow64/$dllName"),
        )
    return candidates.any { file -> file.isFile && !Files.isSymbolicLink(file.toPath()) }
}

/** [file] as Windows sees it through the Z: drive every prefix maps to `/`. */
internal fun dosPath(file: File): String = "Z:" + file.absolutePath.replace('/', '\\')
