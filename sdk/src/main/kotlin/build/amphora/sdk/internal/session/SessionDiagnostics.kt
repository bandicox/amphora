package build.amphora.sdk.internal.session

import android.annotation.SuppressLint
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import build.amphora.sdk.internal.driver.RenderInfo
import build.amphora.sdk.internal.driver.WineDriver
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.serialization.Serializable

/** Pre-launch preparation timings captured by [SessionPreparer] before handing off to `:wine`. */
@Serializable
internal data class PrepTimings(
    val prepMs: Long = 0L,
    val prefixMs: Long = 0L,
    val shaderSyncMs: Long = 0L,
    val fossilizeMs: Long = 0L,
)

internal data class CpuClusterCap(val id: String, val scalingMaxKhz: Long, val cpuinfoMaxKhz: Long) {
    val percent: Int
        get() =
            if (cpuinfoMaxKhz > 0L) {
                ((scalingMaxKhz * 100.0) / cpuinfoMaxKhz).roundToInt().coerceIn(0, 100)
            } else {
                100
            }

    fun formatCompact(): String = "$id=${scalingMaxKhz / 1000L}/${cpuinfoMaxKhz / 1000L}MHz($percent%)"
}

internal data class CpuCapSnapshot(val clusters: List<CpuClusterCap>, val primeCluster: CpuClusterCap) {
    val primePercent: Int get() = primeCluster.percent
    val isSeverelyCapped: Boolean get() = primePercent < CPU_CAP_WARN_PERCENT

    fun toLogLine(prefix: String, thermalStatus: Int, oemCapped: Boolean): String = buildString {
        append(prefix).append(": ")
        append(clusters.joinToString(" ") { it.formatCompact() })
        append(" prime=").append(primePercent).append('%')
        append(" primeKhz=").append(primeCluster.scalingMaxKhz).append('/').append(primeCluster.cpuinfoMaxKhz)
        append(" oemCapped=").append(oemCapped)
        append(" thermal=").append(SessionPerformance.thermalStatusName(thermalStatus))
    }

    companion object {
        const val CPU_CAP_WARN_PERCENT: Int = 65
    }
}

internal data class SystemMemory(
    val totalMiB: Long,
    val availableMiB: Long,
    val swapTotalMiB: Long,
    val swapFreeMiB: Long,
) {
    val swapUsedMiB: Long get() = (swapTotalMiB - swapFreeMiB).coerceAtLeast(0L)
}

internal data class WineProcessSample(
    val pid: Int,
    val name: String,
    val threads: Int,
    val rssMiB: Long,
    val hwmMiB: Long,
    val pssMiB: Long?,
    val swapPssMiB: Long,
    val readBytes: Long,
    val writeBytes: Long,
    val isSystemWine: Boolean,
)

internal data class WineProcessMetrics(
    val processCount: Int,
    val pids: List<Int> = emptyList(),
    val totalRssMiB: Long,
    val totalPssMiB: Long?,
    val totalSwapPssMiB: Long,
    val totalReadBytes: Long,
    val totalWriteBytes: Long,
    val primary: WineProcessSample?,
)

internal data class ThreadCpu(val tid: Int, val name: String, val cpuMs: Long) {
    fun formatCompact(): String = String.format(Locale.US, "%s:%.1fs", name, cpuMs / 1000.0)
}

internal data class CacheSummary(
    val fexBytes: Long,
    val fexFiles: Int,
    val mesaBytes: Long,
    val mesaFiles: Int,
    val fozBytes: Long,
    val fozFiles: Int,
    val storageType: String,
) {
    fun toLogLine(): String = String.format(
        Locale.US,
        "cache-summary: fex=%.1fMiB(%d) mesa=%.1fMiB(%d) foz=%.1fMiB(%d) storage=%s",
        fexBytes / MIB_DOUBLE,
        fexFiles,
        mesaBytes / MIB_DOUBLE,
        mesaFiles,
        fozBytes / MIB_DOUBLE,
        fozFiles,
        storageType,
    )

    private companion object {
        const val MIB_DOUBLE = 1024.0 * 1024.0
    }
}

/**
 * Monotonic launch-to-first-frame milestone recorder for a single session.
 * All timestamps are relative to [elapsedMs] (default [SystemClock.elapsedRealtime]).
 */
