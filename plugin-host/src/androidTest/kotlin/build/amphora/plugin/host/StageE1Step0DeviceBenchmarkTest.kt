package build.amphora.plugin.host

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import build.amphora.core.ByteFetcher
import build.amphora.core.CancelToken
import build.amphora.core.DigestAlgorithm
import build.amphora.core.FetchRequest
import build.amphora.core.FileItemSpec
import build.amphora.core.PieceCheck
import build.amphora.core.PieceContainer
import build.amphora.core.PieceDecrypt
import build.amphora.core.PieceSpec
import build.amphora.core.PluginHttpClient
import build.amphora.core.PluginHttpRequest
import build.amphora.core.PluginHttpResponse
import build.amphora.core.PluginRuntimeException
import build.amphora.core.PluginSessionConfig
import build.amphora.core.TransferJobSpec
import build.amphora.core.TransferLimits
import build.amphora.core.TransferObserver
import build.amphora.core.TransferProgress
import build.amphora.core.TransferSession
import build.amphora.core.TransferSource
import build.amphora.core.TransferStreamSink
import build.amphora.core.WasmPluginRuntime
import build.amphora.plugin.host.internal.WasmAndroidKeystoreVault
import build.amphora.plugin.host.internal.WasmByteFetcher
import build.amphora.plugin.host.internal.WasmJvmWorkRunner
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Real-device Android ARM64 hardware verification & benchmarks for Stage E1 Step 0:
 *
 * 1. **T-1 (f2fs small-file commit)**: 5,000 x 4 KiB single-piece files across 100 directories
 *    on 8 workers (baseline before T-1 fix on Y700 was 347 files/s).
 * 2. **T-2 (OkHttp 5.3.2 + 256 KiB JNA coalescing)**: 32 x 1 MiB chunks streamed over real
 *    loopback TCP in 8 KiB fragments across 8 workers (verifies ~4 JNA crossings/MiB vs old 128).
 * 3. **Real ARM64 `wasmi 2.0.6` + `WasmAndroidKeystoreVault`**: Ed25519 manifest install,
 *    hardware AES-256-GCM vault roundtrip, `FuelExhausted` trap, and automatic sandbox recovery.
 */
@RunWith(AndroidJUnit4::class)
class StageE1Step0DeviceBenchmarkTest {
    private lateinit var workDir: File

