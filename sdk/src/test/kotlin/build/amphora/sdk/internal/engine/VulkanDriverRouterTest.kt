package build.amphora.sdk.internal.engine

import build.amphora.sdk.container.PrefixStore
import build.amphora.sdk.engine.Component
import build.amphora.sdk.engine.D3dInfo
import build.amphora.sdk.engine.FossilizeInfo
import build.amphora.sdk.engine.ImportedVulkanDriver
import build.amphora.sdk.engine.InstalledRuntime
import build.amphora.sdk.engine.MesaInfo
import build.amphora.sdk.engine.Recipe
import build.amphora.sdk.engine.RuntimeArtifact
import build.amphora.sdk.engine.RuntimeManifest
import build.amphora.sdk.engine.WineInfo
import build.amphora.sdk.internal.AmphoraPaths
import build.amphora.sdk.internal.session.FossilizeReplayer
import build.amphora.sdk.internal.session.ScreenSize
import build.amphora.sdk.internal.session.SessionPlanner
import build.amphora.sdk.internal.session.ShaderCacheSync
import build.amphora.sdk.library.Game
import build.amphora.sdk.library.PeArch
import build.amphora.sdk.session.LaunchTarget
import build.amphora.sdk.settings.SettingsRepository
import build.amphora.sdk.settings.SettingsStore
import java.io.File
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VulkanDriverRouterTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var paths: AmphoraPaths
    private lateinit var runtimeDir: File
    private lateinit var cacheDir: File

    @Before
    fun setUp() {
        paths = AmphoraPaths(temp.newFolder("files"), temp.newFolder("cache"), null)
        runtimeDir = paths.runtime("amphora-rt-test").apply { mkdirs() }
        cacheDir = temp.newFolder("game-cache")
        File(runtimeDir, "lib/libvulkan_freedreno.so").apply {
            parentFile!!.mkdirs()
            writeBytes(ByteArray(128))
        }
        File(runtimeDir, "lib/libvulkan_wrapper.so").apply {
            parentFile!!.mkdirs()
            writeBytes(ByteArray(128))
        }
        File(runtimeDir, "lib/libvulkan_panfrost.so").apply {
            parentFile!!.mkdirs()
            writeBytes(ByteArray(128))
        }
        File(runtimeDir, "lib/libVkLayer_fossilize.so").apply {
            parentFile!!.mkdirs()
            writeBytes(ByteArray(128))
        }
        File(runtimeDir, "bin/fossilize-replay").apply {
            parentFile!!.mkdirs()
            writeBytes(ByteArray(128))
        }
    }

    private fun manifest(withWrapper: Boolean = true): RuntimeManifest = RuntimeManifest(
        name = "amphora-rt-test",
        abi = "arm64-v8a",
        minSdk = 30,
        wine = WineInfo("11.0", "aaa", "experimental-11.0", listOf("aarch64")),
        dxvk = D3dInfo("v3.1.1", "dxvksha", "lib/wine/dxvk", listOf("d3d11", "dxgi")),
        vkd3d = D3dInfo("v3.0.1", "vkd3dsha", "lib/wine/vkd3d-proton", listOf("d3d12")),
        mesa =
        MesaInfo(
            version = "26.3.1",
            vulkanDriver = "lib/libvulkan_freedreno.so",
            vulkanWrapper = if (withWrapper) "lib/libvulkan_wrapper.so" else null,
            wrapperCommit = if (withWrapper) "a21a5d2ec82adcba0741b168aa48346b276884e4" else null,
        ),
        fossilize = FossilizeInfo("556da9ff"),
        loader = "lib/wine/aarch64-unix/wine",
        server = "bin/wineserver",
        libraryPath = listOf("lib"),
        files = 10,
        bytes = 1000L,
    )

    private fun runtime(
        withWrapper: Boolean = true,
        withPanvk: Boolean = true,
        panvkPath: String = "lib/libvulkan_panfrost.so",
    ): InstalledRuntime {
        val panvkField = if (withPanvk) "\"$panvkPath\"" else "null"
        File(runtimeDir, RuntimeManifest.FILE_NAME).writeText(
            """{"mesa":{"vulkanPanvk":$panvkField}}""",
        )
        return InstalledRuntime(manifest(withWrapper), runtimeDir)
    }

    @Test
    fun `manual imported driver selection routes its HAL and isolates cache paths`() {
        val rt = runtime()
        val packageDir = temp.newFolder("custom-driver")
        val libraryDir = File(packageDir, "lib").apply { mkdirs() }
        val importedHal = File(libraryDir, "libvulkan_custom.so").apply { writeBytes(ByteArray(128)) }
        val imported = ImportedVulkanDriver(
            id = "driver-0123456789abcdef",
            name = "Custom test HAL",
            version = "1.0",
            abi = "arm64-v8a",
            entry = "lib/libvulkan_custom.so",
            sha256 = "test",
            directory = packageDir,
            libraryDirectories = listOf(libraryDir),
        )
        val selected = VulkanDriverRouter.select(
            rt,
            "Mali-G57 MC2",
            null,
            VulkanDriverRouter.DRIVER_IMPORTED,
            imported,
        )
        assertNotNull(selected)
        assertEquals(VulkanBackend.CUSTOM, selected!!.backend)
        assertEquals(importedHal.canonicalFile, selected.halFile.canonicalFile)
        assertTrue(selected.warning.orEmpty().contains("compatibility is unverified"))

        val env = engineEnv(paths, rt, paths.prefix("default"), cacheDir, selectedDriver = selected)
        assertEquals(importedHal.path, env["WINE_ANDROID_VULKAN_HAL"])
        assertTrue(env["LD_LIBRARY_PATH"].orEmpty().contains(libraryDir.path))
        assertEquals(File(cacheDir, "vulkan-${imported.id}").path, env["AMPHORA_VULKAN_CUSTOM_CACHE_DIR"])
        assertEquals(
            File(cacheDir, "vulkan-${imported.id}/d3d").path,
            env["AMPHORA_VULKAN_CUSTOM_D3D_CACHE_DIR"],
        )
        assertEquals(
            dosPath(File(cacheDir, "vulkan-${imported.id}/d3d")),
            env["DXVK_SHADER_CACHE_PATH"],
        )
    }

    @Test
    fun `manual preference selects the requested bundled Vulkan HAL`() {
        val rt = runtime()
        assertEquals(
            VulkanBackend.PANVK,
            VulkanDriverRouter.select(rt, "Mali-G57 MC2", null, VulkanDriverRouter.DRIVER_PANVK)!!.backend,
        )
        assertEquals(
            VulkanBackend.TURNIP,
            VulkanDriverRouter.select(rt, "Mali-G57 MC2", null, VulkanDriverRouter.DRIVER_TURNIP)!!.backend,
        )
        assertEquals(
            VulkanBackend.WRAPPER,
            VulkanDriverRouter.select(rt, "Mali-G57 MC2", null, VulkanDriverRouter.DRIVER_WRAPPER)!!.backend,
        )
    }

    @Test
    fun `missing manually requested driver falls back to Auto with a warning`() {
        val rt = runtime(withPanvk = false)
        val selected = VulkanDriverRouter.select(rt, "Mali-G57 MC2", null, VulkanDriverRouter.DRIVER_PANVK)
        assertNotNull(selected)
        assertEquals(VulkanBackend.WRAPPER, selected!!.backend)
        assertTrue(selected.warning.orEmpty().contains("PanVK"))
    }

    @Test
    fun `manual PanVK on an unlisted GPU is selected but warns about compatibility`() {
        val selected = VulkanDriverRouter.select(
            runtime(),
            "Mali-G720",
            null,
            VulkanDriverRouter.DRIVER_PANVK,
        )
        assertNotNull(selected)
        assertEquals(VulkanBackend.PANVK, selected!!.backend)
        assertTrue(selected.warning.orEmpty().contains("tested allowlist"))
    }

    @Test
    fun `routes Adreno 7xx and 8xx to Turnip`() {
        val rt = runtime()
        for (model in listOf(730, 740, 750, 830)) {
            val selected = VulkanDriverRouter.select(rt, "Adreno (TM) $model", model)
            assertNotNull(selected)
            assertEquals(VulkanBackend.TURNIP, selected!!.backend)
            assertEquals(File(runtimeDir, "lib/libvulkan_freedreno.so"), selected.halFile)
            assertFalse(VulkanDriverRouter.isWrapperHal(selected.halFile.path))
        }
    }

    @Test
    fun `routes Mali, PowerVR, Xclipse, Adreno 6xx, and unknown GPUs to wrapper when bundled`() {
        val rt = runtime()
        val cases =
            listOf(
                "Mali-G720-Immortalis MC12" to null,
                "Mali-G715" to null,
                "Mali-G610 MC6" to null,
                "Mali-G68" to null,
                "PowerVR B-Series BXM-8-256" to null,
                "Samsung Xclipse 940" to null,
                "Adreno (TM) 660" to 660,
                null to null,
            )
        for ((gpu, adreno) in cases) {
            val selected = VulkanDriverRouter.select(rt, gpu, adreno)
            assertNotNull("gpu=$gpu", selected)
            assertEquals("gpu=$gpu", VulkanBackend.WRAPPER, selected!!.backend)
            assertEquals(File(runtimeDir, "lib/libvulkan_wrapper.so"), selected.halFile)
            assertTrue(VulkanDriverRouter.isWrapperHal(selected.halFile.path))
        }
    }

    @Test
    fun `routes Mali G57 to PanVK when the runtime contains the HAL`() {
        val rt = runtime()
        val selected = VulkanDriverRouter.select(rt, "Mali-G57 MC2", null)
        assertNotNull(selected)
        assertEquals(VulkanBackend.PANVK, selected!!.backend)
        assertEquals(File(runtimeDir, "lib/libvulkan_panfrost.so"), selected.halFile)
        assertTrue(VulkanDriverRouter.isPanvkHal(selected.halFile.path))
        assertFalse(VulkanDriverRouter.isWrapperHal(selected.halFile.path))
    }

    @Test
    fun `falls back to wrapper when PanVK is not bundled or the GPU is not allowlisted`() {
        val rt = runtime(withPanvk = false)
        val selected = VulkanDriverRouter.select(rt, "Mali-G57 MC2", null)
        assertNotNull(selected)
        assertEquals(VulkanBackend.WRAPPER, selected!!.backend)
        assertEquals(File(runtimeDir, "lib/libvulkan_wrapper.so"), selected.halFile)
        assertEquals(VulkanBackend.WRAPPER, VulkanDriverRouter.select(runtime(), "Mali-G68", null)!!.backend)
    }

    @Test
    fun `rejects PanVK paths that escape the runtime root`() {
        File(runtimeDir.parentFile, "outside/lib").apply { mkdirs() }
        File(runtimeDir.parentFile, "outside/lib/libvulkan_panfrost.so").writeBytes(ByteArray(128))
        val rt = runtime(panvkPath = "../outside/lib/libvulkan_panfrost.so")
        val selected = VulkanDriverRouter.select(rt, "Mali-G57 MC2", null)
        assertNotNull(selected)
        assertEquals(VulkanBackend.WRAPPER, selected!!.backend)
    }

    @Test
    fun `falls back gracefully to Turnip when wrapper binary is absent`() {
        File(runtimeDir, "lib/libvulkan_wrapper.so").delete()
        val rt = runtime(withWrapper = false)
        val selected = VulkanDriverRouter.select(rt, "Mali-G715", null)
        assertNotNull(selected)
        assertEquals(VulkanBackend.TURNIP, selected!!.backend)
        assertEquals(File(runtimeDir, "lib/libvulkan_freedreno.so"), selected.halFile)
    }

    @Test
    fun `PanVK allowlist stays limited to Mali G57`() {
        assertEquals(setOf("Mali-G57"), VulkanDriverRouter.PANVK_ALLOWLIST)
        assertTrue(VulkanDriverRouter.isPanvkSupportedGpu("Mali-G57 MC2"))
        assertFalse(VulkanDriverRouter.isPanvkSupportedGpu("Mali-G720"))
        assertFalse(VulkanDriverRouter.isPanvkSupportedGpu(null))
    }

    @Test
    fun `engineEnv isolates wrapper pipeline, Mesa, and D3D cache directories from Turnip`() {
        val rt = runtime()
        val prefixDir = paths.prefix("default")
        val turnipEnv =
            engineEnv(
                paths,
                rt,
                prefixDir,
                cacheDir,
                selectedDriver = VulkanDriverRouter.select(rt, "Adreno (TM) 830", 830),
            )
        assertEquals(File(runtimeDir, "lib/libvulkan_freedreno.so").path, turnipEnv["WINE_ANDROID_VULKAN_HAL"])
        assertNull(turnipEnv["WRAPPER_CACHE_DIR"])
        assertEquals(cacheDir.path, turnipEnv["MESA_SHADER_CACHE_DIR"])
        assertEquals(dosPath(cacheDir), turnipEnv["DXVK_SHADER_CACHE_PATH"])
        assertEquals(dosPath(cacheDir), turnipEnv["VKD3D_SHADER_CACHE_PATH"])

        val wrapperEnv =
            engineEnv(
                paths,
                rt,
                prefixDir,
                cacheDir,
                selectedDriver = VulkanDriverRouter.select(rt, "Mali-G715", null),
            )
        assertEquals(File(runtimeDir, "lib/libvulkan_wrapper.so").path, wrapperEnv["WINE_ANDROID_VULKAN_HAL"])
        assertEquals(File(cacheDir, "wrapper").path, wrapperEnv["WRAPPER_CACHE_DIR"])
        assertEquals(File(cacheDir, "wrapper-mesa").path, wrapperEnv["MESA_SHADER_CACHE_DIR"])
        assertEquals(dosPath(File(cacheDir, "wrapper-d3d")), wrapperEnv["DXVK_SHADER_CACHE_PATH"])
        assertEquals(dosPath(File(cacheDir, "wrapper-d3d")), wrapperEnv["VKD3D_SHADER_CACHE_PATH"])

        val panvkEnv =
            engineEnv(
                paths,
                rt,
                prefixDir,
                cacheDir,
                selectedDriver = VulkanDriverRouter.select(rt, "Mali-G57 MC2", null),
            )
        assertEquals(File(runtimeDir, "lib/libvulkan_panfrost.so").path, panvkEnv["WINE_ANDROID_VULKAN_HAL"])
        assertNull(panvkEnv["WRAPPER_CACHE_DIR"])
        assertEquals(File(cacheDir, "panvk-mesa").path, panvkEnv["MESA_SHADER_CACHE_DIR"])
        assertEquals(dosPath(File(cacheDir, "panvk-d3d")), panvkEnv["DXVK_SHADER_CACHE_PATH"])
        assertEquals(dosPath(File(cacheDir, "panvk-d3d")), panvkEnv["VKD3D_SHADER_CACHE_PATH"])
    }

    @Test
    fun `SessionPlanner routes Mali devices to wrapper and creates isolated cache subdirectories`() = runTest {
        val recipe =
            Recipe(
                id = "test",
                components = setOf(Component.Wine, Component.Fex, Component.Mesa),
                runtime =
                RuntimeArtifact(
                    name = "amphora-rt-test",
                    url = "https://example.invalid/rt.tar.xz",
                    sha256 = "0".repeat(64),
                    size = 100L,
                    files = 10,
                    bytes = 1000L,
                ),
            )
        val store = SettingsStore(paths, EmptyCoroutineContext)
        val settings = SettingsRepository(store, recipe)
        val prefixes = PrefixStore(paths, recipe, EmptyCoroutineContext)
        val planner =
            SessionPlanner(
                paths = paths,
                recipe = recipe,
                prefixes = prefixes,
                settings = settings,
                drives = { emptyList() },
                gpu = { "Mali-G720-Immortalis MC12" to null },
            ) { ScreenSize(1920, 1080) }

        val exe = temp.newFile("game.exe").apply { writeText("MZ") }
        val game =
            Game(
                id = "g-mali",
                title = "Heaven",
                exePath = exe.path,
                exeSize = exe.length(),
                exeSha256 = "a".repeat(64),
                arch = PeArch.X64,
                prefixId = Game.DEFAULT_PREFIX,
                addedAt = 1L,
            )
        val plan = planner.plan(LaunchTarget.Play(game), runtime(), now = 1_000L)
        assertEquals(File(runtimeDir, "lib/libvulkan_wrapper.so").path, plan.spec.env["WINE_ANDROID_VULKAN_HAL"])
        assertEquals(File(plan.cacheDir, "wrapper").path, plan.spec.env["WRAPPER_CACHE_DIR"])

        planner.prepareCacheDir(plan, Game.DEFAULT_PREFIX)
        assertTrue(File(plan.cacheDir, "wrapper").isDirectory)
        assertTrue(File(plan.cacheDir, "wrapper-mesa").isDirectory)
        assertTrue(File(plan.cacheDir, "wrapper-d3d").isDirectory)

        assertNull(settings.setGame(game, VulkanDriverRouter.DRIVER_SETTING_ID, VulkanDriverRouter.DRIVER_PANVK))
        val manuallySelectedPlan = planner.plan(LaunchTarget.Play(game), runtime(), now = 1_500L)
        assertEquals(
            File(runtimeDir, "lib/libvulkan_panfrost.so").path,
            manuallySelectedPlan.spec.env["WINE_ANDROID_VULKAN_HAL"],
        )

        val panvkPlanner =
            SessionPlanner(
                paths = paths,
                recipe = recipe,
                prefixes = prefixes,
                settings = settings,
                drives = { emptyList() },
                gpu = { "Mali-G57 MC2" to null },
            ) { ScreenSize(1920, 1080) }
        val panvkPlan = panvkPlanner.plan(LaunchTarget.Play(game), runtime(), now = 2_000L)
        assertEquals(File(runtimeDir, "lib/libvulkan_panfrost.so").path, panvkPlan.spec.env["WINE_ANDROID_VULKAN_HAL"])
        assertNull(panvkPlan.spec.env["WRAPPER_CACHE_DIR"])
        panvkPlanner.prepareCacheDir(panvkPlan, Game.DEFAULT_PREFIX)
        assertTrue(File(panvkPlan.cacheDir, "panvk-mesa").isDirectory)
        assertTrue(File(panvkPlan.cacheDir, "panvk-d3d").isDirectory)
    }

    @Test
    fun `FossilizeReplayer forwards wrapper HAL, WRAPPER_CACHE_DIR, and isolates driver stamp`() {
        val rt = runtime()
        FossilizeReplayer.ensureDirs(cacheDir)
        File(FossilizeReplayer.poolDir(cacheDir), "cloud.foz").writeBytes(ByteArray(512))

        val wrapperDir = File(cacheDir, "wrapper").path
        val wrapperHal = File(runtimeDir, "lib/libvulkan_wrapper.so").path
        val sessionEnv =
            mapOf(
                "WINE_ANDROID_VULKAN_HAL" to wrapperHal,
                "WRAPPER_CACHE_DIR" to wrapperDir,
                "MESA_SHADER_CACHE_DIR" to File(cacheDir, "wrapper-mesa").path,
                "MESA_DISK_CACHE_DATABASE" to "1",
            )
        var capturedEnv: Map<String, String> = emptyMap()
        val outcome =
            FossilizeReplayer.prepareIfNeeded(rt, cacheDir, sessionEnv) { _, env ->
                capturedEnv = env
                FossilizeReplayer.ReplayOutcome(ran = true, exitCode = 0, completed = 10, total = 10)
            }
        assertTrue(outcome.ran)
        assertEquals(wrapperHal, capturedEnv["WINE_ANDROID_VULKAN_HAL"])
        assertEquals(wrapperDir, capturedEnv["WRAPPER_CACHE_DIR"])
        assertEquals("amphora-rt-test:wrapper", File(FossilizeReplayer.rootDir(cacheDir), "driver.stamp").readText())

        val panvkCache = File(cacheDir, "panvk-fossilize").apply { mkdirs() }
        FossilizeReplayer.ensureDirs(panvkCache)
        File(FossilizeReplayer.poolDir(panvkCache), "cloud.foz").writeBytes(ByteArray(512))
        val panvkHal = File(runtimeDir, "lib/libvulkan_panfrost.so").path
        val panvkEnv = mapOf("WINE_ANDROID_VULKAN_HAL" to panvkHal)
        val panvkOutcome =
            FossilizeReplayer.prepareIfNeeded(runtime(), panvkCache, panvkEnv) { _, _ ->
                FossilizeReplayer.ReplayOutcome(ran = true, exitCode = 0, completed = 10, total = 10)
            }
        assertTrue(panvkOutcome.ran)
        assertEquals("amphora-rt-test:panvk", File(FossilizeReplayer.rootDir(panvkCache), "driver.stamp").readText())
    }

    @Test
    fun `ShaderCacheSync isolates wrapper cloud bucket from Turnip`() {
        val m = manifest()
        assertEquals("dxvk3-vkd3d3", ShaderCacheSync.shaderBucket(m))
        assertEquals("dxvk3-vkd3d3", ShaderCacheSync.shaderBucket(m, isWrapper = false))
        assertEquals("dxvk3-vkd3d3-wrapper", ShaderCacheSync.shaderBucket(m, isWrapper = true))
        assertEquals("dxvk3-vkd3d3-panvk", ShaderCacheSync.shaderBucket(m, isWrapper = false, isPanvk = true))

        FossilizeReplayer.ensureDirs(cacheDir)
        val foz = ByteArray(256).apply {
            val magic =
                byteArrayOf(
                    0x81.toByte(),
                    'F'.code.toByte(),
                    'O'.code.toByte(),
                    'S'.code.toByte(),
                    'S'.code.toByte(),
                    'I'.code.toByte(),
                    'L'.code.toByte(),
                    'I'.code.toByte(),
                    'Z'.code.toByte(),
                    'E'.code.toByte(),
                    'D'.code.toByte(),
                    'B'.code.toByte(),
                    0,
                    0,
                    0,
                    6,
                )
            magic.copyInto(this)
        }
        File(FossilizeReplayer.recordDir(cacheDir), "app_cache.1.0.foz").writeBytes(foz)
        val game =
            Game(
                id = "g-mali",
                title = "Heaven",
                exePath = "/tmp/Heaven.exe",
                exeSize = 1024L,
                exeSha256 = "b".repeat(64),
                arch = PeArch.X86,
                prefixId = Game.DEFAULT_PREFIX,
                addedAt = 1L,
            )
        val pendingTurnip =
            ShaderCacheSync.inspectPendingUpload("https://cache.invalid", "sync", runtime(), game, cacheDir)
        val pendingWrapper =
            ShaderCacheSync.inspectPendingUpload(
                "https://cache.invalid",
                "sync",
                runtime(),
                game,
                cacheDir,
                isWrapper = true,
            )
        val pendingPanvk =
            ShaderCacheSync.inspectPendingUpload(
                "https://cache.invalid",
                "sync",
                runtime(),
                game,
                cacheDir,
                isPanvk = true,
            )
        assertEquals("dxvk3-vkd3d3", pendingTurnip.request?.bucket)
        assertEquals("dxvk3-vkd3d3-wrapper", pendingWrapper.request?.bucket)
        assertEquals("dxvk3-vkd3d3-panvk", pendingPanvk.request?.bucket)
    }
}
