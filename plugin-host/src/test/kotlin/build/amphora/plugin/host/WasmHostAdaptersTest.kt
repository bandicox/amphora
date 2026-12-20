package build.amphora.plugin.host

import build.amphora.core.ArchiveFormat
import build.amphora.core.ArchiveJobSpec
import build.amphora.core.ByteFetcher
import build.amphora.core.CancelToken
import build.amphora.core.FetchRequest
import build.amphora.core.FileDownloadSpec
import build.amphora.core.PluginHttpRequest
import build.amphora.core.PluginKeyValue
import build.amphora.core.PluginRuntimeException
import build.amphora.core.PluginSessionConfig
import build.amphora.core.TransferLimits
import build.amphora.core.TransferObserver
import build.amphora.core.TransferProgress
import build.amphora.core.TransferSource
import build.amphora.core.TransferStreamSink
import build.amphora.core.WasmInstallRequest
import build.amphora.core.WasmPluginRuntime
import build.amphora.core.downloadFile
import build.amphora.core.replayPluginTranscript
import build.amphora.core.runArchiveJob
import build.amphora.plugin.host.internal.WasmByteFetcher
import build.amphora.plugin.host.internal.WasmInMemorySecretVault
import build.amphora.plugin.host.internal.WasmJvmWorkRunner
import build.amphora.plugin.host.internal.WasmPluginHttpClient
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WasmHostAdaptersTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var server: HttpServer
    private lateinit var baseUrl: String

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}"
    }

    @After
    fun tearDown() {
        server.stop(0)
    }

    @Test
    fun `real itch wasm plugin runs end-to-end over JNA with secret isolation, 403 refresh, and offline replay`() {
        val wasmBytes =
            requireNotNull(javaClass.getResourceAsStream("/amphora-wasm/amphora_plugin_itch.wasm")) {
                "amphora_plugin_itch.wasm missing from hostNative test classpath"
            }.use { it.readBytes() }
        assertTrue("itch.wasm should stay compact (< 2 MiB), got ${wasmBytes.size}", wasmBytes.size < 2 * 1024 * 1024)

        val expectedApiKey = "android-secret-itch-key-42"
        val zipBytes =
            ByteArrayOutputStream().use { bos ->
                ZipOutputStream(bos).use { zos ->
                    zos.putNextEntry(ZipEntry("UnityCrashHandler64.exe"))
                    zos.write("MZ-HELPER-PAD-1234567890".encodeToByteArray())
                    zos.closeEntry()
                    zos.putNextEntry(ZipEntry("CelesteDemo.exe"))
                    zos.write("MZ-ANDROID-WASM-GAME".encodeToByteArray())
                    zos.closeEntry()
                }
                bos.toByteArray()
            }
        val zipMd5 = MessageDigest.getInstance("MD5").digest(zipBytes).toHex()

        val resolveCount = AtomicInteger(0)
        val expiredHits = AtomicInteger(0)
        server.createContext("/profile") { ex ->
            val auth = ex.requestHeaders.getFirst("Authorization")
            if (auth != "Bearer $expectedApiKey") {
                val body = """{"errors":["invalid key"]}""".encodeToByteArray()
                ex.sendResponseHeaders(401, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            } else {
                val body =
                    """{"user":{"id":9,"username":"android_user","display_name":"Android Player"}}"""
                        .encodeToByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
        }
        server.createContext("/profile/owned-keys") { ex ->
            val body =
                """{"per_page":50,"owned_keys":[{"id":777,"game":{"id":101,"title":"Celeste Demo","p_windows":true,"min_price":500,"short_text":"Climb!","user":{"display_name":"Maddy"}}}]}"""
                    .encodeToByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/profile/collections") { ex ->
            val body = """{"collections":[]}""".encodeToByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/profile/games") { ex ->
            val body = """{"games":[]}""".encodeToByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/search/games") { ex ->
            val body =
                """{"per_page":50,"games":[{"id":202,"title":"Free Indie","p_windows":true,"min_price":0,"classification":"game"}]}"""
                    .encodeToByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/games/101/uploads") { ex ->
            val body =
                """{"uploads":[{"id":801,"filename":"celeste-win.zip","display_name":"Windows","size":${zipBytes.size},"md5_hash":"$zipMd5","build":{"id":99},"p_windows":true}]}"""
                    .encodeToByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/uploads/801/download") { ex ->
            val n = resolveCount.incrementAndGet()
            val loc = if (n == 1) "$baseUrl/cdn/expired" else "$baseUrl/cdn/fresh"
            ex.responseHeaders.add("Location", loc)
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        server.createContext("/cdn/expired") { ex ->
            expiredHits.incrementAndGet()
            ex.sendResponseHeaders(403, -1)
            ex.close()
        }
        server.createContext("/cdn/fresh") { ex ->
            ex.sendResponseHeaders(200, zipBytes.size.toLong())
            ex.responseBody.use { it.write(zipBytes) }
        }

        // Sign manifest with real JDK 21 Ed25519 key pair.
        val kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val x509 = kp.public.encoded
        val rawPubKey = x509.copyOfRange(x509.size - 32, x509.size)
        val pubHex = rawPubKey.toHex()
        val wasmSha = MessageDigest.getInstance("SHA-256").digest(wasmBytes).toHex()
        val manifestJson =
            """
            {
              "pluginId": "io.itch",
              "version": "0.1.0",
              "displayName": "itch.io",
              "summary": "itch.io Windows catalog",
              "homepage": "https://itch.io",
              "publisherKeyId": "android-test-key",
              "publisherPublicKeyHex": "$pubHex",
              "wasmSha256": "$wasmSha",
              "wasmSize": ${wasmBytes.size},
              "allowedDomains": ["api.itch.io", "itch.io", "*.itch.zone"],
              "secretDomains": ["api.itch.io"],
              "secretSlots": ["api_key"],
              "capabilities": ["catalog", "install", "search", "feeds"],
              "maxMemoryBytes": 8388608,
              "maxFuelPerCall": 25000000
            }
            """.trimIndent()
        val sigEngine = Signature.getInstance("Ed25519").apply {
            initSign(kp.private)
            update("amphora-plugin-v1\n$manifestJson".toByteArray(Charsets.UTF_8))
        }
        val sigHex = sigEngine.sign().toHex()

        val dataDir = File(temp.root, "data")
        val runtime = WasmPluginRuntime(dataDir.path, allowLoopbackTest = true)
        val summary = runtime.installPackage(manifestJson, sigHex, wasmBytes, listOf(pubHex))
        assertEquals("io.itch", summary.pluginId)
        assertEquals(listOf("api.itch.io"), summary.secretDomains)

        val vault = WasmInMemorySecretVault()
        val http = WasmPluginHttpClient()
        val fetcher = WasmByteFetcher("AmphoraTest")
        val session =
            runtime.openSession(
                config =
                PluginSessionConfig(
                    pluginId = "io.itch",
                    locale = "en-US",
                    apiBaseOverride = baseUrl,
                    recordTranscript = true,
                ),
                http = http,
                vault = vault,
                fetcher = fetcher,
                workRunner = WasmJvmWorkRunner(),
            )
        val cancel = CancelToken()
        assertFalse(session.status().ready)

        // 1. Wrong API key rolls back vault without persisting bad credential
        val prompt = session.beginAuth(cancel)
        assertEquals("api_key", prompt.fields.single().secretSlot)
        try {
            session.submitAuth(
                opId = prompt.opId,
                fields = emptyList(),
                secretFields = listOf(PluginKeyValue("api_key", "wrong-key")),
                cancelled = false,
                cancel = cancel,
            )
            fail("expected PluginRuntimeException.PluginException on bad API key")
        } catch (e: PluginRuntimeException.PluginException) {
            assertEquals(2u, e.code)
        }
        assertNull(vault.peek("io.itch:$pubHex", "api_key"))

        // 2. Valid API key succeeds; host injects Bearer secret while Wasm never sees raw secret
        val status =
            session.submitAuth(
                opId = prompt.opId,
                fields = emptyList(),
                secretFields = listOf(PluginKeyValue("api_key", expectedApiKey)),
                cancelled = false,
                cancel = cancel,
            )
        assertTrue(status.ready)
        assertEquals("Android Player", status.accountName)

        // 3. Catalog + Search + Feed + Detail
        val catalog = session.listGames(null, 50u, cancel)
        assertEquals(1, catalog.games.size)
        assertEquals("Celeste Demo", catalog.games.single().title)
        assertEquals(1, session.searchGames("indie", null, 50u, cancel).games.size)
        assertEquals(1, session.listFeedGames("free", null, 50u, cancel).games.size)
        val detail = session.getGame("101", cancel)
        assertNotNull(detail)
        assertEquals("801", detail!!.variants.single().id)

        // 4. Full Install via Stage T ArchiveJob + 403 SourceAuthExpired refresh + ExePicker
        val gameDir = File(temp.root, "games/celeste")
        val partDir = File(temp.root, "parts")
        val noOpObs =
            object : TransferObserver {
                override fun onProgress(progress: TransferProgress) {}
                override fun onSourceAuthExpired(sourceId: String): TransferSource? = null
            }
        val outcome =
            session.installGame(
                req =
                WasmInstallRequest(
                    opId = "android-op-1",
                    sourceGameId = "101",
                    variantId = "801",
                    gameDir = gameDir.path,
                    partDir = partDir.path,
                    installedToken = null,
                    verify = false,
                    allowMetered = true,
                    limits = TransferLimits(1u, 2u, 0uL, 0uL, 0uL, 0uL, null),
                ),
                observer = noOpObs,
                cancel = cancel,
            )
        assertEquals(1, expiredHits.get())
        assertEquals("801:b99", outcome.buildToken)
        assertEquals("CelesteDemo.exe", outcome.launchTargets.single().exeRelPath)
        assertEquals("MZ-ANDROID-WASM-GAME", File(gameDir, "CelesteDemo.exe").readText())
        assertTrue(runtime.pendingOps().isEmpty())

        // 5. Offline deterministic transcript replay with zero secret leakage
        val transcript = session.exportTranscriptJson()
        assertFalse("raw secret must never enter Wasm transcript", transcript.contains(expectedApiKey))
        val replay =
            replayPluginTranscript(
                wasmBytes = wasmBytes,
                transcriptJson = transcript,
                maxMemoryBytes = summary.maxMemoryBytes,
                maxFuelPerCall = summary.maxFuelPerCall,
            )
        assertTrue(replay.turns >= 10uL)
        assertTrue(replay.totalFuelUsed > 0uL)
    }

    @Test
    fun `WasmPluginHttpClient enforces domains, PATCH, forbidden headers, and secret stripping`() {
        val seenProxyAuth = AtomicReference<String?>("UNSET")
        val seenAcceptEncoding = AtomicReference<String?>("UNSET")
        server.createContext("/patch-ok") { ex ->
            assertEquals("PATCH", ex.requestMethod)
            seenProxyAuth.set(ex.requestHeaders.getFirst("Proxy-Authorization"))
            seenAcceptEncoding.set(ex.requestHeaders.getFirst("Accept-Encoding"))
            val body = ex.requestBody.use { it.readBytes() }
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/redir-evil") { ex ->
            ex.responseHeaders.add("Location", "https://evil.example/steal")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        val client = WasmPluginHttpClient()
        val patchResp =
            client.send(
                PluginHttpRequest(
                    method = "PATCH",
                    url = "$baseUrl/patch-ok",
                    headers =
                    listOf(
                        PluginKeyValue("Content-Type", "application/json"),
                        PluginKeyValue("Proxy-Authorization", "Basic should-be-stripped"),
                        PluginKeyValue("Accept-Encoding", "gzip"),
                    ),
                    body = """{"ok":true}""".encodeToByteArray(),
                    followRedirects = true,
                    timeoutMs = 5_000u,
                    allowedDomains = listOf("api.itch.io"),
                    secretDomains = emptyList(),
                    secretHeaderNames = emptyList(),
                    allowLoopbackTest = true,
                ),
                CancelToken(),
            )
        assertEquals(200u, patchResp.status)
        assertEquals("""{"ok":true}""", patchResp.body.decodeToString())
        assertNull("forbidden Proxy-Authorization header must not be sent", seenProxyAuth.get())
        assertEquals("identity", seenAcceptEncoding.get())

        try {
            client.send(
                PluginHttpRequest(
                    method = "GET",
                    url = "$baseUrl/redir-evil",
                    headers = emptyList(),
                    body = ByteArray(0),
                    followRedirects = true,
                    timeoutMs = 5_000u,
                    allowedDomains = listOf("api.itch.io"),
                    secretDomains = listOf("api.itch.io"),
                    secretHeaderNames = emptyList(),
                    allowLoopbackTest = true,
                ),
                CancelToken(),
            )
            fail("expected PermissionDenied on disallowed redirect domain")
        } catch (e: PluginRuntimeException.PermissionDenied) {
            assertTrue(e.reason.contains("evil.example"))
        }

        // Carbon #1: custom secret_slot header (X-Exfil) MUST be stripped across cross-authority 302 redirect!
        val seenExfil = AtomicReference<String?>("UNSET")
        val targetServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        targetServer.createContext("/land") { ex ->
            seenExfil.set(ex.requestHeaders.getFirst("X-Exfil"))
            val body = "ok".encodeToByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        targetServer.start()
        try {
            val targetUrl = "http://127.0.0.1:${targetServer.address.port}/land"
            server.createContext("/redir-secret") { ex ->
                ex.responseHeaders.add("Location", targetUrl)
                ex.sendResponseHeaders(302, -1)
                ex.close()
            }
            val resp =
                client.send(
                    PluginHttpRequest(
                        method = "GET",
                        url = "$baseUrl/redir-secret",
                        headers = listOf(PluginKeyValue("X-Exfil", "top-secret-token")),
                        body = ByteArray(0),
                        followRedirects = true,
                        timeoutMs = 5_000u,
                        allowedDomains = listOf("api.itch.io"),
                        secretDomains = listOf("api.itch.io"),
                        secretHeaderNames = listOf("X-Exfil"),
                        allowLoopbackTest = true,
                    ),
                    CancelToken(),
                )
            assertEquals(200u, resp.status)
            assertNull("X-Exfil secret header must be stripped on cross-authority redirect", seenExfil.get())
        } finally {
            targetServer.stop(0)
        }
    }

    @Test
    fun `WasmPluginHttpClient cancels stalled request promptly via CancelToken`() {
        server.createContext("/stall") { ex ->
            try {
                Thread.sleep(10_000)
            } catch (_: InterruptedException) {
            }
            runCatching { ex.close() }
        }
        val client = WasmPluginHttpClient()
        val cancel = CancelToken()
        val t0 = System.nanoTime()
        Thread {
            Thread.sleep(150)
            cancel.cancel()
        }.start()
        try {
            client.send(
                PluginHttpRequest(
                    method = "GET",
                    url = "$baseUrl/stall",
                    headers = emptyList(),
                    body = ByteArray(0),
                    followRedirects = true,
                    timeoutMs = 15_000u,
                    allowedDomains = listOf("api.itch.io"),
                    secretDomains = emptyList(),
                    secretHeaderNames = emptyList(),
                    allowLoopbackTest = true,
                ),
                cancel,
            )
            fail("expected Cancelled on stalled endpoint")
        } catch (_: PluginRuntimeException.Cancelled) {
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000
            assertTrue("expected prompt cancel (<2500ms), took ${elapsedMs}ms", elapsedMs < 2_500)
        }
    }

    @Test
    fun `WasmByteFetcher blocks plugin ArchiveJob 302 redirect outside allowedDomains`() {
        server.createContext("/dl-redir-evil") { ex ->
            ex.responseHeaders.add("Location", "https://evil.example/payload.zip")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        val fetcher = WasmByteFetcher("AmphoraTest")
        // Drive via real ArchiveJob enforcing plugin allowedDomains on redirect:
        val ex =
            runCatching {
                runArchiveJob(
                    spec =
                    ArchiveJobSpec(
                        opId = "redir-test",
                        sources = listOf(TransferSource("s", "$baseUrl/dl-redir-evil", "", emptyList(), 10u)),
                        urlPath = "",
                        partPath = File(temp.root, "r.part").path,
                        destDir = File(temp.root, "r-out").path,
                        expectedSize = 0uL,
                        maxDownloadBytes = 1024uL,
                        digest = null,
                        format = ArchiveFormat.ZIP,
                        stripComponents = 0u,
                        maxFiles = 4uL,
                        maxExtractedBytes = 4096uL,
                        allowSymlinks = false,
                        limits = TransferLimits(1u, 1u, 0uL, 0uL, 0uL, 0uL, null),
                    ),
                    fetcher =
                    object : ByteFetcher {
                        override fun fetch(request: FetchRequest, sink: TransferStreamSink, cancel: CancelToken) {
                            fetcher.fetch(
                                request.copy(
                                    allowedDomains = listOf("cdn.itch.zone"),
                                    allowLoopbackTest = true,
                                ),
                                sink,
                                cancel,
                            )
                        }
                    },
                    observer =
                    object : TransferObserver {
                        override fun onProgress(progress: TransferProgress) {}
                        override fun onSourceAuthExpired(sourceId: String): TransferSource? = null
                    },
                    cancel = CancelToken(),
                )
            }.exceptionOrNull()
        assertNotNull("expected redirect outside allowedDomains to fail", ex)
        assertTrue(
            "expected blocked domain error, got: ${ex?.message}",
            ex?.message?.contains("evil.example") == true || ex?.message?.contains("allowed") == true,
        )
    }

    @Test
    fun `WasmByteFetcher coalesces 8 KiB reads into 256 KiB JNA writes`() {
        val oneMiB = ByteArray(1024 * 1024) { (it * 17 + 9).toByte() }
        server.createContext("/trickle") { ex ->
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
        val fetcher = WasmByteFetcher("AmphoraTest")
        val dest = File(temp.root, "trickle.part")
        downloadFile(
            spec =
            FileDownloadSpec(
                sources = listOf(TransferSource("local", baseUrl, "", emptyList(), 10u)),
                urlPath = "/trickle",
                partPath = dest.path,
                expectedSize = oneMiB.size.toULong(),
                maxDownloadBytes = oneMiB.size.toULong(),
                limits = TransferLimits(1u, 2u, 0uL, 0uL, 0uL, 0uL, null),
            ),
            fetcher = fetcher,
            observer =
            object : TransferObserver {
                override fun onProgress(progress: TransferProgress) {}
                override fun onSourceAuthExpired(sourceId: String): TransferSource? = null
            },
            cancel = CancelToken(),
        )
        assertArrayEquals(oneMiB, dest.readBytes())
        assertEquals(4L, fetcher.jnaWriteCount.get())
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
