package build.amphora.sdk.internal.session

import build.amphora.sdk.engine.InstalledRuntime
import build.amphora.sdk.internal.AmphoraLog
import build.amphora.sdk.internal.engine.VulkanDriverRouter
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException

/**
 * Manages per-game Fossilize pipeline databases under `<cacheDir>/fossilize/`:
 * - `record/`: local GPU-independent `.foz` recordings produced by `libVkLayer_fossilize.so`
 * - `pool/`: optional cross-device or pre-seeded `.foz` databases (`local.foz`, etc.)
 * - `driver.stamp` / `pool.stamp`: track which runtime and pool version have already been replayed
 *
 * Pre-launch replay only runs when:
 * 1. `pool/` has new or updated `.foz` files (cross-device pre-warming), OR
 * 2. the installed runtime changed since `driver.stamp` (driver upgrade re-warming of local recordings).
 *
 * Normal repeat launches on the same runtime skip in 0 ms, and replay errors never block launch.
 */
internal object FossilizeReplayer {
    private const val ROOT_DIR = "fossilize"
    private const val RECORD_DIR = "record"
    private const val POOL_DIR = "pool"
    private const val RECORD_PREFIX = "app_cache"
    private const val DRIVER_STAMP = "driver.stamp"
    private const val POOL_STAMP = "pool.stamp"
    private const val MIN_FOZ_BYTES = 64L
    private const val LINKER64 = "/system/bin/linker64"
    private const val MAX_REPLAY_SECONDS = 120L
    private const val POLL_MS = 200L

    private val PROGRESS_REGEX = Regex("""Overall\s+(\d+)\s*/\s*(\d+)""")

    data class ReplayOutcome(
        val ran: Boolean,
        val replayedFiles: Int = 0,
        val exitCode: Int = 0,
        val completed: Int = 0,
        val total: Int = 0,
        val durationMs: Long = 0L,
        val reason: String = "",
    )

    fun rootDir(cacheDir: File): File = File(cacheDir, ROOT_DIR)

    fun recordDir(cacheDir: File): File = File(rootDir(cacheDir), RECORD_DIR)

    fun poolDir(cacheDir: File): File = File(rootDir(cacheDir), POOL_DIR)

    fun recordPrefix(cacheDir: File): File = File(recordDir(cacheDir), RECORD_PREFIX)

    fun ensureDirs(cacheDir: File) {
        recordDir(cacheDir).mkdirs()
        poolDir(cacheDir).mkdirs()
    }

    /**
     * Existing pool and local recorded `.foz` paths so Fossilize primes its hash set from both
     * the cloud pool and earlier sessions' deltas instead of re-recording identical pipelines.
     */
    fun readOnlyPoolPaths(cacheDir: File): List<String> =
        (validFozFiles(poolDir(cacheDir)) + validFozFiles(recordDir(cacheDir))).map { it.path }

    /**
     * Decides which `.foz` files need replaying before launching [cacheDir] on [runtimeName].
     * Returns an empty list when both the runtime stamp and pool stamp are already current.
     */
    internal fun selectPendingFoz(cacheDir: File, runtimeName: String): List<File> {
        val poolFiles = validFozFiles(poolDir(cacheDir))
        val recordFiles = validFozFiles(recordDir(cacheDir))
        val prevDriver = readStamp(File(rootDir(cacheDir), DRIVER_STAMP))
        val prevPool = readStamp(File(rootDir(cacheDir), POOL_STAMP))
        val currentPoolSig = poolSignature(runtimeName, poolFiles)

        val driverUpgraded = prevDriver != null && prevDriver != runtimeName
        val poolChanged = poolFiles.isNotEmpty() && prevPool != currentPoolSig

        val pending = ArrayList<File>()
        if (poolChanged || (driverUpgraded && poolFiles.isNotEmpty())) {
            pending += poolFiles
        }
        if (driverUpgraded && recordFiles.isNotEmpty()) {
            pending += recordFiles
        }
        return pending.distinctBy { it.canonicalPath }
    }

    /** Updates stamps after a successful (or unnecessary) check so repeat launches skip immediately. */
    internal fun writeStamps(cacheDir: File, runtimeName: String, poolFiles: List<File>) {
        val root = rootDir(cacheDir).apply { mkdirs() }
        File(root, DRIVER_STAMP).writeText(runtimeName)
        if (poolFiles.isNotEmpty()) {
            File(root, POOL_STAMP).writeText(poolSignature(runtimeName, poolFiles))
        }
    }