internal class BootTimeline(
    private val prep: PrepTimings,
    private val elapsedMs: () -> Long = SystemClock::elapsedRealtime,
) {
    private var beginMs: Long = -1L
    private var driverMs: Long = -1L
    private var wineStartedMs: Long = -1L
    private var desktopMs: Long = -1L
    private var appWindowMs: Long = -1L
    private var first3dMs: Long = -1L
    private var runningMs: Long = -1L

    fun markBegin() {
        if (beginMs < 0L) beginMs = elapsedMs()
    }

    fun markDriverLoaded() {
        if (driverMs < 0L) driverMs = elapsedMs()
    }

    fun markWineStarted() {
        if (wineStartedMs < 0L) wineStartedMs = elapsedMs()
    }

    fun markDesktop() {
        if (desktopMs < 0L) desktopMs = elapsedMs()
    }

    fun markAppWindow() {
        if (appWindowMs < 0L) appWindowMs = elapsedMs()
    }

    /** Returns true the first time a rendered frame is observed. */
    fun markFirst3d(): Boolean {
        if (first3dMs >= 0L) return false
        first3dMs = elapsedMs()
        return true
    }

    /** Returns true the first time the session transitions to [Stage.Running]. */
    fun markRunning(): Boolean {
        if (runningMs >= 0L) return false
        runningMs = elapsedMs()
        return true
    }

    val bootDurationMs: Long
        get() {
            val end = runningMs.takeIf { it >= 0L } ?: first3dMs.takeIf { it >= 0L } ?: return 0L
            val start = beginMs.takeIf { it >= 0L } ?: return 0L
            return (end - start).coerceAtLeast(0L)
        }

    fun toLogLine(): String = buildString {
        append("boot-timeline:")
        append(" prep=").append(prep.prepMs).append("ms")
        append("(prefix=").append(prep.prefixMs).append("ms")
        append(",shaderSync=").append(prep.shaderSyncMs).append("ms")
        append(",fossilize=").append(prep.fossilizeMs).append("ms)")
        delta(beginMs, driverMs)?.let { append(" driver=").append(it).append("ms") }
        delta(wineStartedMs, desktopMs)?.let { append(" wineToDesktop=").append(it).append("ms") }
        delta(desktopMs, appWindowMs)?.let { append(" desktopToWindow=").append(it).append("ms") }
        val pre3d = appWindowMs.takeIf { it >= 0L } ?: desktopMs
        delta(pre3d, first3dMs)?.let { append(" windowToFirst3d=").append(it).append("ms") }
        delta(beginMs, runningMs)?.let { append(" totalToRunning=").append(it).append("ms") }
    }

    private fun delta(start: Long, end: Long): Long? =
        if (start >= 0L && end >= 0L) (end - start).coerceAtLeast(0L) else null
}

/**
 * Zero-root, app-sandbox runtime diagnostics sampler for a `:wine` session:
 * - Samples per-cluster CPU frequency caps (`/sys/devices/system/cpu/cpufreq/policy*`) and
 *   distinguishes cool OEM policy caps (`thermal <= LIGHT && prime < 65%`) from thermal throttling.
 * - Tracks system `/proc/meminfo` and Wine/game child RSS/PSS/SwapPss/IO peaks and logs low-memory
 *   warnings before LMKD terminates the session.
 * - Captures Top-5 CPU-hot threads (`/proc/<pid>/task/<tid>/stat`) on boot completion and continuously
 *   for the end-of-session summary stored in [SessionRecord.diagnostics].
 *
 * All `/proc` and `/sys` I/O runs off the main thread (`Dispatchers.IO`); [summaryLines] returns
 * an immutable `@Volatile` snapshot safe to read from any thread without locking.
 */
