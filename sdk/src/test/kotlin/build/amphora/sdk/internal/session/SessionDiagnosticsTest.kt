package build.amphora.sdk.internal.session

import android.os.PowerManager
import build.amphora.sdk.internal.driver.RenderInfo
import build.amphora.sdk.internal.driver.WineDriver
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SessionDiagnosticsTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `findMappedLibrary confirms the selected Vulkan HAL is mapped by a live process`() {
        val proc = temp.newFolder("proc-maps")
        val runtime = temp.newFolder("runtime")
        val panvk = File(runtime, "lib/libvulkan_panfrost.so").apply {
            parentFile!!.mkdirs()
            writeBytes(byteArrayOf(1))
        }
        File(proc, "200").apply { mkdirs() }
        File(proc, "200/maps").writeText(
            "7f000000-7f001000 r-xp 00000000 00:00 0 ${panvk.absolutePath}\n",
        )
        File(proc, "201").apply { mkdirs() }
        File(proc, "201/maps").writeText(
            "7f000000-7f001000 r-xp 00000000 00:00 0 /system/lib64/libvulkan.so\n",
        )

        assertEquals(200, SessionDiagnostics.findMappedLibrary(proc, listOf(201, 200), panvk.path))
        assertNull(
            SessionDiagnostics.findMappedLibrary(
                proc,
                listOf(201),
                panvk.path,
            ),
        )
    }

    @Test
    fun `readCpuCaps reads policy clusters and identifies OEM cap only when cool`() {
        val sysCpu = temp.newFolder("sys-cpu")
        writePolicy(sysCpu, "policy0", scalingKhz = 1_785_600L, infoKhz = 3_532_800L)
        writePolicy(sysCpu, "policy6", scalingKhz = 1_958_400L, infoKhz = 4_320_000L)

        val cap = SessionDiagnostics.readCpuCaps(sysCpu)
        assertNotNull(cap)
        assertEquals(2, cap!!.clusters.size)
        assertEquals("policy6", cap.primeCluster.id)
        assertEquals(45, cap.primePercent)
        assertTrue(cap.isSeverelyCapped)
        assertTrue(SessionDiagnostics.isOemCapped(cap, PowerManager.THERMAL_STATUS_NONE))
        assertTrue(SessionDiagnostics.isOemCapped(cap, PowerManager.THERMAL_STATUS_LIGHT))
        assertFalse(SessionDiagnostics.isOemCapped(cap, PowerManager.THERMAL_STATUS_MODERATE))
        assertFalse(SessionDiagnostics.isOemCapped(cap, PowerManager.THERMAL_STATUS_SEVERE))

        val line = cap.toLogLine("cpu-cap", PowerManager.THERMAL_STATUS_NONE, oemCapped = true)
        assertEquals(
            "cpu-cap: policy0=1785/3532MHz(51%) policy6=1958/4320MHz(45%) " +
                "prime=45% primeKhz=1958400/4320000 oemCapped=true thermal=NONE",
            line,
        )
    }

    @Test
    fun `readCpuCaps falls back to per-cpu cpufreq directories and deduplicates clusters`() {
        val sysCpu = temp.newFolder("sys-cpu-fallback")
        for (i in 0..3) {
            writeCpuFreq(sysCpu, "cpu$i", scalingKhz = 2_000_000L, infoKhz = 2_400_000L, related = "0 1 2 3")
        }
        for (i in 4..7) {
            writeCpuFreq(sysCpu, "cpu$i", scalingKhz = 3_000_000L, infoKhz = 3_200_000L, related = "4 5 6 7")
        }
        val cap = SessionDiagnostics.readCpuCaps(sysCpu)
        assertNotNull(cap)
        assertEquals(listOf("cpu0", "cpu4"), cap!!.clusters.map { it.id })
        assertEquals("cpu4", cap.primeCluster.id)
        assertEquals(94, cap.primePercent)
        assertFalse(cap.isSeverelyCapped)
    }

    @Test
    fun `readSystemMemory parses meminfo fields in MiB`() {
        val proc = temp.newFolder("proc-mem")
        File(proc, "meminfo").writeText(
            """
            MemTotal:       15517668 kB
            MemFree:          129504 kB
            MemAvailable:   10691252 kB
            SwapTotal:      12582908 kB
            SwapFree:       11089712 kB
            """.trimIndent(),
        )
        val mem = SessionDiagnostics.readSystemMemory(proc)
        assertNotNull(mem)
        assertEquals(15153L, mem!!.totalMiB)
        assertEquals(10440L, mem.availableMiB)
        assertEquals(12287L, mem.swapTotalMiB)
        assertEquals(10829L, mem.swapFreeMiB)
        assertEquals(1458L, mem.swapUsedMiB)
    }

    @Test
    fun `readWineProcessesMetrics sums RSS PSS SwapPss IO and prefers game exe as primary`() {
        val proc = temp.newFolder("proc-wine")
        // Host JVM processes and self must be skipped.
        writeProc(
            proc,
            100,
            "build.amphora\u0000",
            "Name:\tbuild.amphora\nState:\tS\nThreads:\t20\nVmRSS:\t204800 kB\n",
        )
        writeProc(
            proc,
            101,
            "build.amphora:wine\u0000",
            "Name:\tbuild.amphora:w\nState:\tS\nThreads:\t30\nVmRSS:\t153600 kB\n",
        )
        // Zombie process must be skipped.
        writeProc(proc, 150, "D:\\old.exe\u0000", "Name:\told.exe\nState:\tZ\nThreads:\t1\nVmRSS:\t102400 kB\n")
        // Wineserver (system wine process).
        writeProc(
            proc = proc,
            pid = 200,
            cmdline = "/system/bin/linker64\u0000/rt/bin/wineserver\u0000",
            status = "Name:\twineserver\nState:\tS\nThreads:\t1\n" +
                "VmRSS:\t20480 kB\nVmHWM:\t24576 kB\nVmSwap:\t1024 kB\n",
            rollup = "Pss:\t16384 kB\nSwapPss:\t512 kB\n",
            io = "read_bytes: 1048576\nwrite_bytes: 2097152\n",
        )
        // Main game process.
        writeProc(
            proc = proc,
            pid = 201,
            cmdline = "D:\\Games\\DSP\\DSPGAME.exe\u0000-windowed\u0000",
            status = "Name:\tDSPGAME.exe\nState:\tR\nThreads:\t64\n" +
                "VmRSS:\t4718592 kB\nVmHWM:\t4800000 kB\nVmSwap:\t4096 kB\n",
            rollup = "Pss:\t4616192 kB\nSwapPss:\t2048 kB\n",
            io = "read_bytes: 524288000\nwrite_bytes: 10485760\n",
        )

        val metrics = SessionDiagnostics.readWineProcessesMetrics("build.amphora", proc, selfPid = 101)
        assertNotNull(metrics)
        assertEquals(2, metrics!!.processCount)
        assertEquals(4628L, metrics.totalRssMiB)
        assertEquals(4524L, metrics.totalPssMiB)
        assertEquals(2L, metrics.totalSwapPssMiB)
        assertEquals(525_336_576L, metrics.totalReadBytes)
        assertEquals(12_582_912L, metrics.totalWriteBytes)
        assertEquals("DSPGAME.exe", metrics.primary?.name)
        assertEquals(201, metrics.primary?.pid)
        assertEquals(64, metrics.primary?.threads)
    }

    @Test
    fun `readTopThreads ranks threads by utime plus stime and handles spaces in comm`() {
        val proc = temp.newFolder("proc-threads")
        writeTaskStat(proc, pid = 201, tid = 201, comm = "DSPGAME.exe", utime = 6000, stime = 1230)
        writeTaskStat(proc, pid = 201, tid = 202, comm = "Loading.Preload", utime = 800, stime = 150)
        writeTaskStat(proc, pid = 201, tid = 203, comm = "Unity Gfx (1)", utime = 500, stime = 110)
        writeTaskStat(proc, pid = 201, tid = 204, comm = "dxvk-shader", utime = 60, stime = 10)
        writeTaskStat(proc, pid = 201, tid = 205, comm = "Loading.AsyncRe", utime = 140, stime = 20)
        writeTaskStat(proc, pid = 201, tid = 206, comm = "idle-thread", utime = 0, stime = 0)
        writeTaskStat(proc, pid = 201, tid = 207, comm = "audio-mix", utime = 30, stime = 5)

        val top5 = SessionDiagnostics.readTopThreads(201, proc, clkTck = 100L, limit = 5)
        assertEquals(5, top5.size)
        assertEquals("DSPGAME.exe", top5[0].name)
        assertEquals(72_300L, top5[0].cpuMs)
        assertEquals("Loading.Preload", top5[1].name)
        assertEquals(9_500L, top5[1].cpuMs)
        assertEquals("Unity_Gfx_(1)", top5[2].name)
        assertEquals(6_100L, top5[2].cpuMs)
        assertEquals("Loading.AsyncRe", top5[3].name)
        assertEquals("dxvk-shader", top5[4].name)
        assertEquals("DSPGAME.exe:72.3s", top5[0].formatCompact())
    }

    @Test
    fun `BootTimeline formats monotonic stage durations`() {
        var clock = 1_000L
        val timeline =
            BootTimeline(
                prep = PrepTimings(prepMs = 420L, prefixMs = 12L, shaderSyncMs = 80L, fossilizeMs = 15L),
                elapsedMs = { clock },
            )
        timeline.markBegin()
        clock += 180L
        timeline.markDriverLoaded()
        clock += 50L
        timeline.markWineStarted()
        clock += 1_420L
        timeline.markDesktop()
        clock += 3_850L
        timeline.markAppWindow()
        clock += 54_200L
        assertTrue(timeline.markFirst3d())
        assertFalse(timeline.markFirst3d())
        clock += 120L
        assertTrue(timeline.markRunning())

        assertEquals(
            "boot-timeline: prep=420ms(prefix=12ms,shaderSync=80ms,fossilize=15ms) " +
                "driver=180ms wineToDesktop=1420ms desktopToWindow=3850ms " +
                "windowToFirst3d=54200ms totalToRunning=59820ms",
            timeline.toLogLine(),
        )
    }

    @Test
    fun `SessionDiagnostics logs caps, memory pressure warnings once, slow boot hotspots, and builds summary`() {
        val sysCpu = temp.newFolder("sys-cpu-live")
        val proc = temp.newFolder("proc-live")
        writePolicy(sysCpu, "policy0", scalingKhz = 1_785_600L, infoKhz = 3_532_800L)
        writePolicy(sysCpu, "policy6", scalingKhz = 1_958_400L, infoKhz = 4_320_000L)
        File(proc, "meminfo").writeText(
            "MemTotal: 16384000 kB\nMemAvailable: 8192000 kB\nSwapTotal: 4096000 kB\nSwapFree: 3072000 kB\n",
        )
        writeProc(
            proc = proc,
            pid = 301,
            cmdline = "D:\\Game.exe\u0000",
            status = "Name:\tGame.exe\nState:\tR\nThreads:\t12\n" +
                "VmRSS:\t2097152 kB\nVmHWM:\t2097152 kB\nVmSwap:\t0 kB\n",
            rollup = "Pss:\t2048000 kB\nSwapPss:\t0 kB\n",
            io = "read_bytes: 104857600\nwrite_bytes: 1048576\n",
        )
        writeTaskStat(proc, pid = 301, tid = 301, comm = "Game.exe", utime = 1200, stime = 300)

        val logged = ArrayList<String>()
        var clock = 0L
        val timeline = BootTimeline(PrepTimings(prepMs = 100L), elapsedMs = { clock }).apply {
            markBegin()
            clock = 8_000L
            markRunning()
        }
        val diag =
            SessionDiagnostics(
                hostPackage = "build.amphora",
                log = logged::add,
                timeline = timeline,
                sysCpuDir = sysCpu,
                procDir = proc,
                selfPid = 10,
                clkTck = 100L,
                readVramMiB = { WineDriver.VramStatsMiB(currentMiB = 1024L, peakMiB = 4280L) },
                readRenderInfo = { RenderInfo(RenderInfo.Api.D3D11, RenderInfo.Layer.Dxvk, DXVK_3_2_0) },
            )

        diag.sampleStart(PowerManager.THERMAL_STATUS_NONE)
        assertTrue(logged.any { it.startsWith("cpu-cap:") && it.contains("oemCapped=true") })
        assertTrue(logged.any { it.startsWith("memory-start:") })

        // Drop available memory to 400 MiB -> triggers low pressure warning once.
        File(proc, "meminfo").writeText(
            "MemTotal: 16384000 kB\nMemAvailable: 409600 kB\nSwapTotal: 4096000 kB\nSwapFree: 2048000 kB\n",
        )
        diag.samplePeriodic(PowerManager.THERMAL_STATUS_NONE)
        diag.samplePeriodic(PowerManager.THERMAL_STATUS_NONE)
        assertEquals(1, logged.count { it.startsWith("memory-pressure: level=low") })

        // Slow boot milestone emits boot-timeline and boot-hot-threads.
        diag.onBootMilestone(PowerManager.THERMAL_STATUS_NONE, hasFirst3d = true)
        assertTrue(logged.any { it.startsWith("boot-timeline:") })
        assertTrue(logged.any { it.startsWith("boot-hot-threads: Game.exe(pid=301,thr=12)") })

        val summary = diag.summaryLines()
        assertTrue(summary.any { it.startsWith("cpu-cap-summary:") && it.contains("oemCapped=true") })
        assertTrue(
            summary.any {
                it.startsWith("memory-summary:") &&
                    it.contains("wineRssPeak=2048MiB") &&
                    it.contains("gpuVramPeak=4280MiB")
            },
        )
        assertTrue(summary.any { it.startsWith("hot-threads: Game.exe(pid=301,thr=12)") })
        // Logged once when first seen, not on every sample; kept in the summary.
        assertEquals(1, logged.count { it == "render: api=DX11 layer=DXVK version=3.2.0" })
        assertTrue("render: api=DX11 layer=DXVK version=3.2.0" in summary)
        // boot-timeline already logged live, so summary should not duplicate it.
        assertFalse(summary.any { it.startsWith("boot-timeline:") })
    }

    @Test
    fun `measureCacheSummary and classifyStorage report warm caches and storage tiers`() {
        val cache = temp.newFolder("game-cache")
        File(cache, "fex-emu/cache.foz").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(2 * 1024 * 1024))
        }
        File(cache, "mesa_shader_cache_db/index").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(1024 * 1024))
        }
        File(cache, "panvk-mesa/index").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(512 * 1024))
        }
        val summary = SessionDiagnostics.measureCacheSummary(cache, File("/storage/emulated/0/Games/DSP"))
        assertEquals(2L * 1024 * 1024, summary.fexBytes)
        assertEquals(1, summary.fexFiles)
        assertEquals(1536L * 1024, summary.mesaBytes)
        assertEquals("shared-fuse", summary.storageType)
        assertEquals(
            "cache-summary: fex=2.0MiB(1) mesa=1.5MiB(2) foz=0.0MiB(0) storage=shared-fuse",
            summary.toLogLine(),
        )
        assertEquals("internal", SessionDiagnostics.classifyStorage(File("/data/user/0/build.amphora/files/games")))
        assertEquals("external", SessionDiagnostics.classifyStorage(File("/storage/ABCD-1234/Games")))
        assertNull(SessionDiagnostics.readSystemMemory(temp.newFolder("empty-proc")))
    }

    private fun writePolicy(sysCpu: File, name: String, scalingKhz: Long, infoKhz: Long) {
        val dir = File(sysCpu, "cpufreq/$name").apply { mkdirs() }
        File(dir, "scaling_max_freq").writeText("$scalingKhz\n")
        File(dir, "cpuinfo_max_freq").writeText("$infoKhz\n")
    }

    private fun writeCpuFreq(sysCpu: File, cpu: String, scalingKhz: Long, infoKhz: Long, related: String) {
        val dir = File(sysCpu, "$cpu/cpufreq").apply { mkdirs() }
        File(dir, "scaling_max_freq").writeText("$scalingKhz\n")
        File(dir, "cpuinfo_max_freq").writeText("$infoKhz\n")
        File(dir, "related_cpus").writeText("$related\n")
    }

    private fun writeProc(
        proc: File,
        pid: Int,
        cmdline: String,
        status: String,
        rollup: String? = null,
        io: String? = null,
    ) {
        val dir = File(proc, pid.toString()).apply { mkdirs() }
        File(dir, "cmdline").writeBytes(cmdline.toByteArray(Charsets.UTF_8))
        File(dir, "status").writeText(status)
        rollup?.let { File(dir, "smaps_rollup").writeText(it) }
        io?.let { File(dir, "io").writeText(it) }
    }

    private fun writeTaskStat(proc: File, pid: Int, tid: Int, comm: String, utime: Long, stime: Long) {
        val dir = File(proc, "$pid/task/$tid").apply { mkdirs() }
        // Fields after "(comm) ": state + 10 fields (indices 0..10), then utime (11), stime (12).
        File(dir, "stat").writeText("$tid ($comm) S 1 1 1 0 -1 0 0 0 0 0 $utime $stime 0 0 20 0\n")
    }

    private companion object {
        /** `VK_MAKE_API_VERSION(0, 3, 2, 0)`, what the pinned DXVK reports. */
        const val DXVK_3_2_0 = (3 shl 22) or (2 shl 12)
    }
}
