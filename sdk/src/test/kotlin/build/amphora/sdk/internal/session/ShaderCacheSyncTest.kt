package build.amphora.sdk.internal.session

import build.amphora.sdk.engine.D3dInfo
import build.amphora.sdk.engine.FossilizeInfo
import build.amphora.sdk.engine.InstalledRuntime
import build.amphora.sdk.engine.MesaInfo
import build.amphora.sdk.engine.RuntimeManifest
import build.amphora.sdk.engine.WineInfo
import build.amphora.sdk.library.Game
import build.amphora.sdk.library.PeArch
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.EdECPrivateKeySpec
import java.security.spec.NamedParameterSpec
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ShaderCacheSyncTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun fakeFoz(seed: Int = 1, size: Int = 256): ByteArray = ByteArray(size).apply {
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
        for (i in 16 until size) this[i] = ((i + seed) and 0xff).toByte()
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) {
        s.substring(it * 2, it * 2 + 2).toInt(16).toByte()
    }

    /** RFC 8032 §7.1 TEST 1 key pair, signed with the JDK's independent Ed25519 implementation. */
    private val testKeyId = "test-rfc8032-1"
    private val testPublicKey = hex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
    private val trusted = mapOf(testKeyId to testPublicKey)
    private val testPrivateKey =
        KeyFactory.getInstance("Ed25519").generatePrivate(
            EdECPrivateKeySpec(
                NamedParameterSpec.ED25519,
                hex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60"),
            ),
        )
    private val bucket = "dxvk3-vkd3d3"
    private val gameSha = "20b0a083a72444ac3d5b55216b21ac83ea4e3837860b87d988859dc4a3d224aa"
    private val updatedAt = "2026-12-05T08:00:00.000Z"

    private fun sign(payload: ByteArray): String = Signature.getInstance("Ed25519").run {
        initSign(testPrivateKey)
        update(payload)
        sign().joinToString("") { "%02x".format(it) }
    }

    /** Signed `meta.json` for [foz]; [signedSha]/[signedSize] let tests sign one value and publish another. */
    private fun signedMeta(
        foz: ByteArray,
        keyId: String? = testKeyId,
        signedSha: String = sha256(foz),
        signedSize: Long = foz.size.toLong(),
        withSignature: Boolean = true,
        metaUpdatedAt: String = updatedAt,
    ): String {
        val sig = sign(ShaderCacheSync.signedPayload(bucket, gameSha, signedSha, signedSize, metaUpdatedAt))
        return buildString {
            append("""{"gameId":"$gameSha","bucket":"$bucket","sha256":"${sha256(foz)}","size":${foz.size},""")
            append(""""updatedAt":"$metaUpdatedAt"""")
            keyId?.let { append(""","keyId":"$it"""") }
            if (withSignature) append(""","signature":"$sig"""")
            append("}")
        }
    }

    /**
     * Minimal `amphora-cache` stand-in counting meta and `.foz` GETs. A non-null [fozChunk] streams
     * the `.foz` in flushed chunks of that many bytes, so the client sees short reads; [onMeta] runs
     * before each meta response.
     */
    private class FakeCache(
        var meta: String,
        var foz: ByteArray,
        var fozChunk: Int? = null,
        var onMeta: () -> Unit = {},
    ) : AutoCloseable {
        val metaGets = AtomicInteger()
        val fozGets = AtomicInteger()
        private val server =
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                createContext("/v1/foz/") { ex ->
                    val p = ex.requestURI.path
                    if (p.endsWith(".meta.json")) onMeta()
                    val body =
                        when {
                            p.endsWith(".meta.json") -> meta.toByteArray().also { metaGets.incrementAndGet() }
                            p.endsWith(".foz") -> foz.also { fozGets.incrementAndGet() }
                            else -> null
                        }
                    val chunk = fozChunk
                    if (body == null) {
                        ex.sendResponseHeaders(404, -1)
                    } else if (chunk != null && p.endsWith(".foz")) {
                        ex.sendResponseHeaders(200, body.size.toLong())
                        ex.responseBody.use { out ->
                            for (offset in body.indices step chunk) {
                                out.write(body, offset, minOf(chunk, body.size - offset))
                                out.flush()
                                // Let the client drain the socket so its next read is short.
                                Thread.sleep(20)
                            }
                        }
                    } else {
                        ex.sendResponseHeaders(200, body.size.toLong())
                        ex.responseBody.use { it.write(body) }
                    }
                }
                start()
            }
        val baseUrl = "http://127.0.0.1:${server.address.port}"

        override fun close() = server.stop(0)
    }

    private fun cloudFoz(cacheDir: File) = File(FossilizeReplayer.poolDir(cacheDir), "cloud.foz")

    private fun makeRuntime(
        dxvkVersion: String? = "v3.1.1-240-g9e57fa0",
        vkd3dVersion: String? = "v3.1-90-g30b0eb9",
    ): InstalledRuntime {
        val dir = tmp.newFolder("rt-${System.nanoTime()}")
        val manifest =
            RuntimeManifest(
                name = "test-rt",
                abi = "arm64-v8a",
                minSdk = 30,
                wine = WineInfo("11.0", "abc", "experimental-11.0", listOf("aarch64")),
                dxvk = dxvkVersion?.let { D3dInfo(it, "d1", "lib/dxvk", listOf("d3d11")) },
                vkd3d = vkd3dVersion?.let { D3dInfo(it, "v1", "lib/vkd3d", listOf("d3d12")) },
                mesa = MesaInfo("26.3.1", "lib/libvulkan_freedreno.so"),
                fossilize = FossilizeInfo("556da9", "lib/libVkLayer_fossilize.so", "bin/fossilize-replay"),
                loader = "bin/wine",
                server = "bin/wineserver",
                libraryPath = listOf("lib"),
                files = 10,
                bytes = 1024L,
            )
        return InstalledRuntime(manifest, dir)
    }

    private fun makeGame(exeSha: String = "20b0a083a72444ac3d5b55216b21ac83ea4e3837860b87d988859dc4a3d224aa"): Game =
        Game(
            id = "game1",
            title = "Heaven",
            exePath = "/storage/emulated/0/bench/Heaven.exe",
            exeSha256 = exeSha,
            exeSize = 29184L,
            arch = PeArch.X86,
            addedAt = 1L,
            prefixId = "game1",
        )

    @Test
    fun `shaderBucket extracts major versions cleanly`() {
        assertEquals("dxvk3-vkd3d3", ShaderCacheSync.shaderBucket(makeRuntime().manifest))
        assertEquals("dxvk2", ShaderCacheSync.shaderBucket(makeRuntime("v2.7.1", null).manifest))
        assertEquals("vk", ShaderCacheSync.shaderBucket(makeRuntime(null, null).manifest))
    }

    @Test
    fun `syncBeforeLaunch downloads verified foz, respects TTL, and updates when remote sha changes`() {
        val fozV1 = fakeFoz(1, 256)
        val shaV1 = sha256(fozV1)
        val fozV2 = fakeFoz(2, 320)
        val shaV2 = sha256(fozV2)
        var currentFoz = fozV1
        var currentSha = shaV1
        var metaHits = 0

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/foz/dxvk3-vkd3d3/") { ex ->
            val p = ex.requestURI.path
            when {
                p.endsWith(".meta.json") -> {
                    metaHits++
                    val body = signedMeta(currentFoz).toByteArray()
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                p.endsWith(".foz") -> {
                    ex.sendResponseHeaders(200, currentFoz.size.toLong())
                    ex.responseBody.use { it.write(currentFoz) }
                }
                else -> ex.sendResponseHeaders(404, -1)
            }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val rt = makeRuntime()
            val game = makeGame()
            val cacheDir = tmp.newFolder("cache")
            var startedCount = 0

            // 1. Initial sync downloads v1
            val r1 =
                ShaderCacheSync.syncBeforeLaunch(
                    baseUrl = baseUrl,
                    mode = "sync",
                    runtime = rt,
                    game = game,
                    cacheDir = cacheDir,
                    sessionEnv = emptyMap(),
                    nowMs = 1_000_000L,
                    onStart = { startedCount++ },
                    trustedPublicKeys = trusted,
                )
            assertEquals("downloaded", r1.status)
            assertTrue(r1.downloaded)
            assertEquals(1, startedCount)
            val cloudFile = File(FossilizeReplayer.poolDir(cacheDir), "cloud.foz")
            assertArrayEquals(fozV1, cloudFile.readBytes())

            // 2. Immediate repeat launch hits TTL without network call
            val r2 =
                ShaderCacheSync.syncBeforeLaunch(
                    baseUrl = baseUrl,
                    mode = "sync",
                    runtime = rt,
                    game = game,
                    cacheDir = cacheDir,
                    sessionEnv = emptyMap(),
                    nowMs = 1_000_000L + 60_000L,
                    trustedPublicKeys = trusted,
                )
            assertEquals("ttl_hit", r2.status)
            assertFalse(r2.downloaded)
            assertEquals(1, metaHits)

            // 3. After TTL expires with new remote sha, downloads v2
            currentFoz = fozV2
            currentSha = shaV2
            val r3 =
                ShaderCacheSync.syncBeforeLaunch(
                    baseUrl = baseUrl,
                    mode = "sync",
                    runtime = rt,
                    game = game,
                    cacheDir = cacheDir,
                    sessionEnv = emptyMap(),
                    nowMs = 1_000_000L + 7L * 60L * 60L * 1000L,
                    onStart = { startedCount++ },
                    trustedPublicKeys = trusted,
                )
            assertEquals("downloaded", r3.status)
            assertEquals(2, startedCount)
            assertArrayEquals(fozV2, cloudFile.readBytes())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `uploadDelta submits new recordings once and skips duplicates or invalid files`() {
        val received = ArrayList<ByteArray>()
        val receivedShas = ArrayList<String?>()
        val deviceHeaders = ArrayList<Boolean>()
        val gpuHeaders = ArrayList<Boolean>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/foz/dxvk3-vkd3d3/") { ex ->
            receivedShas += ex.requestHeaders.getFirst("X-Content-Sha256")
            deviceHeaders += ex.requestHeaders.containsKey("X-Amphora-Device")
            gpuHeaders += ex.requestHeaders.containsKey("X-Amphora-Gpu")
            val body = ex.requestBody.readBytes()
            received += body
            val resp = """{"status":"accepted"}""".toByteArray()
            ex.sendResponseHeaders(202, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val rt = makeRuntime()
            val game = makeGame()
            val cacheDir = tmp.newFolder("cache-upload")
            val recordDir = FossilizeReplayer.recordDir(cacheDir).apply { mkdirs() }
            val validFoz = fakeFoz(9, 192)
            File(recordDir, "app_cache.1.foz").writeBytes(validFoz)
            File(recordDir, "corrupt.foz").writeBytes(ByteArray(128))

            // Mode "download" must not upload
            val blocked = ShaderCacheSync.uploadDelta(baseUrl, "download", rt, game, cacheDir, requireUnmetered = false)
            assertEquals(0, blocked.uploaded)
            assertEquals(0, received.size)

            // Mode "sync" uploads validFoz and skips corrupt.foz
            val first = ShaderCacheSync.uploadDelta(baseUrl, "sync", rt, game, cacheDir, requireUnmetered = false)
            assertEquals(1, first.uploaded)
            assertEquals(1, first.skipped)
            assertEquals(1, received.size)
            assertArrayEquals(validFoz, received[0])
            assertEquals(sha256(validFoz), receivedShas[0])
            assertEquals(listOf(true), deviceHeaders)
            assertEquals(listOf(false), gpuHeaders)

            // Second run skips already-uploaded hash
            val second = ShaderCacheSync.uploadDelta(baseUrl, "sync", rt, game, cacheDir, requireUnmetered = false)
            assertEquals(0, second.uploaded)
            assertEquals(1, received.size)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `off mode makes zero network requests for both sync and upload`() {
        var hits = 0
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            hits++
            ex.sendResponseHeaders(500, -1)
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val rt = makeRuntime()
            val game = makeGame()
            val cacheDir = tmp.newFolder("cache-off")
            val recordDir = FossilizeReplayer.recordDir(cacheDir).apply { mkdirs() }
            File(recordDir, "app_cache.1.foz").writeBytes(fakeFoz(3, 192))

            val sync = ShaderCacheSync.syncBeforeLaunch(baseUrl, "off", rt, game, cacheDir, emptyMap())
            assertEquals("off", sync.status)
            assertFalse(sync.downloaded)

            val upload = ShaderCacheSync.uploadDelta(baseUrl, "off", rt, game, cacheDir, requireUnmetered = false)
            assertEquals("disabled_off", upload.status)
            assertEquals(0, upload.uploaded)
            assertEquals(0, hits)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `circuit breaker silently skips sync and upload after 503 or server failure`() {
        var hits = 0
        var respond503 = true
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            hits++
            ex.sendResponseHeaders(if (respond503) 503 else 404, -1)
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val rt = makeRuntime()
            val game = makeGame()
            val cacheRoot = tmp.newFolder("cache-circuit")
            val gameCache = File(cacheRoot, "games/g1").apply { mkdirs() }
            val recordDir = FossilizeReplayer.recordDir(gameCache).apply { mkdirs() }
            File(recordDir, "app_cache.1.foz").writeBytes(fakeFoz(5, 192))

            // 1. Server returns 503 -> trips 6h silent circuit breaker
            val r1 = ShaderCacheSync.syncBeforeLaunch(baseUrl, "sync", rt, game, gameCache, emptyMap(), nowMs = 1_000L)
            assertEquals("remote_disabled", r1.status)
            assertEquals(1, hits)

            // 2. Subsequent sync (even on another game!) and upload skip in 0ms with zero HTTP hits
            val otherGameCache = File(cacheRoot, "games/g2").apply { mkdirs() }
            val r2 = ShaderCacheSync.syncBeforeLaunch(
                baseUrl,
                "sync",
                rt,
                game,
                otherGameCache,
                emptyMap(),
                nowMs = 60_000L,
            )
            assertEquals("circuit_open", r2.status)
            val u1 = ShaderCacheSync.uploadDelta(
                baseUrl,
                "sync",
                rt,
                game,
                gameCache,
                requireUnmetered = false,
                nowMs = 60_000L,
            )
            assertEquals("circuit_open", u1.status)
            assertEquals(1, hits)

            // 3. After 6h cooldown expires and server recovers (404), circuit closes cleanly
            respond503 = false
            val r3 =
                ShaderCacheSync.syncBeforeLaunch(
                    baseUrl,
                    "sync",
                    rt,
                    game,
                    gameCache,
                    emptyMap(),
                    nowMs = 1_000L + 6L * 60L * 60L * 1000L + 1L,
                )
            assertEquals("miss", r3.status)
            assertEquals(2, hits)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `inspectPendingUpload detects new files, skips uploaded hashes, and computes exact byte count`() {
        val rt = makeRuntime()
        val game = makeGame()
        val cacheDir = tmp.newFolder("cache-inspect")
        val recordDir = FossilizeReplayer.recordDir(cacheDir).apply { mkdirs() }

        // Empty record dir -> no job needed
        val empty = ShaderCacheSync.inspectPendingUpload("https://example.invalid", "sync", rt, game, cacheDir)
        assertEquals("empty", empty.status)
        assertNull(empty.request)

        // Two valid .foz files + one corrupt file
        val f1 = fakeFoz(10, 256)
        val f2 = fakeFoz(11, 512)
        File(recordDir, "app_cache.1.foz").writeBytes(f1)
        File(recordDir, "app_cache.2.foz").writeBytes(f2)
        File(recordDir, "corrupt.foz").writeBytes(ByteArray(128))

        val ready = ShaderCacheSync.inspectPendingUpload("https://example.invalid", "sync", rt, game, cacheDir)
        assertEquals("ready", ready.status)
        assertNotNull(ready.request)
        assertEquals(2, ready.fileCount)
        assertEquals(768L, ready.totalBytes)

        // Download-only mode must not schedule
        val dlOnly = ShaderCacheSync.inspectPendingUpload("https://example.invalid", "download", rt, game, cacheDir)
        assertEquals("disabled_download", dlOnly.status)
        assertNull(dlOnly.request)

        // Marking both hashes uploaded makes repeat check return up_to_date
        val uploadedLog = File(FossilizeReplayer.rootDir(cacheDir), "record.uploaded")
        uploadedLog.writeText("${sha256(f1)}\n${sha256(f2)}\n")
        val done = ShaderCacheSync.inspectPendingUpload("https://example.invalid", "sync", rt, game, cacheDir)
        assertEquals("up_to_date", done.status)
        assertNull(done.request)
    }

    @Test
    fun `cancelled upload marks retryable without tripping circuit breaker`() {
        val rt = makeRuntime()
        val game = makeGame()
        val cacheRoot = tmp.newFolder("cache-cancel")
        val cacheDir = File(cacheRoot, "games/g1").apply { mkdirs() }
        val recordDir = FossilizeReplayer.recordDir(cacheDir).apply { mkdirs() }
        File(recordDir, "app_cache.1.foz").writeBytes(fakeFoz(21, 256))

        val pending = ShaderCacheSync.inspectPendingUpload("http://127.0.0.1:1", "sync", rt, game, cacheDir)
        val request = pending.request!!
        val cancelled = AtomicBoolean(true)

        val outcome =
            ShaderCacheSync.uploadDelta(
                request = request,
                requireUnmetered = false,
                isCancelled = { cancelled.get() },
            )
        assertEquals("cancelled", outcome.status)
        assertTrue(outcome.retryable)
        assertEquals(0, outcome.uploaded)

        // Circuit breaker must NOT have been tripped by local cancellation
        val next = ShaderCacheSync.inspectPendingUpload("http://127.0.0.1:1", "sync", rt, game, cacheDir)
        assertEquals("ready", next.status)
        assertNotNull(next.request)
    }

    @Test
    fun `500 server error marks retryable while 503 explicit shutdown does not`() {
        var codeToReturn = 500
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            ex.requestBody.readBytes()
            ex.sendResponseHeaders(codeToReturn, -1)
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val rt = makeRuntime()
            val game = makeGame()

            val cache500 = tmp.newFolder("cache-500")
            FossilizeReplayer.recordDir(cache500).apply { mkdirs() }
                .let { File(it, "app_cache.1.foz").writeBytes(fakeFoz(31, 256)) }
            val r500 = ShaderCacheSync.uploadDelta(baseUrl, "sync", rt, game, cache500, requireUnmetered = false)
            assertEquals("retry", r500.status)
            assertTrue(r500.retryable)

            codeToReturn = 503
            val cache503 = tmp.newFolder("cache-503")
            FossilizeReplayer.recordDir(cache503).apply { mkdirs() }
                .let { File(it, "app_cache.1.foz").writeBytes(fakeFoz(32, 256)) }
            val r503 = ShaderCacheSync.uploadDelta(baseUrl, "sync", rt, game, cache503, requireUnmetered = false)
            assertEquals("done", r503.status)
            assertFalse(r503.retryable)
        } finally {
            server.stop(0)
        }
    }

    private fun sync(
        cache: FakeCache,
        cacheDir: File,
        keys: Map<String, ByteArray> = trusted,
        metered: Boolean = false,
        nowMs: Long = 1_000_000L,
        isCancelled: () -> Boolean = { false },
        onStart: () -> Unit = {},
    ) = ShaderCacheSync.syncBeforeLaunch(
        baseUrl = cache.baseUrl,
        mode = "download",
        runtime = makeRuntime(),
        game = makeGame(gameSha),
        cacheDir = cacheDir,
        sessionEnv = emptyMap(),
        nowMs = nowMs,
        onStart = onStart,
        trustedPublicKeys = keys,
        isMetered = { metered },
        isCancelled = isCancelled,
    )

    @Test
    fun `signedPayload matches the canonical contract and an external openssl signature`() {
        val sha = "6b86b273ff34fce19d6b804eff5a3f5747ada4eaa22f1d49c01e52ddb7875b4b"
        val expected = "amphora-foz-v1\n$bucket\n$gameSha\n$sha\n1107222\n$updatedAt"
        val payload = ShaderCacheSync.signedPayload(bucket, gameSha, sha, 1107222L, updatedAt)
        assertEquals(expected, payload.toString(Charsets.UTF_8))
        // Same payload signed by `openssl pkeyutl -sign -rawin` (see Ed25519VerifierTest).
        val meta =
            ShaderCacheSync.RemotePoolMeta(
                sha256 = sha,
                size = 1107222L,
                updatedAt = updatedAt,
                keyId = "openssl",
                signature =
                "fac7498cf747ba61f23b2932a748f1b144e634330786638f1532f3348245ddec" +
                    "c2167fd19099ca6fb0bdb34e6417f45a2e98a36be2232dc101abf6d0a8a71100",
            )
        val keys = mapOf("openssl" to hex("facced66a5d3675ee87445e7d6d3a985bb11f40234fd5ea1e736732e0a2831a2"))
        assertNull(ShaderCacheSync.verifyMeta(meta, bucket, gameSha, keys))
        assertEquals("bad_signature", ShaderCacheSync.verifyMeta(meta, "dxvk2", gameSha, keys))
        assertEquals("bad_signature", ShaderCacheSync.verifyMeta(meta.copy(size = 1107223L), bucket, gameSha, keys))
    }

    @Test
    fun `production key map is embedded and rejects test-signed pools`() {
        val key = ShaderCacheSync.TRUSTED_PUBLIC_KEYS.getValue("amphora-cache-2026-12")
        assertEquals(
            "2261e632cf66018879451922133bc3248a77cd47f8f13231d3995ec47ecdc8bb",
            key.joinToString("") {
                "%02x".format(it)
            },
        )
        val foz = fakeFoz(40, 256)
        FakeCache(signedMeta(foz, keyId = "amphora-cache-2026-12"), foz).use { cache ->
            val cacheDir = tmp.newFolder("cache-prod-key")
            val r = sync(cache, cacheDir, keys = ShaderCacheSync.TRUSTED_PUBLIC_KEYS)
            assertEquals("rejected_bad_signature", r.status)
            assertEquals(0, cache.fozGets.get())
        }
    }

    @Test
    fun `valid signed pool is accepted and replaced pools stay verified`() {
        val foz = fakeFoz(41, 256)
        FakeCache(signedMeta(foz), foz).use { cache ->
            val cacheDir = tmp.newFolder("cache-valid")
            val r = sync(cache, cacheDir)
            assertEquals("downloaded", r.status)
            assertEquals(sha256(foz), r.sha256)
            assertArrayEquals(foz, cloudFoz(cacheDir).readBytes())
            assertEquals(testKeyId, File(FossilizeReplayer.poolDir(cacheDir), "cloud.keyid").readText())
            assertEquals(1, cache.fozGets.get())
        }
    }

    @Test
    fun `a signed but older pool is rejected as a rollback while a newer one replaces`() {
        val fozOld = fakeFoz(50, 256)
        val fozInstalled = fakeFoz(51, 320)
        val fozNewer = fakeFoz(52, 384)
        val tInstalled = "2026-12-03T00:00:00Z"
        val tOlder = "2026-12-01T00:00:00Z"
        val tNewer = "2026-12-04T00:00:00Z"
        FakeCache(signedMeta(fozInstalled, metaUpdatedAt = tInstalled), fozInstalled).use { cache ->
            val cacheDir = tmp.newFolder("cache-rollback")
            assertEquals("downloaded", sync(cache, cacheDir, nowMs = 1_000_000L).status)
            assertArrayEquals(fozInstalled, cloudFoz(cacheDir).readBytes())
            val updatedAtFile = File(FossilizeReplayer.poolDir(cacheDir), "cloud.updated_at")
            assertEquals("the verified meta's updatedAt is persisted", tInstalled, updatedAtFile.readText())

            // A validly-signed but strictly older meta is a rollback: rejected
            // before any .foz request, the installed pool untouched.
            cache.meta = signedMeta(fozOld, metaUpdatedAt = tOlder)
            cache.foz = fozOld
            val rejected = sync(cache, cacheDir, nowMs = 1_000_000L + 7L * 60L * 60L * 1000L)
            assertEquals("rollback_rejected", rejected.status)
            assertFalse(rejected.downloaded)
            assertEquals(1, cache.fozGets.get())
            assertArrayEquals(fozInstalled, cloudFoz(cacheDir).readBytes())
            assertEquals(tInstalled, updatedAtFile.readText())

            // A newer updatedAt is accepted and replaces the pool.
            cache.meta = signedMeta(fozNewer, metaUpdatedAt = tNewer)
            cache.foz = fozNewer
            assertEquals(
                "downloaded",
                sync(cache, cacheDir, nowMs = 1_000_000L + 7L * 60L * 60L * 1000L + 1L).status,
            )
            assertArrayEquals(fozNewer, cloudFoz(cacheDir).readBytes())
            assertEquals(tNewer, updatedAtFile.readText())
        }
    }

    @Test
    fun `an equal updatedAt with a different sha is not a rollback`() {
        val fozInstalled = fakeFoz(53, 256)
        val fozSameStamp = fakeFoz(54, 320)
        FakeCache(signedMeta(fozInstalled), fozInstalled).use { cache ->
            val cacheDir = tmp.newFolder("cache-rollback-equal")
            assertEquals("downloaded", sync(cache, cacheDir, nowMs = 1_000_000L).status)

            cache.meta = signedMeta(fozSameStamp)
            cache.foz = fozSameStamp
            assertEquals(
                "downloaded",
                sync(cache, cacheDir, nowMs = 1_000_000L + 7L * 60L * 60L * 1000L).status,
            )
            assertArrayEquals(fozSameStamp, cloudFoz(cacheDir).readBytes())
        }
    }

    @Test
    fun `a blank or unparseable remote updatedAt is rejected fail-closed once a pool is installed`() {
        val fozInstalled = fakeFoz(55, 256)
        val fozReplacement = fakeFoz(56, 320)
        val tInstalled = "2026-12-03T00:00:00Z"
        FakeCache(signedMeta(fozInstalled, metaUpdatedAt = tInstalled), fozInstalled).use { cache ->
            val cacheDir = tmp.newFolder("cache-rollback-blank")
            assertEquals("downloaded", sync(cache, cacheDir, nowMs = 1_000_000L).status)
            val updatedAtFile = File(FossilizeReplayer.poolDir(cacheDir), "cloud.updated_at")
            cache.foz = fozReplacement
            for ((i, stamp) in listOf("", "yesterday", "2026-12-04").withIndex()) {
                cache.meta = signedMeta(fozReplacement, metaUpdatedAt = stamp)
                val r = sync(cache, cacheDir, nowMs = 1_000_000L + (i + 1) * 7L * 60L * 60L * 1000L)
                assertEquals("updatedAt='$stamp'", "rollback_rejected", r.status)
                assertArrayEquals(fozInstalled, cloudFoz(cacheDir).readBytes())
                assertEquals(tInstalled, updatedAtFile.readText())
            }
            assertEquals(1, cache.fozGets.get())
        }
    }

    @Test
    fun `a first pool with a blank updatedAt installs without arming a bogus rollback stamp`() {
        val foz = fakeFoz(57, 256)
        FakeCache(signedMeta(foz, metaUpdatedAt = ""), foz).use { cache ->
            val cacheDir = tmp.newFolder("cache-blank-first")
            assertEquals("downloaded", sync(cache, cacheDir).status)
            assertFalse(File(FossilizeReplayer.poolDir(cacheDir), "cloud.updated_at").exists())
        }
    }

    @Test
    fun `updatedAt with a numeric offset is compared by instant`() {
        val fozInstalled = fakeFoz(58, 256)
        val fozOlder = fakeFoz(59, 320)
        val fozNewer = fakeFoz(60, 384)
        val day = 7L * 60L * 60L * 1000L
        FakeCache(signedMeta(fozInstalled, metaUpdatedAt = "2026-12-03T00:00:00+00:00"), fozInstalled).use { cache ->
            val cacheDir = tmp.newFolder("cache-rollback-offset")
            assertEquals("downloaded", sync(cache, cacheDir, nowMs = 1_000_000L).status)

            // 2026-12-03T07:00+08:00 is 2026-12-02T23:00Z: older than the installed pool.
            cache.meta = signedMeta(fozOlder, metaUpdatedAt = "2026-12-03T07:00:00+08:00")
            cache.foz = fozOlder
            assertEquals("rollback_rejected", sync(cache, cacheDir, nowMs = 1_000_000L + day).status)

            cache.meta = signedMeta(fozNewer, metaUpdatedAt = "2026-12-04T00:00:00.000Z")
            cache.foz = fozNewer
            assertEquals("downloaded", sync(cache, cacheDir, nowMs = 1_000_000L + 2 * day).status)
            assertArrayEquals(fozNewer, cloudFoz(cacheDir).readBytes())
        }
    }

    @Test
    fun `a foz streamed in chunks shorter than its header passes the magic check`() {
        val foz = fakeFoz(61, 256)
        FakeCache(signedMeta(foz), foz, fozChunk = 5).use { cache ->
            val cacheDir = tmp.newFolder("cache-short-reads")
            assertEquals("downloaded", sync(cache, cacheDir).status)
            assertArrayEquals(foz, cloudFoz(cacheDir).readBytes())
        }
    }

    @Test
    fun `a pool whose install rename fails is never copied over the live one`() {
        val foz = fakeFoz(62, 256)
        FakeCache(signedMeta(foz), foz).use { cache ->
            val cacheRoot = tmp.newFolder("cache-install-failed")
            val cacheDir = File(cacheRoot, "games/g1")
            val pool = FossilizeReplayer.poolDir(cacheDir).apply { mkdirs() }
            // A non-empty directory in the way makes the same-directory rename fail.
            File(pool, "cloud.foz/blocker").apply { parentFile?.mkdirs() }.writeText("x")
            File(pool, "cloud.keyid").writeText(testKeyId)
            val r = sync(cache, cacheDir)
            assertEquals("install_failed", r.status)
            assertTrue(File(pool, "cloud.foz/blocker").isFile)
            assertTrue(pool.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
            assertFalse(File(pool, "cloud.sha256").exists())
            assertFalse(
                "a local failure does not trip the circuit",
                File(cacheRoot, "shader_cloud_circuit.txt").exists(),
            )
        }
    }

    @Test
    fun `cancellation while the meta response is read skips the result`() {
        val foz = fakeFoz(63, 256)
        val cancelled = AtomicBoolean(false)
        FakeCache(signedMeta(foz), foz, onMeta = { cancelled.set(true) }).use { cache ->
            val cacheRoot = tmp.newFolder("cache-meta-cancel")
            val cacheDir = File(cacheRoot, "games/g1")
            // An installed, up-to-date pool: reading the meta through would mark it checked.
            val pool = FossilizeReplayer.poolDir(cacheDir).apply { mkdirs() }
            File(pool, "cloud.foz").writeBytes(foz)
            File(pool, "cloud.sha256").writeText(sha256(foz))
            File(pool, "cloud.keyid").writeText(testKeyId)
            val r = sync(cache, cacheDir, isCancelled = { cancelled.get() })
            assertEquals("cancelled", r.status)
            assertEquals(0, cache.fozGets.get())
            assertFalse(File(FossilizeReplayer.poolDir(cacheDir), "cloud.checked").exists())
            assertFalse(File(cacheRoot, "shader_cloud_circuit.txt").exists())
        }
    }

    @Test
    fun `a cloud pool verified by a missing, empty or no longer trusted key is purged`() {
        for ((i, keyId) in listOf(null, "", "  ", "retired-key").withIndex()) {
            val cacheDir = tmp.newFolder("cache-untrusted-$i")
            val pool = FossilizeReplayer.poolDir(cacheDir).apply { mkdirs() }
            File(pool, "cloud.foz").writeBytes(fakeFoz(64, 256))
            File(pool, "cloud.updated_at").writeText(updatedAt)
            keyId?.let { File(pool, "cloud.keyid").writeText(it) }
            ShaderCacheSync.syncBeforeLaunch(
                null,
                "off",
                makeRuntime(),
                makeGame(),
                cacheDir,
                emptyMap(),
                trustedPublicKeys = trusted,
            )
            assertFalse("keyId=$keyId", File(pool, "cloud.foz").exists())
            assertFalse("keyId=$keyId", File(pool, "cloud.keyid").exists())
            assertFalse("keyId=$keyId", File(pool, "cloud.updated_at").exists())
        }
        val cacheDir = tmp.newFolder("cache-trusted")
        val pool = FossilizeReplayer.poolDir(cacheDir).apply { mkdirs() }
        File(pool, "cloud.foz").writeBytes(fakeFoz(65, 256))
        File(pool, "cloud.keyid").writeText(testKeyId)
        ShaderCacheSync.syncBeforeLaunch(
            null,
            "off",
            makeRuntime(),
            makeGame(),
            cacheDir,
            emptyMap(),
            trustedPublicKeys = trusted,
        )
        assertTrue(File(pool, "cloud.foz").exists())
    }

    @Test
    fun `tampered meta, missing signature and unknown keyId are rejected before any foz request`() {
        val foz = fakeFoz(42, 256)
        val other = fakeFoz(43, 320)
        val cases =
            listOf(
                // Publisher signed a different sha256 / size than the meta now advertises.
                signedMeta(foz, signedSha = sha256(other)) to "rejected_bad_signature",
                signedMeta(foz, signedSize = 257L) to "rejected_bad_signature",
                signedMeta(foz).replace(updatedAt, "2026-12-06T08:00:00.000Z") to "rejected_bad_signature",
                signedMeta(foz).replace(Regex(""""signature":"[0-9a-f]{2}""")) { """"signature":"00""" } to
                    "rejected_bad_signature",
                signedMeta(foz).replace(Regex(""""signature":"[0-9a-f]+"""")) { """"signature":"ABCD"""" } to
                    "rejected_malformed_signature",
                signedMeta(foz, withSignature = false) to "rejected_unsigned",
                signedMeta(foz, keyId = "attacker-key") to "rejected_untrusted_key",
                signedMeta(foz, keyId = null) to "rejected_untrusted_key",
            )
        for ((i, case) in cases.withIndex()) {
            val (meta, expected) = case
            FakeCache(meta, foz).use { cache ->
                val cacheDir = tmp.newFolder("cache-reject-$i")
                val r = sync(cache, cacheDir)
                assertEquals(meta, expected, r.status)
                assertFalse(r.downloaded)
                assertEquals(1, cache.metaGets.get())
                assertEquals(0, cache.fozGets.get())
                assertFalse(cloudFoz(cacheDir).exists())
                assertFalse(File(FossilizeReplayer.poolDir(cacheDir), "cloud.checked").exists())
            }
        }
    }

    @Test
    fun `tampered foz bytes fail post-download sha256 check and never reach the pool`() {
        val foz = fakeFoz(44, 256)
        val tampered = foz.copyOf().also { it[200] = (it[200] + 1).toByte() }
        FakeCache(signedMeta(foz), tampered).use { cache ->
            val cacheDir = tmp.newFolder("cache-tampered-foz")
            val r = sync(cache, cacheDir)
            assertEquals("download_failed", r.status)
            assertEquals(1, cache.fozGets.get())
            assertFalse(cloudFoz(cacheDir).exists())
            assertTrue(
                FossilizeReplayer.poolDir(cacheDir).listFiles().orEmpty().none {
                    it.name.startsWith("cloud.foz")
                },
            )

            // Same sha256 prefix but truncated/extended body is rejected by the signed size too.
            cache.foz = foz + fakeFoz(1, 64)
            assertEquals("download_failed", sync(cache, cacheDir).status)
            assertFalse(cloudFoz(cacheDir).exists())
        }
    }

    @Test
    fun `metered network skips pools above 4 MiB with zero foz requests`() {
        val big = fakeFoz(45, (ShaderCacheSync.METERED_DOWNLOAD_CAP_BYTES + 1).toInt())
        FakeCache(signedMeta(big), big).use { cache ->
            val cacheDir = tmp.newFolder("cache-metered")
            var started = 0
            val r = sync(cache, cacheDir, metered = true, onStart = { started++ })
            assertEquals("metered", r.status)
            assertEquals(big.size.toLong(), r.bytes)
            assertEquals(0, started)
            assertEquals(0, cache.fozGets.get())
            assertFalse(cloudFoz(cacheDir).exists())

            // Not recorded as checked: the next unmetered launch downloads immediately.
            val r2 = sync(cache, cacheDir, metered = false, nowMs = 1_000_001L)
            assertEquals("downloaded", r2.status)
            assertEquals(1, cache.fozGets.get())
        }
        val small = fakeFoz(46, 512)
        FakeCache(signedMeta(small), small).use { cache ->
            assertEquals("downloaded", sync(cache, tmp.newFolder("cache-metered-small"), metered = true).status)
        }
    }

    @Test
    fun `cancellation aborts download cleanly without tripping the circuit breaker`() {
        val foz = fakeFoz(47, 256 * 1024)
        FakeCache(signedMeta(foz), foz).use { cache ->
            val cacheRoot = tmp.newFolder("cache-sync-cancel")
            val cacheDir = File(cacheRoot, "games/g1").apply { mkdirs() }
            var cancelled = false
            val r = sync(cache, cacheDir, isCancelled = { cancelled }, onStart = { cancelled = true })
            assertEquals("cancelled", r.status)
            assertFalse(
                FossilizeReplayer.poolDir(cacheDir).listFiles().orEmpty().any {
                    it.name.startsWith("cloud.foz")
                },
            )
            assertFalse(File(cacheRoot, "shader_cloud_circuit.txt").exists())

            cancelled = false
            assertEquals("downloaded", sync(cache, cacheDir, onStart = {}).status)
        }
    }

    @Test
    fun `legacy unverified cloud foz is purged even when cloud mode is off`() {
        val cacheDir = tmp.newFolder("cache-legacy")
        val pool = FossilizeReplayer.poolDir(cacheDir).apply { mkdirs() }
        File(pool, "cloud.foz").writeBytes(fakeFoz(48, 256))
        File(pool, "cloud.sha256").writeText("x")
        File(pool, "cloud.checked").writeText("1")
        val local = File(pool, "sideloaded.foz").apply { writeBytes(fakeFoz(49, 256)) }
        val r = ShaderCacheSync.syncBeforeLaunch(null, "off", makeRuntime(), makeGame(), cacheDir, emptyMap())
        assertEquals("off", r.status)
        assertFalse(File(pool, "cloud.foz").exists())
        assertFalse(File(pool, "cloud.sha256").exists())
        assertFalse(File(pool, "cloud.checked").exists())
        assertTrue(local.exists())
    }

    @Test
    fun `jobIdFor is deterministic and stays in the reserved legacy range below API 34`() {
        val id1 = ShaderUploadJobService.jobIdFor("sf6-bench", namespaced = false)
        assertEquals(id1, ShaderUploadJobService.jobIdFor("sf6-bench", namespaced = false))
        val ids = (0 until 2000).map { ShaderUploadJobService.jobIdFor("game-$it", namespaced = false) }
        for (id in ids + id1) {
            assertEquals(ShaderUploadJobService.LEGACY_JOB_ID_BASE, id and 0xFFFF_0000.toInt())
            assertTrue(id in 0x414D_0000..0x414D_FFFF)
        }
        assertTrue("legacy ids should spread across the 16-bit range", ids.toSet().size > 1950)
        val namespaced = ShaderUploadJobService.jobIdFor("sf6-bench", namespaced = true)
        assertEquals(namespaced, ShaderUploadJobService.jobIdFor("sf6-bench", namespaced = true))
        assertEquals(id1, ShaderUploadJobService.LEGACY_JOB_ID_BASE or (namespaced and 0xFFFF))
    }

    @Test
    fun `deduplicateRecordedFoz drops byte-identical copies while keeping distinct and invalid files`() {
        val cacheDir = tmp.newFolder("cache-dedup")
        val recordDir = FossilizeReplayer.recordDir(cacheDir).apply { mkdirs() }
        val fozA = fakeFoz(70, 256)
        val fozB = fakeFoz(71, 320)
        val keepA = File(recordDir, "app_cache.1.foz").apply { writeBytes(fozA) }
        val dupA = File(recordDir, "app_cache.2.foz").apply { writeBytes(fozA) }
        val keepB = File(recordDir, "app_cache.3.foz").apply { writeBytes(fozB) }
        val corrupt1 = File(recordDir, "corrupt.1.foz").apply { writeBytes(ByteArray(128)) }
        val corrupt2 = File(recordDir, "corrupt.2.foz").apply { writeBytes(ByteArray(128)) }

        // Deduplication runs on syncBeforeLaunch even when cloud mode is off.
        val r = ShaderCacheSync.syncBeforeLaunch(null, "off", makeRuntime(), makeGame(), cacheDir, emptyMap())
        assertEquals("off", r.status)
        assertTrue(keepA.exists())
        assertFalse(dupA.exists())
        assertTrue(keepB.exists())
        assertTrue(corrupt1.exists())
        assertTrue(corrupt2.exists())
    }

    @Test
    fun `superseded recordings are pruned only after a verified pool exceeds the safety margin`() {
        val fozUploaded = fakeFoz(80, 256)
        val fozLegacy = fakeFoz(81, 256)
        val fozUnuploaded = fakeFoz(82, 256)
        val poolV1 = fakeFoz(83, 512)
        val poolV2 = fakeFoz(84, 640)
        // JDK HttpServer populates the HTTP Date header from wall-clock UTC time.
        val nowUtc = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        val withinMarginUpdatedAt = nowUtc.plusSeconds(10L * 60L).toString()
        val afterMarginUpdatedAt = nowUtc.plusSeconds(6L * 3600L).toString()

        var currentPool = poolV1
        var currentMeta = signedMeta(poolV1, metaUpdatedAt = withinMarginUpdatedAt)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/foz/dxvk3-vkd3d3/") { ex ->
            val p = ex.requestURI.path
            when {
                p.endsWith("/submit") -> {
                    ex.requestBody.readBytes()
                    val resp = """{"status":"accepted"}""".toByteArray()
                    ex.sendResponseHeaders(202, resp.size.toLong())
                    ex.responseBody.use { it.write(resp) }
                }
                p.endsWith(".meta.json") -> {
                    val body = currentMeta.toByteArray()
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                p.endsWith(".foz") -> {
                    ex.sendResponseHeaders(200, currentPool.size.toLong())
                    ex.responseBody.use { it.write(currentPool) }
                }
                else -> ex.sendResponseHeaders(404, -1)
            }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val rt = makeRuntime()
            val game = makeGame(gameSha)
            val cacheDir = tmp.newFolder("cache-prune")
            val recordDir = FossilizeReplayer.recordDir(cacheDir).apply { mkdirs() }
            val uploadedFile = File(recordDir, "app_cache.1.foz").apply { writeBytes(fozUploaded) }
            val legacyFile = File(recordDir, "app_cache.2.foz").apply { writeBytes(fozLegacy) }
            val sameAsPoolFile = File(recordDir, "app_cache.4.foz").apply { writeBytes(poolV1) }

            // Seed a legacy timestamp-less line for fozLegacy in record.uploaded.
            File(FossilizeReplayer.rootDir(cacheDir), "record.uploaded").writeText("${sha256(fozLegacy)}\n")

            // Upload fozUploaded and sameAsPoolFile (server Date ~ nowUtc); legacyFile is skipped.
            val up = ShaderCacheSync.uploadDelta(baseUrl, "sync", rt, game, cacheDir, requireUnmetered = false)
            assertEquals(2, up.uploaded)

            // Add a brand-new recording that has never been uploaded.
            val unuploadedFile = File(recordDir, "app_cache.3.foz").apply { writeBytes(fozUnuploaded) }

            // 1. Sync poolV1 (updatedAt = now + 10m < 15m margin):
            //    - sameAsPoolFile is pruned immediately (exact sha match with cloud.foz)
            //    - uploadedFile stays (within 15m safety margin)
            //    - legacyFile and unuploadedFile stay
            val s1 =
                ShaderCacheSync.syncBeforeLaunch(
                    baseUrl = baseUrl,
                    mode = "sync",
                    runtime = rt,
                    game = game,
                    cacheDir = cacheDir,
                    sessionEnv = emptyMap(),
                    nowMs = 1_000_000L,
                    trustedPublicKeys = trusted,
                )
            assertEquals("downloaded", s1.status)
            assertFalse("byte-identical to pool is pruned immediately", sameAsPoolFile.exists())
            assertTrue("within 15m safety margin must not be pruned yet", uploadedFile.exists())
            assertTrue("legacy hash-only entry must never be time-pruned", legacyFile.exists())
            assertTrue("unuploaded recording must never be pruned", unuploadedFile.exists())

            // 2. After TTL, sync poolV2 (updatedAt = now + 6h >= 15m margin):
            //    - uploadedFile is now provably merged and pruned
            //    - legacyFile and unuploadedFile remain safe
            currentPool = poolV2
            currentMeta = signedMeta(poolV2, metaUpdatedAt = afterMarginUpdatedAt)
            val s2 =
                ShaderCacheSync.syncBeforeLaunch(
                    baseUrl = baseUrl,
                    mode = "sync",
                    runtime = rt,
                    game = game,
                    cacheDir = cacheDir,
                    sessionEnv = emptyMap(),
                    nowMs = 1_000_000L + 7L * 60L * 60L * 1000L,
                    trustedPublicKeys = trusted,
                )
            assertEquals("downloaded", s2.status)
            assertFalse("uploaded recording superseded by newer pool is pruned", uploadedFile.exists())
            assertTrue("legacy hash-only entry still preserved", legacyFile.exists())
            assertTrue("unuploaded recording still preserved", unuploadedFile.exists())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `non-ASCII exe and device names are sanitized without tripping the circuit breaker`() {
        assertEquals("game.exe", ShaderCacheSync.sanitizeHeaderValue("中文游戏game.exe"))
        assertNull(ShaderCacheSync.sanitizeHeaderValue("纯中文\u0000\n"))
        assertEquals("Lenovo TB321FU", ShaderCacheSync.sanitizeHeaderValue("Lenovo\u0007 TB321FU"))

        var receivedExe: String? = null
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            receivedExe = ex.requestHeaders.getFirst("X-Amphora-Exe")
            ex.requestBody.use { it.readBytes() }
            val resp = """{"status":"accepted"}""".toByteArray()
            ex.sendResponseHeaders(202, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val rt = makeRuntime()
            val cjkGame = makeGame().copy(exePath = "/sdcard/Games/黑神话/悟空Demo.exe")
            val cacheDir = tmp.newFolder("cache-cjk")
            val recordDir = FossilizeReplayer.recordDir(cacheDir).apply { mkdirs() }
            File(recordDir, "app_cache.1.foz").writeBytes(fakeFoz(4, 192))

            val res = ShaderCacheSync.uploadDelta(baseUrl, "sync", rt, cjkGame, cacheDir, requireUnmetered = false)
            assertEquals(1, res.uploaded)
            assertEquals("Demo.exe", receivedExe)
            assertFalse(
                "sanitized upload must never trip circuit breaker",
                File(cacheDir.parentFile, "shader_cloud_circuit.txt").exists(),
            )
        } finally {
            server.stop(0)
        }
    }
}
