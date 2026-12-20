package build.amphora.sdk.internal.engine

import build.amphora.core.ArchiveFormat
import build.amphora.core.ArchiveJobSpec
import build.amphora.core.CancelToken
import build.amphora.core.DigestAlgorithm
import build.amphora.core.FileItemSpec
import build.amphora.core.PieceCheck
import build.amphora.core.PieceContainer
import build.amphora.core.PieceDecrypt
import build.amphora.core.PieceSpec
import build.amphora.core.TransferJobSpec
import build.amphora.core.TransferLimits
import build.amphora.core.TransferObserver
import build.amphora.core.TransferProgress
import build.amphora.core.TransferSession
import build.amphora.core.TransferSource
import build.amphora.core.computeAdler32
import build.amphora.core.decodePieceBytes
import build.amphora.core.runArchiveJob
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DownloaderTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var server: HttpServer
    private lateinit var baseUrl: String

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}"
    }

    @After
    fun tearDown() {
        server.stop(0)
    }

    @Test
    fun `downloads a full file and reports cumulative progress`() = runTest {
        val payload = ByteArray(128 * 1024) { (it * 31).toByte() }
        server.createContext("/full") { ex ->
            ex.sendResponseHeaders(200, payload.size.toLong())
            ex.responseBody.use { it.write(payload) }
        }

        val dest = File(temp.root, "out.part")
        val progress = mutableListOf<Long>()
        Downloader("AmphoraTest", Dispatchers.IO).download("$baseUrl/full", dest, payload.size.toLong()) {
            progress += it
        }

        assertArrayEquals(payload, dest.readBytes())
        assertTrue(progress.isNotEmpty())
        assertEquals(payload.size.toLong(), progress.last())
    }

    @Test
    fun `resumes from a partial file using HTTP Range 206`() = runTest {
        val payload = ByteArray(64 * 1024) { (it + 7).toByte() }
        val seenRanges = mutableListOf<String?>()
        server.createContext("/resume") { ex ->
            val range = ex.requestHeaders.getFirst("Range")
            seenRanges += range
            val start = range?.removePrefix("bytes=")?.removeSuffix("-")?.toIntOrNull() ?: 0
            val slice = payload.copyOfRange(start, payload.size)
            ex.responseHeaders.add("Content-Range", "bytes $start-${payload.size - 1}/${payload.size}")
            ex.sendResponseHeaders(206, slice.size.toLong())
            ex.responseBody.use { it.write(slice) }
        }

        val dest = File(temp.root, "resume.part").apply { writeBytes(payload.copyOfRange(0, 16 * 1024)) }
        Downloader("AmphoraTest", Dispatchers.IO).download("$baseUrl/resume", dest, payload.size.toLong()) {}

        assertEquals(listOf("bytes=16384-"), seenRanges)
        assertArrayEquals(payload, dest.readBytes())
    }

    @Test
    fun `rewrites from scratch when the server ignores Range and returns 200`() = runTest {
        val payload = "hello amphora download world".repeat(100).encodeToByteArray()
        server.createContext("/no-range") { ex ->
            ex.sendResponseHeaders(200, payload.size.toLong())
            ex.responseBody.use { it.write(payload) }
        }

        val dest = File(temp.root, "fallback.part").apply { writeBytes(ByteArray(50) { 0x55 }) }
        Downloader("AmphoraTest", Dispatchers.IO).download("$baseUrl/no-range", dest, payload.size.toLong()) {}

        assertArrayEquals(payload, dest.readBytes())
    }

    @Test
    fun `retries a truncated connection and resumes the remaining bytes`() = runTest {
        val payload = ByteArray(40 * 1024) { (it * 13).toByte() }
        val calls = AtomicInteger(0)
        server.createContext("/flaky") { ex ->
            val n = calls.incrementAndGet()
            if (n == 1) {
                ex.sendResponseHeaders(200, payload.size.toLong())
                ex.responseBody.write(payload, 0, 10_000)
                ex.responseBody.flush()
                ex.close()
            } else {
                val range = ex.requestHeaders.getFirst("Range")
                val start = range?.removePrefix("bytes=")?.removeSuffix("-")?.toIntOrNull() ?: 0
                val slice = payload.copyOfRange(start, payload.size)
                ex.responseHeaders.add("Content-Range", "bytes $start-${payload.size - 1}/${payload.size}")
                ex.sendResponseHeaders(206, slice.size.toLong())
                ex.responseBody.use { it.write(slice) }
            }
        }

        val dest = File(temp.root, "flaky.part")
        Downloader("AmphoraTest", Dispatchers.IO, attempts = 3).download(
            "$baseUrl/flaky",
            dest,
            payload.size.toLong(),
        ) {}

        assertEquals(2, calls.get())
        assertArrayEquals(payload, dest.readBytes())
    }

    @Test
    fun `does not retry non-2xx HTTP status errors`() = runTest {
        val calls = AtomicInteger(0)
        server.createContext("/missing") { ex ->
            calls.incrementAndGet()
            ex.sendResponseHeaders(404, -1)
            ex.close()
        }

        val dest = File(temp.root, "missing.part")
        try {
            Downloader("AmphoraTest", Dispatchers.IO, attempts = 4).download("$baseUrl/missing", dest, 1024) {}
            fail("expected HttpStatusException")
        } catch (e: HttpStatusException) {
            assertEquals(404, e.status)
            assertEquals(1, calls.get())
        }
    }

    @Test
    fun `deletes an oversized stale partial file and downloads cleanly`() = runTest {
        val payload = "exact-size-payload".encodeToByteArray()
        server.createContext("/exact") { ex ->
            ex.sendResponseHeaders(200, payload.size.toLong())
            ex.responseBody.use { it.write(payload) }
        }

        val dest = File(temp.root, "oversized.part").apply { writeBytes(ByteArray(payload.size + 100) { 0x7f }) }
        Downloader("AmphoraTest", Dispatchers.IO).download("$baseUrl/exact", dest, payload.size.toLong()) {}

        assertArrayEquals(payload, dest.readBytes())
    }

    @Test
    fun `aborts and deletes partial file when server streams past pinned size`() = runTest {
        val expectedSize = 1024L
        val oversized = ByteArray(4096) { 0x2a }
        server.createContext("/overflow") { ex ->
            // Chunked transfer encoding (no Content-Length) streaming more bytes than pinned
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.use { it.write(oversized) }
        }

        val dest = File(temp.root, "overflow.part")
        try {
            Downloader("AmphoraTest", Dispatchers.IO, attempts = 1).download("$baseUrl/overflow", dest, expectedSize) {}
            fail("expected IOException on byte overflow")
        } catch (e: java.io.IOException) {
            assertTrue(e.message.orEmpty().contains("more than $expectedSize"))
            assertTrue("overflow partial file must be deleted", !dest.exists())
        }
    }

    @Test
    fun `rejects HTTP 206 with missing or mismatched Content-Range and recovers on retry`() = runTest {
        val payload = ByteArray(32 * 1024) { (it * 5).toByte() }
        val calls = AtomicInteger(0)
        server.createContext("/bad-206") { ex ->
            when (calls.incrementAndGet()) {
                1 -> {
                    // Bad 206 missing Content-Range: Downloader must reject, delete partial, and retry full
                    ex.sendResponseHeaders(206, 100)
                    ex.responseBody.use { it.write(ByteArray(100)) }
                }
                else -> {
                    ex.sendResponseHeaders(200, payload.size.toLong())
                    ex.responseBody.use { it.write(payload) }
                }
            }
        }

        val dest = File(temp.root, "bad206.part").apply { writeBytes(payload.copyOfRange(0, 4096)) }
        Downloader("AmphoraTest", Dispatchers.IO, attempts = 2).download(
            "$baseUrl/bad-206",
            dest,
            payload.size.toLong(),
        ) {}

        assertEquals(2, calls.get())
        assertArrayEquals(payload, dest.readBytes())
    }

    @Test
    fun `native codec matches JCA AES-256-ECB+CBC and ZIP chunk golden vector over JNA`() {
        val depotKey = ByteArray(32) { (it * 7 + 3).toByte() }
        val iv = ByteArray(16) { (it + 11).toByte() }
        val payload = "DepotCore Pure Kotlin Chunk Payload! ".repeat(64).toByteArray(Charsets.UTF_8)

        val zipFrame =
            ByteArrayOutputStream().use { bos ->
                ZipOutputStream(bos).use { zos ->
                    zos.putNextEntry(ZipEntry("chunk"))
                    zos.write(payload)
                    zos.closeEntry()
                }
                bos.toByteArray()
            }
        val keySpec = SecretKeySpec(depotKey, "AES")
        val ecb = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, keySpec) }
        val encIv = ecb.doFinal(iv)
        val cbc =
            Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
                init(Cipher.ENCRYPT_MODE, keySpec, IvParameterSpec(iv))
            }
        val wire = encIv + cbc.doFinal(zipFrame)

        val sha1Hex = MessageDigest.getInstance("SHA-1").digest(payload).joinToString("") { "%02x".format(it) }
        val adler0Hex = "%08x".format(computeAdler32(payload, 0u).toInt())

        val decoded =
            decodePieceBytes(
                raw = wire,
                decrypt = PieceDecrypt.Aes256EcbIvCbc(depotKey),
                container = PieceContainer.AUTO_VALVE,
                expectedPlainLen = payload.size.toUInt(),
                checks =
                listOf(
                    PieceCheck(DigestAlgorithm.SHA1, sha1Hex, 0u),
                    PieceCheck(DigestAlgorithm.ADLER32, adler0Hex, 0u),
                ),
            )
        assertArrayEquals(payload, decoded)
    }

    @Test
    fun `ArchiveJob and multi-worker TransferSession run end-to-end over HTTP via OkHttpByteFetcher`() {
        val zipBytes =
            ByteArrayOutputStream().use { bos ->
                ZipOutputStream(bos).use { zos ->
                    zos.putNextEntry(ZipEntry("pkg-root/bin/game.exe"))
                    zos.write("MZ-ANDROID-ZIP".encodeToByteArray())
                    zos.closeEntry()
                    zos.putNextEntry(ZipEntry("pkg-root/readme.txt"))
                    zos.write("hello".encodeToByteArray())
                    zos.closeEntry()
                }
                bos.toByteArray()
            }
        val zipSha = MessageDigest.getInstance("SHA-256").digest(zipBytes).joinToString("") { "%02x".format(it) }
        server.createContext("/archive.zip") { ex ->
            ex.sendResponseHeaders(200, zipBytes.size.toLong())
            ex.responseBody.use { it.write(zipBytes) }
        }

        val noOpObserver =
            object : TransferObserver {
                override fun onProgress(progress: TransferProgress) {}

                override fun onSourceAuthExpired(sourceId: String): TransferSource? = null
            }

        val archiveDest = File(temp.root, "zip-out")
        val archiveSummary =
            runArchiveJob(
                spec =
                ArchiveJobSpec(
                    opId = "android-zip-op",
                    sources = listOf(TransferSource("local", baseUrl, "", emptyList(), 10u)),
                    urlPath = "/archive.zip",
                    partPath = File(temp.root, "archive.zip.part").path,
                    destDir = archiveDest.path,
                    expectedSize = zipBytes.size.toULong(),
                    maxDownloadBytes = zipBytes.size.toULong(),
                    digest = PieceCheck(DigestAlgorithm.SHA256, zipSha, 0u),
                    format = ArchiveFormat.ZIP,
                    stripComponents = 1u,
                    maxFiles = 16uL,
                    maxExtractedBytes = 1_048_576uL,
                    allowSymlinks = false,
                    limits = TransferLimits(1u, 2u, 0uL, 0uL, 0uL, 0uL, null),
                ),
                fetcher = OkHttpByteFetcher("AmphoraTest"),
                observer = noOpObserver,
                cancel = CancelToken(),
            )
        assertEquals(2L, archiveSummary.files.toLong())
        assertEquals("MZ-ANDROID-ZIP", File(archiveDest, "bin/game.exe").readText())

        // Multi-worker chunked TransferSession over 4 JVM threads.
        val gamePayload = ByteArray(64 * 1024) { (it * 19 + 3).toByte() }
        val chunkSize = 8 * 1024
        val pieces =
            (0 until gamePayload.size step chunkSize).mapIndexed { idx, offset ->
                val end = minOf(offset + chunkSize, gamePayload.size)
                val slice = gamePayload.copyOfRange(offset, end)
                val path = "/chunk/$idx"
                server.createContext(path) { ex ->
                    ex.sendResponseHeaders(200, slice.size.toLong())
                    ex.responseBody.use { it.write(slice) }
                }
                val sha1 = MessageDigest.getInstance("SHA-1").digest(slice).joinToString("") { "%02x".format(it) }
                PieceSpec(
                    urlPath = path,
                    range = null,
                    fileOffset = offset.toULong(),
                    wireLen = slice.size.toUInt(),
                    plainLen = slice.size.toUInt(),
                    decrypt = PieceDecrypt.None,
                    container = PieceContainer.RAW,
                    checks = listOf(PieceCheck(DigestAlgorithm.SHA1, sha1, 0u)),
                )
            }
        val wholeSha1 = MessageDigest.getInstance("SHA-1").digest(gamePayload).joinToString("") { "%02x".format(it) }
        val chunkDest = File(temp.root, "chunk-dest")
        val chunkState = File(temp.root, "chunk-state")
        val session =
            TransferSession(
                spec =
                TransferJobSpec(
                    opId = "android-chunk-op",
                    destDir = chunkDest.path,
                    stateDir = chunkState.path,
                    sources = listOf(TransferSource("local", baseUrl, "", emptyList(), 10u)),
                    files =
                    listOf(
                        FileItemSpec(
                            relPath = "Game/main.bin",
                            size = gamePayload.size.toULong(),
                            wholeCheck = PieceCheck(DigestAlgorithm.SHA1, wholeSha1, 0u),
                            executable = false,
                            pieces = pieces,
                        ),
                    ),
                    limits = TransferLimits(4u, 2u, 0uL, 0uL, 0uL, 0uL, null),
                ),
                cancel = CancelToken(),
            )
        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures =
                (0 until 4).map {
                    pool.submit {
                        session.runWorker(OkHttpByteFetcher("AmphoraTest"), noOpObserver)
                    }
                }
            futures.forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
        val chunkSummary = session.finish()
        assertEquals(1L, chunkSummary.files.toLong())
        assertEquals(pieces.size.toLong(), chunkSummary.piecesDownloaded.toLong())
        assertArrayEquals(gamePayload, File(chunkDest, "Game/main.bin").readBytes())
    }

    @Test
    fun `blocks non-loopback HTTP redirects while allowing valid local redirects`() = runTest {
        val payload = "redirected-ok".encodeToByteArray()
        server.createContext("/target") { ex ->
            ex.sendResponseHeaders(200, payload.size.toLong())
            ex.responseBody.use { it.write(payload) }
        }
        server.createContext("/redir-ok") { ex ->
            ex.responseHeaders.add("Location", "/target")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        server.createContext("/redir-evil") { ex ->
            ex.responseHeaders.add("Location", "http://evil.example/payload")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }

        val okDest = File(temp.root, "redir-ok.part")
        Downloader("AmphoraTest", Dispatchers.IO, attempts = 1).download(
            "$baseUrl/redir-ok",
            okDest,
            payload.size.toLong(),
        ) {}
        assertArrayEquals(payload, okDest.readBytes())

        val badDest = File(temp.root, "redir-bad.part")
        try {
            Downloader("AmphoraTest", Dispatchers.IO, attempts = 1).download(
                "$baseUrl/redir-evil",
                badDest,
                payload.size.toLong(),
            ) {}
            fail("expected IOException for non-loopback HTTP redirect")
        } catch (e: java.io.IOException) {
            assertTrue(e.message.orEmpty().contains("HTTPS or loopback HTTP"))
        }
    }

    @Test
    fun `OkHttpByteFetcher coalesces 8 KiB reads into 256 KiB JNA writes with urlQuery and 401 refresh`() {
        val oneMiB = ByteArray(1024 * 1024) { (it * 17 + 9).toByte() }
        val seenQueries = mutableListOf<String?>()
        server.createContext("/trickle") { ex ->
            seenQueries += ex.requestURI.rawQuery
            if (ex.requestURI.rawQuery != "token=fresh") {
                ex.sendResponseHeaders(401, -1)
                ex.close()
                return@createContext
            }
            ex.sendResponseHeaders(200, oneMiB.size.toLong())
            ex.responseBody.use { out ->
                var pos = 0
                while (pos < oneMiB.size) {
                    val step = minOf(8 * 1024, oneMiB.size - pos)
                    out.write(oneMiB, pos, step)
                    out.flush()
                    pos += step
                }
            }
        }

        val fetcher = OkHttpByteFetcher("AmphoraTest")
        val dest = File(temp.root, "trickle.part")
        val refreshObserver =
            object : TransferObserver {
                override fun onProgress(progress: TransferProgress) {}

                override fun onSourceAuthExpired(sourceId: String): TransferSource =
                    TransferSource(sourceId, baseUrl, "?token=fresh", emptyList(), 10u)
            }
        build.amphora.core.downloadFile(
            spec =
            build.amphora.core.FileDownloadSpec(
                sources = listOf(TransferSource("local", baseUrl, "?token=stale", emptyList(), 10u)),
                urlPath = "/trickle",
                partPath = dest.path,
                expectedSize = oneMiB.size.toULong(),
                maxDownloadBytes = oneMiB.size.toULong(),
                limits = TransferLimits(1u, 2u, 0uL, 0uL, 0uL, 0uL, null),
            ),
            fetcher = fetcher,
            observer = refreshObserver,
            cancel = CancelToken(),
        )

        assertArrayEquals(oneMiB, dest.readBytes())
        assertEquals(listOf("token=stale", "token=fresh"), seenQueries)
        assertEquals(
            "1 MiB delivered in 128 x 8 KiB TCP writes must coalesce into exactly 4 x 256 KiB JNA crossings",
            4L,
            fetcher.jnaWriteCount.get(),
        )
    }
}
