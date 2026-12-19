package build.amphora.sdk.internal.engine

import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import build.amphora.core.ArchiveDigest
import build.amphora.core.CancelToken
import build.amphora.core.ExtractLimits
import build.amphora.core.ExtractObserver
import build.amphora.core.ExtractPhase
import build.amphora.core.ExtractProgress
import build.amphora.core.extractArchive
import build.amphora.sdk.internal.io.deleteTree
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * On-device verification benchmark for `amphora-core`'s archive extractor on a real runtime archive.
 * Skipped unless the archive and pinned metadata are passed via instrumentation args.
 */
class CoreArchiveBenchmark {
    private val args = InstrumentationRegistry.getArguments()
    private val files = InstrumentationRegistry.getInstrumentation().targetContext.filesDir

    @Test
    fun rustExtractsRealRuntimeArchive() {
        val archive = File(files, "runtime.tar.xz")
        val sha256 = args.getString("sha256")
        assumeTrue("no archive given", archive.isFile && sha256 != null)
        val digest = ArchiveDigest(sha256!!, args.getString("size")!!.toULong())
        val limits = ExtractLimits(
            args.getString("files")!!.toULong() + 1u,
            args.getString("bytes")!!.toULong() + (1uL shl 20),
        )

        val loadStart = SystemClock.elapsedRealtimeNanos()
        CancelToken()
        log("cold_load_ms=${ms(loadStart)}")

        val rustDir = File(files, "rust")
        deleteTree(rustDir)
        val start = SystemClock.elapsedRealtimeNanos()
        var verified = 0L
        val observer =
            object : ExtractObserver {
                override fun onProgress(progress: ExtractProgress) {
                    if (progress.phase == ExtractPhase.EXTRACT && verified == 0L) {
                        verified = SystemClock.elapsedRealtimeNanos()
                    }
                }
            }
        val summary = extractArchive(archive.path, rustDir.path, digest, limits, observer, CancelToken())
        log(
            "rust verify_ms=${ms(
                start,
                verified,
            )} extract_ms=${ms(verified)} total_ms=${ms(start)} files=${summary.files}",
        )
        assertTrue(summary.files > 0u)
        deleteTree(rustDir)
    }

    private fun ms(from: Long, to: Long = SystemClock.elapsedRealtimeNanos()) = (to - from) / 1_000_000

    private fun log(message: String) {
        Log.i("AmphoraCoreBench", message)
    }
}