    @Before
    fun setUp() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        workDir = File(ctx.cacheDir, "e1-step0-bench-${System.currentTimeMillis()}").apply {
            deleteRecursively()
            mkdirs()
        }
    }

    @After
    fun tearDown() {
        workDir.deleteRecursively()
    }

    @Test
    fun t1_smallFiles5000OnRealDeviceStorage() {
        val fileCount = 5_000
        val dirCount = 100
        val payload = ByteArray(4 * 1024) { (it * 31 + 7).toByte() }
        val sha1Hex = sha1Hex(payload)

        val files =
            (0 until fileCount).map { i ->
                val dir = "d%02d".format(i % dirCount)
                val name = "f%04d.dat".format(i)
                FileItemSpec(
                    relPath = "$dir/$name",
                    size = payload.size.toULong(),
                    wholeCheck = PieceCheck(DigestAlgorithm.SHA1, sha1Hex, 0u),
                    executable = false,
                    pieces =
                    listOf(
                        PieceSpec(
                            urlPath = "/small/$i",
                            range = null,
                            fileOffset = 0uL,
                            wireLen = payload.size.toUInt(),
                            plainLen = payload.size.toUInt(),
                            decrypt = PieceDecrypt.None,
                            container = PieceContainer.RAW,
                            checks = listOf(PieceCheck(DigestAlgorithm.SHA1, sha1Hex, 0u)),
                        ),
                    ),
                )
            }

        val destDir = File(workDir, "t1-dest")
        val stateDir = File(workDir, "t1-state")
        val inMemoryFetcher =
            object : ByteFetcher {
                override fun fetch(request: FetchRequest, sink: TransferStreamSink, cancel: CancelToken) {
                    sink.onResponse(200u, payload.size.toULong(), null, null)
                    sink.write(payload)
                }
            }
        val observer =
            object : TransferObserver {
                override fun onProgress(progress: TransferProgress) {}
                override fun onSourceAuthExpired(sourceId: String): TransferSource? = null
            }

        val session =
            TransferSession(
                spec =
                TransferJobSpec(
                    opId = "y700-t1-5000",
                    destDir = destDir.path,
                    stateDir = stateDir.path,
                    sources = listOf(TransferSource("mem", "http://127.0.0.1:1", "", emptyList(), 10u)),
                    files = files,
                    limits = TransferLimits(8u, 2u, 0uL, 0uL, 0uL, 0uL, null),
                ),
                cancel = CancelToken(),
            )

        val pool = Executors.newFixedThreadPool(8)
        val t0 = System.nanoTime()
        try {
            val futures = (0 until 8).map { pool.submit { session.runWorker(inMemoryFetcher, observer) } }
            futures.forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
        val summary = session.finish()
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
        val filesPerSec = fileCount / (elapsedMs / 1_000.0)
        Log.i(
            TAG,
            "BENCH_T1 files=$fileCount elapsed_ms=${"%.1f".format(elapsedMs)} " +
                "files_per_sec=${"%.1f".format(filesPerSec)} (pre-fix Y700 baseline: 347 files/s)",
        )

        assertEquals(fileCount.toULong(), summary.files)
        assertArrayEquals(payload, File(destDir, "d00/f0000.dat").readBytes())
        assertArrayEquals(payload, File(destDir, "d99/f4999.dat").readBytes())
        assertTrue(
            "expected T-1 small-file rate >= 1000 files/s on Y700 f2fs, got ${"%.1f".format(filesPerSec)} files/s",
            filesPerSec >= 1_000.0,
        )
    }

    @Test
    fun t2_okHttpCoalescing32MiBOverLoopbackTcp() {
        val chunkCount = 32
        val chunkSize = 1024 * 1024 // 1 MiB each -> 32 MiB total
        val chunks =
            Array(chunkCount) { idx ->
                ByteArray(chunkSize) { pos -> ((pos * 13 + idx * 7) and 0xff).toByte() }
            }
        val wholeSha1 =
            MessageDigest.getInstance("SHA-1").apply {
                for (c in chunks) update(c)
            }.digest().toHex()

        val serverSocket = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        val running = AtomicBoolean(true)
        val serverPool = Executors.newCachedThreadPool()
        val acceptThread =
            Thread {
                while (running.get()) {
                    val sock =
                        try {
                            serverSocket.accept()
                        } catch (_: Exception) {
                            break
                        }
                    serverPool.execute {
                        sock.use { s ->
                            s.tcpNoDelay = true
                            val input = BufferedInputStream(s.getInputStream())
                            val output = BufferedOutputStream(s.getOutputStream(), 8 * 1024)
                            while (running.get()) {
                                val reqLine = readHttpLine(input) ?: break
                                if (reqLine.isEmpty()) break
                                // Drain request headers
                                while (true) {
                                    val h = readHttpLine(input) ?: break
                                    if (h.isEmpty()) break
                                }
                                val path = reqLine.split(' ').getOrNull(1).orEmpty()
                                val idx = path.removePrefix("/c/").toIntOrNull()
                                if (idx == null || idx !in chunks.indices) {
                                    output.write(
                                        "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                            .toByteArray(),
                                    )
                                    output.flush()
                                    break
                                }
                                val body = chunks[idx]
                                val header =
                                    "HTTP/1.1 200 OK\r\n" +
                                        "Content-Length: ${body.size}\r\n" +
                                        "Connection: keep-alive\r\n\r\n"
                                output.write(header.toByteArray())
                                // Deliberately fragment into 8 KiB TCP writes to stress T-2 coalescing.
                                var off = 0
                                while (off < body.size) {
                                    val step = minOf(8 * 1024, body.size - off)
                                    output.write(body, off, step)
                                    output.flush()
                                    off += step
                                }
                            }
                        }
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }

        val baseUrl = "http://127.0.0.1:${serverSocket.localPort}"
        val fetcher = WasmByteFetcher("AmphoraY700Bench/0.3")
        val observer =
            object : TransferObserver {
                override fun onProgress(progress: TransferProgress) {}
                override fun onSourceAuthExpired(sourceId: String): TransferSource? = null
            }
        val pieces =
            chunks.mapIndexed { idx, bytes ->
                PieceSpec(
                    urlPath = "/c/$idx",
                    range = null,
                    fileOffset = (idx.toLong() * chunkSize).toULong(),
                    wireLen = bytes.size.toUInt(),
                    plainLen = bytes.size.toUInt(),
                    decrypt = PieceDecrypt.None,
                    container = PieceContainer.RAW,
                    checks = listOf(PieceCheck(DigestAlgorithm.SHA1, sha1Hex(bytes), 0u)),
                )
            }
        val destDir = File(workDir, "t2-dest")
        val stateDir = File(workDir, "t2-state")
        val session =
            TransferSession(
                spec =
                TransferJobSpec(
                    opId = "y700-t2-32mib",
                    destDir = destDir.path,
                    stateDir = stateDir.path,
                    sources = listOf(TransferSource("local", baseUrl, "", emptyList(), 10u)),
                    files =
                    listOf(
                        FileItemSpec(
                            relPath = "big.pak",
                            size = (chunkCount.toLong() * chunkSize).toULong(),
                            wholeCheck = PieceCheck(DigestAlgorithm.SHA1, wholeSha1, 0u),
                            executable = false,
                            pieces = pieces,
                        ),
                    ),
                    limits = TransferLimits(8u, 2u, 0uL, 0uL, 0uL, 0uL, null),
                ),
                cancel = CancelToken(),
            )

        val workerPool = Executors.newFixedThreadPool(8)
        val t0 = System.nanoTime()
        try {
            val futures = (0 until 8).map { workerPool.submit { session.runWorker(fetcher, observer) } }
            futures.forEach { it.get() }
        } finally {
            workerPool.shutdownNow()
            running.set(false)
            runCatching { serverSocket.close() }
            acceptThread.join(1_000)
            serverPool.shutdownNow()
        }
        val summary = session.finish()
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
        val totalMiB = (chunkCount.toLong() * chunkSize) / (1024.0 * 1024.0)
        val mibPerSec = totalMiB / (elapsedMs / 1_000.0)
        val crossings = fetcher.jnaWriteCount.get()
        Log.i(
            TAG,
            "BENCH_T2 total_mib=${"%.1f".format(totalMiB)} elapsed_ms=${"%.1f".format(elapsedMs)} " +
                "mib_per_sec=${"%.1f".format(mibPerSec)} jna_writes=$crossings " +
                "(expected ~128 vs old ~4096)",
        )

        assertEquals(1uL, summary.files)
        assertEquals(chunkCount.toULong(), summary.piecesDownloaded)
        assertTrue("expected <= 160 JNA crossings for 32 MiB, got $crossings", crossings <= 160L)
        assertEquals((chunkCount.toLong() * chunkSize), File(destDir, "big.pak").length())
    }

    @Test
    fun wasmiSandboxAndAndroidKeystoreVaultOnArm64() {
        // 1. Hardware WasmAndroidKeystoreVault AES-256-GCM encrypt/decrypt/delete roundtrip on real Y700.
        val vault = WasmAndroidKeystoreVault(File(workDir, "keystore-vault"))
        val scope = "test.device.bench:$TEST_PUBKEY_HEX"
        vault.setSecret(scope, "test_slot", "y700-hardware-secret-value")
        assertEquals("y700-hardware-secret-value", vault.getSecret(scope, "test_slot"))
        vault.deleteSecret(scope, "test_slot")
        assertNull(vault.getSecret(scope, "test_slot"))

        // 2. Real ARM64 wasmi 2.0.6 sandbox: Ed25519 verify, instantiate, FuelExhausted trap, auto recovery.
        val runtime = WasmPluginRuntime(File(workDir, "plugin-rt").path, allowLoopbackTest = false)
        val wasmBytes = hexToBytes(TEST_WASM_HEX)
        val summary =
            runtime.installPackage(
                manifestJson = TEST_MANIFEST_JSON,
                signatureHex = TEST_SIGNATURE_HEX,
                wasmBytes = wasmBytes,
                trustedPublicKeysHex = listOf(TEST_PUBKEY_HEX),
            )
        assertEquals("test.device.bench", summary.pluginId)

        val noopHttp =
            object : PluginHttpClient {
                override fun send(request: PluginHttpRequest, cancel: CancelToken): PluginHttpResponse =
                    PluginHttpResponse(200u, emptyList(), ByteArray(0), null)
            }
        val noopFetcher =
            object : ByteFetcher {
                override fun fetch(request: FetchRequest, sink: TransferStreamSink, cancel: CancelToken) {}
            }
        val session =
            runtime.openSession(
                config =
                PluginSessionConfig(
                    pluginId = "test.device.bench",
                    locale = "en-US",
                    apiBaseOverride = null,
                    recordTranscript = false,
                ),
                http = noopHttp,
                vault = vault,
                fetcher = noopFetcher,
                workRunner = WasmJvmWorkRunner(),
            )
        val cancel = CancelToken()

        // First call after InitEvent triggers infinite loop -> FuelExhausted trap (poisons instance).
        try {
            session.signOut(cancel)
            fail("expected FuelExhausted on second call")
        } catch (_: PluginRuntimeException.FuelExhausted) {
            // Expected
        }
        // Second call auto-recovers by re-instantiating fresh wasmi sandbox (not permanent Trap!).
        try {
            session.signOut(cancel)
            fail("expected FuelExhausted after fresh re-instantiation")
        } catch (_: PluginRuntimeException.FuelExhausted) {
            // Expected
        }
        runtime.removePlugin("test.device.bench", vault)
        assertTrue(runtime.listInstalled().isEmpty())
        Log.i(TAG, "BENCH_WASMI_KEYSTORE ok=true arm64_trap_recovery=true")
    }

    private companion object {
        const val TAG = "AmphoraE1Step0"
        const val TEST_PUBKEY_HEX = "d04ab232742bb4ab3a1368bd4615e4e6d0224ab71a016baf8520a332c9778737"
        const val TEST_WASM_HEX =
            "0061736d0100000001110360017f017f60027f7f0060027f7f017e03040300010205030100010606017f0141000b" +
                "073d04066d656d6f727902000d616d70686f72615f616c6c6f6300000f616d70686f72615f6465616c6c6f63" +
                "00010e616d70686f72615f68616e646c6500020a1c03040041100b02000b12002300044003400c000b0b4101" +
                "240042000b"
        const val TEST_MANIFEST_JSON =
            """{"pluginId":"test.device.bench","version":"0.1.0","displayName":"Device Bench",""" +
                """"publisherKeyId":"bench-key-1","publisherPublicKeyHex":"$TEST_PUBKEY_HEX",""" +
                """"wasmSha256":"095b463205a70d9db3c26959f78ea14ffd5d968ed6f07805517161c228c196e0",""" +
                """"wasmSize":139,"allowedDomains":["example.invalid"],"secretDomains":["example.invalid"],""" +
                """"secretSlots":["test_slot"],"capabilities":["catalog"],"maxMemoryBytes":8388608,""" +
                """"maxFuelPerCall":50000}"""
        const val TEST_SIGNATURE_HEX =
            "ac1d5dce2bdbcd5d5c15e58e33aa61a32536bc6739563ae3204c00da7d2cdeb2" +
                "94460d0621f6323fb52a83950e3c0e24e322c72d2ab4184fbc56d1f37869c307"

        fun sha1Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-1").digest(bytes).toHex()

        fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

        fun hexToBytes(hex: String): ByteArray = ByteArray(hex.length / 2) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }

        fun readHttpLine(input: BufferedInputStream): String? {
            val sb = StringBuilder()
            while (true) {
                val b = input.read()
                if (b < 0) return if (sb.isEmpty()) null else sb.toString()
                if (b == '\n'.code) break
                if (b != '\r'.code) sb.append(b.toChar())
            }
            return sb.toString()
        }
    }
}