    /**
     * Runs `fossilize-replay` directly against the runtime's Turnip HAL when needed to warm the
     * per-game Mesa shader cache. Never throws; replay failures are logged and launch proceeds.
     */
    fun prepareIfNeeded(
        runtime: InstalledRuntime,
        cacheDir: File,
        sessionEnv: Map<String, String>,
        onStart: () -> Unit = {},
        isCancelled: () -> Boolean = { false },
        runner: (List<String>, Map<String, String>) -> ReplayOutcome = { cmd, env ->
            execReplayer(cmd, env, isCancelled)
        },
    ): ReplayOutcome {
        val fozInfo = runtime.manifest.fossilize ?: return ReplayOutcome(ran = false, reason = "no fossilize")
        val mesa = runtime.manifest.mesa ?: return ReplayOutcome(ran = false, reason = "no mesa")
        if (sessionEnv["MESA_SHADER_CACHE_DISABLE"] == "true") {
            return ReplayOutcome(ran = false, reason = "shader cache disabled")
        }

        val replayerBin = File(runtime.dir, fozInfo.replayer)
        val halFile = sessionEnv["WINE_ANDROID_VULKAN_HAL"]?.let(::File) ?: File(runtime.dir, mesa.vulkanDriver)
        if (!replayerBin.isFile || !halFile.isFile) {
            return ReplayOutcome(ran = false, reason = "missing binary")
        }

        ensureDirs(cacheDir)
        val driverSuffix = VulkanDriverRouter.cacheDiscriminator(halFile.path)
        val stampKey = driverSuffix?.let { "${runtime.manifest.name}:$it" } ?: runtime.manifest.name
        val poolFiles = validFozFiles(poolDir(cacheDir))
        val pending = selectPendingFoz(cacheDir, stampKey)
        if (pending.isEmpty()) {
            // Seed initial driver stamp on first launch so future runtime upgrades detect the change.
            if (readStamp(File(rootDir(cacheDir), DRIVER_STAMP)) == null) {
                runCatching { writeStamps(cacheDir, stampKey, emptyList()) }
            }
            return ReplayOutcome(ran = false, reason = "up to date")
        }

        onStart()
        val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
        val cmd =
            buildList {
                add(LINKER64)
                add(replayerBin.path)
                add("--progress")
                add("--num-threads")
                add(threads.toString())
                add("--timeout-seconds")
                add("30")
                pending.forEach { add(it.path) }
            }

        val env =
            linkedMapOf<String, String>().apply {
                put("WINE_ANDROID_VULKAN_HAL", halFile.path)
                put("FOSSILIZE_REPLAY_SELF", replayerBin.path)
                put("LD_LIBRARY_PATH", runtime.libraryPath.joinToString(":") { it.path })
                put("MESA_SHADER_CACHE_DIR", sessionEnv["MESA_SHADER_CACHE_DIR"] ?: cacheDir.path)
                // Android Mesa defaults disk cache to disabled unless explicitly enabled.
                put("MESA_SHADER_CACHE_DISABLE", sessionEnv["MESA_SHADER_CACHE_DISABLE"] ?: "false")
                // Inherit whichever Mesa disk cache mode (and wrapper pipeline cache dir) the session uses.
                for (key in MESA_CACHE_ENV_KEYS) {
                    sessionEnv[key]?.let { put(key, it) }
                }
            }

        if (isCancelled()) throw CancellationException("fossilize-replay cancelled")
        val outcome =
            try {
                runner(cmd, env)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AmphoraLog.w("fossilize-replay failed (non-fatal): ${e.message}")
                ReplayOutcome(ran = true, replayedFiles = pending.size, exitCode = -1, reason = e.message.orEmpty())
            }

        if (outcome.exitCode == 0) {
            runCatching { writeStamps(cacheDir, stampKey, poolFiles) }
        }
        AmphoraLog.i(
            "fossilize-replay: files=${pending.size} exit=${outcome.exitCode} " +
                "progress=${outcome.completed}/${outcome.total} ${outcome.durationMs}ms",
        )
        return outcome.copy(replayedFiles = pending.size)
    }

    private fun execReplayer(
        cmd: List<String>,
        env: Map<String, String>,
        isCancelled: () -> Boolean = { false },
    ): ReplayOutcome {
        val t0 = System.currentTimeMillis()
        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        pb.environment().putAll(env)
        val proc = pb.start()
        var completed = 0
        var total = 0
        val readerThread =
            Thread {
                proc.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        PROGRESS_REGEX.find(line)?.let { m ->
                            completed = m.groupValues[1].toIntOrNull() ?: completed
                            total = m.groupValues[2].toIntOrNull() ?: total
                        }
                    }
                }
            }.apply { start() }

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(MAX_REPLAY_SECONDS)
        var finished = false
        try {
            while (true) {
                if (isCancelled() || Thread.currentThread().isInterrupted) {
                    throw CancellationException("fossilize-replay cancelled")
                }
                val remainingNs = deadline - System.nanoTime()
                if (remainingNs <= 0L) break
                val stepMs = minOf(POLL_MS, TimeUnit.NANOSECONDS.toMillis(remainingNs).coerceAtLeast(1L))
                if (proc.waitFor(stepMs, TimeUnit.MILLISECONDS)) {
                    finished = true
                    break
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("fossilize-replay interrupted")
        } finally {
            if (!finished) {
                proc.destroyForcibly()
                runCatching { proc.waitFor(5, TimeUnit.SECONDS) }
            }
            runCatching { readerThread.join(2_000L) }
        }
        val exitCode = if (finished) proc.exitValue() else 124
        return ReplayOutcome(
            ran = true,
            exitCode = exitCode,
            completed = completed,
            total = total,
            durationMs = System.currentTimeMillis() - t0,
            reason = if (finished) "ok" else "timeout",
        )
    }

    private fun validFozFiles(dir: File): List<File> = dir.listFiles()
        .orEmpty()
        .filter { it.isFile && it.name.endsWith(".foz") && it.length() > MIN_FOZ_BYTES }
        .sortedBy { it.name }

    private fun readStamp(file: File): String? =
        if (file.isFile) runCatching { file.readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() } else null

    private fun poolSignature(runtimeName: String, poolFiles: List<File>): String = buildString {
        append(runtimeName)
        for (f in poolFiles) {
            append('|').append(f.name).append(':').append(f.length()).append(':').append(f.lastModified())
        }
    }

    private val MESA_CACHE_ENV_KEYS =
        listOf(
            "MESA_DISK_CACHE_DATABASE",
            "MESA_DISK_CACHE_SINGLE_FILE",
            "MESA_SHADER_CACHE_MAX_SIZE",
            "MESA_SHADER_CACHE_DISABLE",
            "TU_DEBUG",
            "WRAPPER_CACHE_DIR",
        )
}