internal class SessionDiagnostics(
    private val hostPackage: String,
    private val log: (String) -> Unit,
    val timeline: BootTimeline,
    private val sysCpuDir: File = File("/sys/devices/system/cpu"),
    private val procDir: File = File("/proc"),
    private val selfPid: Int = safeMyPid(),
    private val clkTck: Long = safeClkTck(),
    private val readVramMiB: () -> WineDriver.VramStatsMiB? = { null },
    private val readRenderInfo: () -> RenderInfo? = { null },
    /** Exact PanVK HAL selected for this session; null for every other backend. */
    private val expectedPanvkPath: String? = null,
) {
    private var lastLoggedPrimePercent: Int = -1
    private var lowestCap: CpuCapSnapshot? = null
    private var lowestCapThermal: Int = PowerManager.THERMAL_STATUS_NONE
    private var lowestOemCap: CpuCapSnapshot? = null
    private var lowestOemCapThermal: Int = PowerManager.THERMAL_STATUS_NONE
    private var oemCappedSamples: Int = 0
    private var periodicSamples: Int = 0

    private var sysMemTotalMiB: Long = 0L
    private var minSysAvailMiB: Long = Long.MAX_VALUE
    private var peakSysSwapUsedMiB: Long = 0L
    private var peakWineRssMiB: Long = 0L
    private var peakWinePssMiB: Long = 0L
    private var hasPssSample: Boolean = false
    private var peakWineSwapPssMiB: Long = 0L
    private var peakGpuVramMiB: Long = 0L
    private var lastRender: RenderInfo? = null
    private var peakReadBytes: Long = 0L
    private var peakWriteBytes: Long = 0L
    private var lastPrimaryName: String? = null
    private var lastPrimaryPid: Int = 0
    private var lastPrimaryThreads: Int = 0
    private var lastTopThreads: List<ThreadCpu> = emptyList()
    private var peakTopThreads: List<ThreadCpu> = emptyList()
    private var peakTopThreadsLabel: String? = null
    private var peakTopThreadsSumMs: Long = 0L
    private var panvkLoadObserved: Boolean = false

    private var warnedMem512: Boolean = false
    private var warnedMem256: Boolean = false
    private var bootTimelineLogged: Boolean = false
    private var bootTimelineLoggedWith3d: Boolean = false
    private var bootHotThreadsLogged: Boolean = false

    @Volatile
    private var cachedSummary: List<String> = emptyList()

    /** Immutable end-of-session summary lines mirrored into [SessionRecord.diagnostics]. */
    fun summaryLines(): List<String> = cachedSummary

    /** Fast JNI-only VRAM peak and render API refresh (safe to invoke before writing a session record). */
    @Synchronized
    fun refreshGpu() {
        var changed = sampleRender()
        readVramMiB()?.let { vram ->
            val nextPeak = maxOf(peakGpuVramMiB, vram.currentMiB, vram.peakMiB)
            if (nextPeak != peakGpuVramMiB) {
                peakGpuVramMiB = nextPeak
                changed = true
            }
        }
        if (changed) rebuildSummary()
    }

    /** Initial baseline sample when `:wine` starts (call on IO dispatcher). */
    @Synchronized
    fun sampleStart(thermalStatus: Int) {
        expectedPanvkPath?.let { path ->
            log("vulkan-driver-selected: backend=panvk library=${File(path).name}")
        }
        val cap = readCpuCaps(sysCpuDir)
        if (cap != null) {
            val oemCapped = isOemCapped(cap, thermalStatus)
            lastLoggedPrimePercent = cap.primePercent
            recordCap(cap, thermalStatus, countAsSteadySample = false)
            log(cap.toLogLine("cpu-cap", thermalStatus, oemCapped))
        }
        val sysMem = readSystemMemory(procDir)
        if (sysMem != null) {
            sysMemTotalMiB = sysMem.totalMiB
            minSysAvailMiB = minOf(minSysAvailMiB, sysMem.availableMiB)
            peakSysSwapUsedMiB = maxOf(peakSysSwapUsedMiB, sysMem.swapUsedMiB)
            log(
                "memory-start: sysAvail=${sysMem.availableMiB}/${sysMem.totalMiB}MiB " +
                    "swapUsed=${sysMem.swapUsedMiB}/${sysMem.swapTotalMiB}MiB",
            )
        }
        rebuildSummary()
    }

    /** Periodic low-frequency sample (~10s during boot and gameplay; call on IO dispatcher). */
    @Synchronized
    fun samplePeriodic(thermalStatus: Int) {
        periodicSamples++
        val cap = readCpuCaps(sysCpuDir)
        if (cap != null) {
            val oemCapped = isOemCapped(cap, thermalStatus)
            val prev = lastLoggedPrimePercent
            val crossedThreshold =
                (prev in 0 until CpuCapSnapshot.CPU_CAP_WARN_PERCENT) != cap.isSeverelyCapped
            if (prev < 0 || crossedThreshold || abs(cap.primePercent - prev) >= CPU_CAP_LOG_DELTA_PERCENT) {
                lastLoggedPrimePercent = cap.primePercent
                log(cap.toLogLine("cpu-cap", thermalStatus, oemCapped))
            }
            recordCap(cap, thermalStatus, countAsSteadySample = true)
        }

        val sysMem = readSystemMemory(procDir)
        if (sysMem != null) {
            sysMemTotalMiB = sysMem.totalMiB
            if (sysMem.availableMiB < minSysAvailMiB) minSysAvailMiB = sysMem.availableMiB
            if (sysMem.swapUsedMiB > peakSysSwapUsedMiB) peakSysSwapUsedMiB = sysMem.swapUsedMiB
            checkMemoryPressure(sysMem)
        }

        val procMetrics = readWineProcessesMetrics(hostPackage, procDir, selfPid)
        if (procMetrics != null) {
            if (procMetrics.totalRssMiB > peakWineRssMiB) peakWineRssMiB = procMetrics.totalRssMiB
            procMetrics.totalPssMiB?.let { pss ->
                hasPssSample = true
                if (pss > peakWinePssMiB) peakWinePssMiB = pss
            }
            if (procMetrics.totalSwapPssMiB > peakWineSwapPssMiB) peakWineSwapPssMiB = procMetrics.totalSwapPssMiB
            if (procMetrics.totalReadBytes > peakReadBytes) peakReadBytes = procMetrics.totalReadBytes
            if (procMetrics.totalWriteBytes > peakWriteBytes) peakWriteBytes = procMetrics.totalWriteBytes

            if (!panvkLoadObserved && expectedPanvkPath != null) {
                val loadedPid = findMappedLibrary(procDir, procMetrics.pids, expectedPanvkPath)
                if (loadedPid != null) {
                    panvkLoadObserved = true
                    log(
                        "vulkan-driver-load: backend=panvk status=loaded " +
                            "pid=$loadedPid library=${File(expectedPanvkPath).name}",
                    )
                }
            }

            val primary = procMetrics.primary
            if (primary != null) {
                lastPrimaryName = primary.name
                lastPrimaryPid = primary.pid
                lastPrimaryThreads = primary.threads
                val threads = readTopThreads(primary.pid, procDir, clkTck, TOP_THREADS_LIMIT)
                if (threads.isNotEmpty()) {
                    lastTopThreads = threads
                    val sumMs = threads.sumOf { it.cpuMs }
                    if (sumMs >= peakTopThreadsSumMs) {
                        peakTopThreadsSumMs = sumMs
                        peakTopThreads = threads
                        peakTopThreadsLabel = "${primary.name}(pid=${primary.pid},thr=${primary.threads})"
                    }
                }
            }
        }
        readVramMiB()?.let { vram ->
            peakGpuVramMiB = maxOf(peakGpuVramMiB, vram.currentMiB, vram.peakMiB)
        }
        sampleRender()
        rebuildSummary()
    }

    /** Logs the graphics API and translation layer of the swapchain that presented last, when it changes. */
    private fun sampleRender(): Boolean {
        val render = readRenderInfo() ?: return false
        if (render == lastRender) return false
        lastRender = render
        log(render.toLogLine())
        return true
    }

    /** Logs [BootTimeline] once running (and updates once if the first 3D frame arrives later). */
    @Synchronized
    fun onBootMilestone(thermalStatus: Int, hasFirst3d: Boolean) {
        // The first 3D frame names what drew it; later changes come with the periodic samples.
        if (hasFirst3d) sampleRender()
        if (!bootTimelineLogged) {
            bootTimelineLogged = true
            bootTimelineLoggedWith3d = hasFirst3d
            log(timeline.toLogLine())
        } else if (hasFirst3d && !bootTimelineLoggedWith3d) {
            bootTimelineLoggedWith3d = true
            log(timeline.toLogLine())
        }
        if (!bootHotThreadsLogged && timeline.bootDurationMs >= SLOW_BOOT_THREADS_MS) {
            bootHotThreadsLogged = true
            samplePeriodic(thermalStatus)
            val label =
                lastPrimaryName?.let { "$it(pid=$lastPrimaryPid,thr=$lastPrimaryThreads)" }
                    ?: peakTopThreadsLabel
            val threads = lastTopThreads.ifEmpty { peakTopThreads }
            if (label != null && threads.isNotEmpty()) {
                log("boot-hot-threads: $label top5=[${threads.joinToString(", ") { it.formatCompact() }}]")
            }
        } else {
            rebuildSummary()
        }
    }

    private fun recordCap(cap: CpuCapSnapshot, thermalStatus: Int, countAsSteadySample: Boolean) {
        val currentLowest = lowestCap
        if (currentLowest == null || cap.primePercent < currentLowest.primePercent) {
            lowestCap = cap
            lowestCapThermal = thermalStatus
        }
        if (isOemCapped(cap, thermalStatus)) {
            if (countAsSteadySample) oemCappedSamples++
            val currentOem = lowestOemCap
            if (currentOem == null || cap.primePercent < currentOem.primePercent) {
                lowestOemCap = cap
                lowestOemCapThermal = thermalStatus
            }
        }
    }

    private fun checkMemoryPressure(sysMem: SystemMemory) {
        when {
            sysMem.availableMiB <= MEM_CRIT_MIB && !warnedMem256 -> {
                warnedMem256 = true
                warnedMem512 = true
                log(
                    "memory-pressure: level=critical sysAvail=${sysMem.availableMiB}MiB " +
                        "wineRssPeak=${peakWineRssMiB}MiB swapUsed=${sysMem.swapUsedMiB}MiB",
                )
            }
            sysMem.availableMiB <= MEM_WARN_MIB && !warnedMem512 -> {
                warnedMem512 = true
                log(
                    "memory-pressure: level=low sysAvail=${sysMem.availableMiB}MiB " +
                        "wineRssPeak=${peakWineRssMiB}MiB swapUsed=${sysMem.swapUsedMiB}MiB",
                )
            }
        }
    }

    private fun rebuildSummary() {
        val lines = ArrayList<String>(4)
        if (!bootTimelineLogged) {
            lines += timeline.toLogLine()
        }
        lastRender?.let { lines += it.toLogLine() }
        // Only assert oemCapped=true when observed on a steady mid-session sample (or when no
        // periodic sample ran yet but the initial cap was already cool and severely capped).
        val sustainedOem =
            oemCappedSamples > 0 || (periodicSamples == 0 && lowestOemCap != null)
        val summaryCap = if (sustainedOem) lowestOemCap ?: lowestCap else lowestCap
        val summaryThermal = if (sustainedOem && lowestOemCap != null) lowestOemCapThermal else lowestCapThermal
        if (summaryCap != null) {
            lines += summaryCap.toLogLine("cpu-cap-summary", summaryThermal, oemCapped = sustainedOem)
        }
        if (peakWineRssMiB > 0L || peakGpuVramMiB > 0L || minSysAvailMiB < Long.MAX_VALUE) {
            lines += buildString {
                append("memory-summary:")
                if (peakWineRssMiB > 0L) append(" wineRssPeak=").append(peakWineRssMiB).append("MiB")
                if (hasPssSample) append(" winePssPeak=").append(peakWinePssMiB).append("MiB")
                if (peakWineSwapPssMiB > 0L) append(" wineSwapPeak=").append(peakWineSwapPssMiB).append("MiB")
                if (peakGpuVramMiB > 0L) append(" gpuVramPeak=").append(peakGpuVramMiB).append("MiB")
                if (minSysAvailMiB < Long.MAX_VALUE) {
                    append(" sysAvailMin=").append(minSysAvailMiB)
                    if (sysMemTotalMiB > 0L) append('/').append(sysMemTotalMiB)
                    append("MiB")
                }
                if (peakSysSwapUsedMiB > 0L) append(" sysSwapPeak=").append(peakSysSwapUsedMiB).append("MiB")
                if (peakReadBytes > 0L || peakWriteBytes > 0L) {
                    append(
                        String.format(
                            Locale.US,
                            " ioRead=%.1fMiB ioWrite=%.1fMiB",
                            peakReadBytes / (1024.0 * 1024.0),
                            peakWriteBytes / (1024.0 * 1024.0),
                        ),
                    )
                }
                lastPrimaryName?.let { append(" mainProc=").append(it) }
            }
        }
        val threadsLabel = peakTopThreadsLabel
        if (threadsLabel != null && peakTopThreads.isNotEmpty()) {
            lines += "hot-threads: $threadsLabel top5=[${peakTopThreads.joinToString(", ") { it.formatCompact() }}]"
        }
        cachedSummary = lines
    }

    companion object {
        private const val CPU_CAP_LOG_DELTA_PERCENT = 10
        private const val MEM_WARN_MIB = 512L
        private const val MEM_CRIT_MIB = 256L
        private const val SLOW_BOOT_THREADS_MS = 5_000L
        private const val TOP_THREADS_LIMIT = 5
        private const val MAX_SCAN_FILES = 512

        private val SYSTEM_WINE_NAMES = setOf(
            "wineserver",
            "explorer.exe",
            "services.exe",
            "winedevice.exe",
            "plugplay.exe",
            "rpcss.exe",
            "svchost.exe",
            "conhost.exe",
            "tabtip.exe",
            "start.exe",
            "winemenubuilder",
        )

        internal fun isOemCapped(cap: CpuCapSnapshot, thermalStatus: Int): Boolean =
            cap.isSeverelyCapped && thermalStatus <= PowerManager.THERMAL_STATUS_LIGHT

        /**
         * Reads per-cluster CPU frequency caps from `/sys/devices/system/cpu/cpufreq/policy<N>`
         * (falling back to `/sys/devices/system/cpu/cpu<N>/cpufreq`). Pure file I/O, zero root.
         */
        internal fun readCpuCaps(sysCpuDir: File = File("/sys/devices/system/cpu")): CpuCapSnapshot? {
            val clusters = readPolicyClusters(File(sysCpuDir, "cpufreq"))
                .ifEmpty { readPerCpuClusters(sysCpuDir) }
            if (clusters.isEmpty()) return null
            val prime =
                clusters.maxWithOrNull(
                    compareBy<CpuClusterCap> { it.cpuinfoMaxKhz }.thenBy { numericSuffix(it.id) },
                ) ?: return null
            return CpuCapSnapshot(clusters = clusters, primeCluster = prime)
        }

        private fun readPolicyClusters(cpufreqDir: File): List<CpuClusterCap> {
            val policies =
                cpufreqDir.listFiles { f -> f.isDirectory && f.name.startsWith("policy") }
                    ?.sortedBy { numericSuffix(it.name) }
                    ?: return emptyList()
            val out = ArrayList<CpuClusterCap>(policies.size)
            for (policy in policies) {
                val scaling = readLongFile(File(policy, "scaling_max_freq")) ?: continue
                val info = readLongFile(File(policy, "cpuinfo_max_freq")) ?: continue
                if (scaling > 0L && info > 0L) {
                    out += CpuClusterCap(policy.name, scaling, info)
                }
            }
            return out
        }

        private fun readPerCpuClusters(sysCpuDir: File): List<CpuClusterCap> {
            val cpus =
                sysCpuDir.listFiles { f ->
                    val suffix = if (f.name.startsWith("cpu")) f.name.drop(3) else ""
                    f.isDirectory && suffix.isNotEmpty() && suffix.all(Char::isDigit)
                }?.sortedBy { numericSuffix(it.name) }
                    ?: return emptyList()
            val seenRelated = HashSet<String>()
            val out = ArrayList<CpuClusterCap>()
            for (cpu in cpus) {
                val cf = File(cpu, "cpufreq")
                val scaling = readLongFile(File(cf, "scaling_max_freq")) ?: continue
                val info = readLongFile(File(cf, "cpuinfo_max_freq")) ?: continue
                if (scaling <= 0L || info <= 0L) continue
                val key = readSmallText(File(cf, "related_cpus"))?.trim()?.takeIf { it.isNotEmpty() }
                    ?: "max:$info"
                if (seenRelated.add(key)) {
                    out += CpuClusterCap(cpu.name, scaling, info)
                }
            }
            return out
        }

        /** Parses `/proc/meminfo` (`MemTotal`, `MemAvailable`, `SwapTotal`, `SwapFree`) in MiB. */
        internal fun readSystemMemory(procDir: File = File("/proc")): SystemMemory? {
            val text = readSmallText(File(procDir, "meminfo")) ?: return null
            var totalKb = -1L
            var availKb = -1L
            var freeKb = -1L
            var swapTotalKb = 0L
            var swapFreeKb = 0L
            for (line in text.lineSequence()) {
                when {
                    line.startsWith("MemTotal:") -> totalKb = parseKbValue(line) ?: totalKb
                    line.startsWith("MemAvailable:") -> availKb = parseKbValue(line) ?: availKb
                    line.startsWith("MemFree:") -> freeKb = parseKbValue(line) ?: freeKb
                    line.startsWith("SwapTotal:") -> swapTotalKb = parseKbValue(line) ?: swapTotalKb
                    line.startsWith("SwapFree:") -> swapFreeKb = parseKbValue(line) ?: swapFreeKb
                }
            }
            if (totalKb <= 0L) return null
            val effectiveAvailKb = if (availKb >= 0L) availKb else freeKb.coerceAtLeast(0L)
            return SystemMemory(
                totalMiB = totalKb / 1024L,
                availableMiB = effectiveAvailKb / 1024L,
                swapTotalMiB = swapTotalKb / 1024L,
                swapFreeMiB = swapFreeKb / 1024L,
            )
        }

        /**
         * Aggregates RSS/PSS/SwapPss/IO across all live Wine/game processes visible under our UID,
         * excluding the Android host processes (`hostPackage` and `hostPackage:*`) and [selfPid].
         */
        internal fun readWineProcessesMetrics(
            hostPackage: String,
            procDir: File = File("/proc"),
            selfPid: Int = safeMyPid(),
        ): WineProcessMetrics? {
            val entries = procDir.listFiles { f -> f.isDirectory && f.name.all(Char::isDigit) } ?: return null
            val colonPrefix = "$hostPackage:"
            val samples = ArrayList<WineProcessSample>()
            for (dir in entries) {
                val pid = dir.name.toIntOrNull() ?: continue
                if (pid <= 1 || pid == selfPid) continue
                val cmdline = readBytesOrNull(File(dir, "cmdline")) ?: continue
                if (cmdline.isEmpty()) continue
                val arg0End = cmdline.indexOf(0.toByte()).let { if (it < 0) cmdline.size else it }
                val arg0 = String(cmdline, 0, arg0End, Charsets.UTF_8).trim()
                if (arg0.isEmpty() || arg0 == hostPackage || arg0.startsWith(colonPrefix)) continue

                val statusText = readSmallText(File(dir, "status")) ?: continue
                val status = parseStatus(statusText)
                if (status.state == 'Z') continue
                val rollup = readSmallText(File(dir, "smaps_rollup"))?.let(::parseSmapsRollup)
                val io = readSmallText(File(dir, "io"))?.let(::parseProcIo)

                val displayName = resolveProcessName(status.name, arg0, cmdline)
                val lowerName = displayName.lowercase(Locale.ROOT)
                val isSysWine = lowerName in SYSTEM_WINE_NAMES || lowerName.startsWith("winedevice")
                val swapKb = rollup?.swapPssKb ?: status.vmSwapKb
                samples += WineProcessSample(
                    pid = pid,
                    name = displayName,
                    threads = status.threads,
                    rssMiB = status.vmRssKb / 1024L,
                    hwmMiB = status.vmHwmKb / 1024L,
                    pssMiB = rollup?.pssKb?.let { it / 1024L },
                    swapPssMiB = swapKb / 1024L,
                    readBytes = io?.readBytes ?: 0L,
                    writeBytes = io?.writeBytes ?: 0L,
                    isSystemWine = isSysWine,
                )
            }
            if (samples.isEmpty()) return null
            val hasPss = samples.any { it.pssMiB != null }
            val primary =
                samples.filterNot { it.isSystemWine }.maxByOrNull { it.rssMiB }
                    ?: samples.maxByOrNull { it.rssMiB }
            return WineProcessMetrics(
                processCount = samples.size,
                pids = samples.map { it.pid },
                totalRssMiB = samples.sumOf { it.rssMiB },
                totalPssMiB = if (hasPss) samples.sumOf { it.pssMiB ?: it.rssMiB } else null,
                totalSwapPssMiB = samples.sumOf { it.swapPssMiB },
                totalReadBytes = samples.sumOf { it.readBytes },
                totalWriteBytes = samples.sumOf { it.writeBytes },
                primary = primary,
            )
        }

        /**
         * Returns the first PID whose /proc/<pid>/maps contains [expectedPath].
         * This proves the loader mapped the selected driver into a live Wine/game process;
         * a manifest entry or selected HAL path alone does not.
         */
        internal fun findMappedLibrary(procDir: File, pids: List<Int>, expectedPath: String): Int? {
            val expected = runCatching { File(expectedPath).canonicalPath }
                .getOrDefault(File(expectedPath).absolutePath)
            for (pid in pids) {
                if (pid <= 1) continue
                val maps = readSmallText(File(File(procDir, pid.toString()), "maps")) ?: continue
                val mapped = maps.lineSequence().any { line ->
                    val path = line.trim().substringAfterLast(' ').removeSuffix(" (deleted)")
                    val canonical = runCatching { File(path).canonicalPath }.getOrDefault(path)
                    path == expectedPath || canonical == expected
                }
                if (mapped) return pid
            }
            return null
        }

        /** Reads Top-[limit] threads by cumulative CPU time (`utime + stime`) from `/proc/<pid>/task/<tid>/stat`. */
        internal fun readTopThreads(
            pid: Int,
            procDir: File = File("/proc"),
            clkTck: Long = safeClkTck(),
            limit: Int = TOP_THREADS_LIMIT,
        ): List<ThreadCpu> {
            val taskDir = File(File(procDir, pid.toString()), "task")
            val tids = taskDir.listFiles { f -> f.isDirectory && f.name.all(Char::isDigit) } ?: return emptyList()
            val ticksPerSec = clkTck.coerceAtLeast(1L)
            val result = ArrayList<ThreadCpu>(tids.size)
            for (tidDir in tids) {
                val tid = tidDir.name.toIntOrNull() ?: continue
                val statText = readSmallText(File(tidDir, "stat")) ?: continue
                val parsed = parseTaskStat(statText) ?: continue
                val totalTicks = parsed.utime + parsed.stime
                if (totalTicks <= 0L) continue
                val cpuMs = (totalTicks * 1000L) / ticksPerSec
                if (cpuMs > 0L) {
                    result += ThreadCpu(tid = tid, name = parsed.comm, cpuMs = cpuMs)
                }
            }
            result.sortWith(compareByDescending<ThreadCpu> { it.cpuMs }.thenBy { it.tid })
            return if (result.size > limit) result.subList(0, limit) else result
        }

        /** Summarizes warm/cold cache footprint and whether the game runs on shared FUSE storage. */
        internal fun measureCacheSummary(cacheDir: File, gameDir: File?): CacheSummary {
            val (fexBytes, fexFiles) = dirSizeBounded(File(cacheDir, "fex-emu"))
            val (mesaMainBytes, mesaMainFiles) = dirSizeBounded(File(cacheDir, "mesa_shader_cache_db"))
            val (mesaWrapBytes, mesaWrapFiles) = dirSizeBounded(File(cacheDir, "wrapper-mesa"))
            val (mesaPanvkBytes, mesaPanvkFiles) = dirSizeBounded(File(cacheDir, "panvk-mesa"))
            val (fozBytes, fozFiles) = dirSizeBounded(File(cacheDir, "fossilize"))
            return CacheSummary(
                fexBytes = fexBytes,
                fexFiles = fexFiles,
                mesaBytes = mesaMainBytes + mesaWrapBytes + mesaPanvkBytes,
                mesaFiles = mesaMainFiles + mesaWrapFiles + mesaPanvkFiles,
                fozBytes = fozBytes,
                fozFiles = fozFiles,
                storageType = classifyStorage(gameDir),
            )
        }

        @SuppressLint("SdCardPath")
        internal fun classifyStorage(dir: File?): String {
            val path = dir?.path ?: return "none"
            return when {
                path.startsWith("/storage/emulated/") || path.startsWith("/sdcard/") -> "shared-fuse"
                path.startsWith("/storage/") || path.startsWith("/mnt/") -> "external"
                path.startsWith("/data/") -> "internal"
                else -> "other"
            }
        }

        private data class ParsedStatus(
            val name: String,
            val state: Char,
            val threads: Int,
            val vmRssKb: Long,
            val vmHwmKb: Long,
            val vmSwapKb: Long,
        )

        private data class ParsedRollup(val pssKb: Long?, val swapPssKb: Long?)

        private data class ParsedIo(val readBytes: Long, val writeBytes: Long)

        private data class ParsedTaskStat(val comm: String, val utime: Long, val stime: Long)

        private fun parseStatus(text: String): ParsedStatus {
            var name = ""
            var state = '?'
            var threads = 1
            var vmRssKb = 0L
            var vmHwmKb = 0L
            var vmSwapKb = 0L
            for (line in text.lineSequence()) {
                when {
                    line.startsWith("Name:") -> name = line.substringAfter(':').trim()
                    line.startsWith("State:") -> state = line.substringAfter(':').trim().firstOrNull() ?: '?'
                    line.startsWith("Threads:") -> threads = line.substringAfter(':').trim().toIntOrNull() ?: 1
                    line.startsWith("VmRSS:") -> vmRssKb = parseKbValue(line) ?: vmRssKb
                    line.startsWith("VmHWM:") -> vmHwmKb = parseKbValue(line) ?: vmHwmKb
                    line.startsWith("VmSwap:") -> vmSwapKb = parseKbValue(line) ?: vmSwapKb
                }
            }
            return ParsedStatus(name, state, threads, vmRssKb, vmHwmKb, vmSwapKb)
        }

        private fun parseSmapsRollup(text: String): ParsedRollup {
            var pssKb: Long? = null
            var swapPssKb: Long? = null
            for (line in text.lineSequence()) {
                when {
                    line.startsWith("Pss:") -> pssKb = parseKbValue(line)
                    line.startsWith("SwapPss:") -> swapPssKb = parseKbValue(line)
                }
            }
            return ParsedRollup(pssKb, swapPssKb)
        }

        private fun parseProcIo(text: String): ParsedIo {
            var readBytes = 0L
            var writeBytes = 0L
            for (line in text.lineSequence()) {
                when {
                    line.startsWith("read_bytes:") ->
                        readBytes = line.substringAfter(':').trim().toLongOrNull() ?: readBytes
                    line.startsWith("write_bytes:") ->
                        writeBytes = line.substringAfter(':').trim().toLongOrNull() ?: writeBytes
                }
            }
            return ParsedIo(readBytes, writeBytes)
        }

        private fun parseTaskStat(text: String): ParsedTaskStat? {
            val open = text.indexOf('(')
            val close = text.lastIndexOf(')')
            if (open < 0 || close <= open + 1 || close + 2 >= text.length) return null
            val comm = text.substring(open + 1, close).replace(Regex("""[\s,\[\]]+"""), "_")
            val fields = text.substring(close + 1).trimStart().split(' ').filter { it.isNotEmpty() }
            // After "(comm) ": field 0 is state (field 3 overall), 11 is utime (14), 12 is stime (15).
            if (fields.size <= 12) return null
            val utime = fields[11].toLongOrNull() ?: return null
            val stime = fields[12].toLongOrNull() ?: return null
            return ParsedTaskStat(comm, utime, stime)
        }

        private fun resolveProcessName(statusName: String, arg0: String, cmdline: ByteArray): String {
            if (statusName == "wineserver") return "wineserver"
            if (arg0.endsWith(".exe", ignoreCase = true)) {
                return arg0.substringAfterLast('\\').substringAfterLast('/')
            }
            val args = cmdline.decodeToString().split('\u0000').filter { it.isNotEmpty() }
            val exeArg = args.firstOrNull { it.endsWith(".exe", ignoreCase = true) }
            if (exeArg != null) {
                return exeArg.substringAfterLast('\\').substringAfterLast('/')
            }
            if (statusName.isNotEmpty() && statusName != "linker64" && statusName != "wine") {
                return statusName
            }
            return statusName.ifEmpty { arg0.substringAfterLast('/') }
        }

        private fun parseKbValue(line: String): Long? {
            val after = line.substringAfter(':', "").trim()
            if (after.isEmpty()) return null
            val num = after.takeWhile { it.isDigit() }
            return num.toLongOrNull()
        }

        private fun numericSuffix(name: String): Int = name.takeLastWhile(Char::isDigit).toIntOrNull() ?: Int.MAX_VALUE

        private fun dirSizeBounded(root: File): Pair<Long, Int> {
            if (!root.isDirectory) return 0L to 0
            var bytes = 0L
            var count = 0
            val stack = ArrayDeque<File>()
            stack.add(root)
            var visited = 0
            while (stack.isNotEmpty() && visited < MAX_SCAN_FILES) {
                val cur = stack.removeFirst()
                val children = cur.listFiles() ?: continue
                for (child in children) {
                    if (++visited > MAX_SCAN_FILES) break
                    if (child.isFile) {
                        bytes += child.length()
                        count++
                    } else if (child.isDirectory) {
                        stack.add(child)
                    }
                }
            }
            return bytes to count
        }

        private fun readLongFile(file: File): Long? = readSmallText(file)?.trim()?.toLongOrNull()

        private fun readSmallText(file: File): String? = try {
            file.readText()
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }

        private fun readBytesOrNull(file: File): ByteArray? = try {
            file.readBytes()
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }

        private fun safeMyPid(): Int = runCatching { Process.myPid() }.getOrDefault(-1)

        private fun safeClkTck(): Long =
            runCatching { Os.sysconf(OsConstants._SC_CLK_TCK) }.getOrDefault(100L).takeIf { it > 0L } ?: 100L
    }
}
