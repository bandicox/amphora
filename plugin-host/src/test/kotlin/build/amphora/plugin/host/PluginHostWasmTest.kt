package build.amphora.plugin.host

import build.amphora.core.PluginRuntimeException
import build.amphora.plugin.ArtworkKind
import build.amphora.plugin.Capability
import build.amphora.plugin.InstallState
import build.amphora.plugin.PluginError
import build.amphora.plugin.PluginException
import build.amphora.plugin.PluginInfo
import build.amphora.plugin.host.internal.HostEnvironment
import build.amphora.plugin.host.internal.PluginStore
import build.amphora.plugin.host.internal.WasmDownloadServiceController
import build.amphora.plugin.host.internal.WasmInMemorySecretVault
import build.amphora.plugin.host.internal.WasmPluginBackend
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginHostWasmTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var server: HttpServer
    private lateinit var baseUrl: String
    private lateinit var hostScope: CoroutineScope

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}"
        hostScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        hostScope.cancel()
        server.stop(0)
    }

    @Test
    fun `apkg bundle inspect, install, catalog, cover, game install, FGS, and remove work end-to-end`() = runBlocking {
        val expectedKey = "test-itch-secret-key"
        val coverBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x42)
        val gameZip = buildZip("Game/TestGame.exe" to "MZ-PLUGIN-HOST-WASM".toByteArray(Charsets.UTF_8))
        val zipMd5 = MessageDigest.getInstance("MD5").digest(gameZip).toHex()

        server.createContext("/profile/owned-keys") { ex ->
            if (ex.requestHeaders.getFirst("Authorization") != "Bearer $expectedKey") {
                ex.sendResponseHeaders(401, -1)
                ex.close()
                return@createContext
            }
            val body =
                """{"per_page":50,"owned_keys":[{"id":1,"game":{"id":101,"title":"Test Wasm Game","url":"$baseUrl/game/101","short_text":"Sample","cover_url":"$baseUrl/cover/101.png","p_windows":true,"user":{"display_name":"Indie Dev"}}}]}"""
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.createContext("/profile/collections") { ex ->
            val bytes = """{"collections":[]}""".toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.createContext("/profile/games") { ex ->
            val bytes = """{"games":[]}""".toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.createContext("/games/101/uploads") { ex ->
            val body =
                """{"uploads":[{"id":801,"display_name":"Windows ZIP","filename":"game.zip","size":${gameZip.size},"md5_hash":"$zipMd5","build":{"id":42},"p_windows":true}]}"""
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.createContext("/games/101") { ex ->
            val body =
                """{"game":{"id":101,"title":"Test Wasm Game","url":"$baseUrl/game/101","short_text":"Sample","cover_url":"$baseUrl/cover/101.png","p_windows":true,"user":{"display_name":"Indie Dev"}}}"""
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.createContext("/uploads/801/download") { ex ->
            ex.responseHeaders.add("Location", "$baseUrl/cdn/game.zip")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        server.createContext("/cdn/game.zip") { ex ->
            ex.sendResponseHeaders(200, gameZip.size.toLong())
            ex.responseBody.use { it.write(gameZip) }
        }
        server.createContext("/cover/101.png") { ex ->
            ex.sendResponseHeaders(200, coverBytes.size.toLong())
            ex.responseBody.use { it.write(coverBytes) }
        }

        val (apkgBytes, pubHex) = buildSignedItchApkg()
        val vault = WasmInMemorySecretVault()
        vault.setSecret("io.itch:$pubHex", "api_key", expectedKey)

        val serviceEvents = CopyOnWriteArrayList<Int>()
        val serviceController =
            object : WasmDownloadServiceController {
                override fun update(activeCount: Int, title: String?, bytesDone: Long, bytesTotal: Long) {
                    serviceEvents += activeCount
                }
            }
        val library = FakeLibrary()
        val dataDir = temp.newFolder("plugin-host-data")
        val gamesRoot = temp.newFolder("games")
        val host =
            PluginHost(
                packages = FakePackages(),
                connector = FakeConnector(emptyMap()),
                library = library,
                store = PluginStore(File(dataDir, "plugin-host")),
                defaultGamesRoot = gamesRoot,
                hostPackage = "build.amphora.test",
                env = HostEnvironment(callingUid = { 0 }, locale = { "en-US" }),
                scope = hostScope,
                io = Dispatchers.IO,
                setExecutable = { _, _, _ -> null },
                wasmBackend =
                WasmPluginBackend(
                    rootDir = File(dataDir, "wasm"),
                    vaultFactory = { vault },
                    allowLoopbackTest = true,
                    apiBaseOverride = baseUrl,
                ),
                downloadService = serviceController,
            )

        // 1. Inspect bundle without mutating installed list; reject tampered bundles
        val inspected = host.inspectWasmBundle(apkgBytes)
        assertEquals("io.itch", inspected.pluginId)
        assertEquals(pubHex, inspected.publisherPublicKeyHex)
        assertFalse(inspected.allowSecretRead)
        assertTrue(host.plugins.value.isEmpty())

        val tampered = apkgBytes.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x55).toByte() }
        try {
            host.inspectWasmBundle(tampered)
            fail("expected tampered .apkg to be rejected")
        } catch (e: PluginException) {
            assertEquals(PluginError.CODE_CORRUPT, e.error.code)
        }

        // 2. Install bundle pinned to inspected public key
        val discovered = host.installWasmBundle(apkgBytes, inspected.publisherPublicKeyHex)
        assertTrue(discovered.isWasm)
        assertEquals("io.itch", discovered.pluginId)
        assertEquals(TrustStatus.Enabled, discovered.trust)
        assertEquals(1, host.plugins.value.size)

        // 3. Connect, handshake, browse, detail, and sandboxed cover fetch
        val session = host.connect("io.itch")
        assertNotNull(session)
        assertEquals(PluginInfo.STATE_READY, session!!.state.value.info.state)
        assertTrue((session.state.value.info.capabilities and Capability.INSTALL) != 0)

        val page = session.listGames()
        assertEquals(1, page.games.orEmpty().size)
        val game = page.games.single()
        assertEquals("101", game.sourceGameId)
        assertEquals("Test Wasm Game", game.title)

        val fetchedCover = session.fetchArtworkBytes("101", ArtworkKind.COVER)
        assertArrayEquals(coverBytes, fetchedCover)

        // 4. Full install through PluginHost -> FakeLibrary + Foreground Service lifecycle
        val started = host.install("io.itch", "101", "801", title = game.title, sourceGame = game)
        val done =
            withTimeout(15_000L) {
                host.installs.first { list ->
                    list.any { it.installId == started.installId && it.isTerminal }
                }.first { it.installId == started.installId }
            }
        assertEquals("install error: ${done.error?.userMessage}", InstallState.STATUS_DONE, done.status)
        assertNotNull(done.gameId)
        assertEquals(1, library.added.size)
        assertEquals("TestGame.exe", library.added.single().exe.name)
        assertTrue("expected foreground download service to activate", serviceEvents.any { it > 0 })
        assertEquals("expected foreground download service to stop", 0, serviceEvents.last())

        // 5. Uninstall managed game cleanly without AIDL call
        val uninstallErr = host.uninstallManagedGame(done.gameId!!)
        assertEquals(null, uninstallErr)
        assertTrue(host.managedGames.value.isEmpty())

        // 6. Disable/remove Wasm plugin removes it from host.plugins
        host.disable(discovered.packageName, removeInstalledFiles = false)
        assertTrue(host.plugins.value.isEmpty())
        assertFalse(session.isAlive)
    }

    @Test
    fun `error code mapping is 1-to-1 and cleanupOpParts sweeps all staging layouts`() {
        val pairs =
            listOf(
                1u to PluginError.CODE_UNSUPPORTED,
                2u to PluginError.CODE_NEEDS_SETUP,
                3u to PluginError.CODE_NETWORK,
                4u to PluginError.CODE_STORAGE,
                5u to PluginError.CODE_NOT_FOUND,
                6u to PluginError.CODE_IO,
                7u to PluginError.CODE_CORRUPT,
            )
        for ((protoCode, expectedAidl) in pairs) {
            val mapped =
                WasmPluginBackend.mapRuntimeException(
                    PluginRuntimeException.PluginException(protoCode, "msg", "dbg", false),
                )
            assertEquals("proto ErrorCode $protoCode", expectedAidl, mapped.error.code)
        }

        val root = temp.newFolder("cleanup-wasm")
        val backend = WasmPluginBackend(root, vaultFactory = { WasmInMemorySecretVault() })
        backend.partDir.mkdirs()
        val op = "op-abc-123"
        val shouldDelete =
            listOf(
                File(backend.partDir, "$op.part").apply { writeText("a") },
                File(backend.partDir, "$op-j1.part").apply { writeText("b") },
                File(backend.partDir, "xfer-$op").apply {
                    mkdirs()
                    File(this, "chunk.part").writeText("c")
                },
                File(backend.partDir, "xfer-$op-j2").apply {
                    mkdirs()
                    File(this, "chunk.part").writeText("d")
                },
            )
        val unrelated = File(backend.partDir, "other-op.part").apply { writeText("keep") }
        backend.cleanupOpParts(op)
        for (f in shouldDelete) {
            assertFalse("expected ${f.name} deleted", f.exists())
        }
        assertTrue("unrelated staging file must stay", unrelated.exists())
    }

    private fun buildSignedItchApkg(): Pair<ByteArray, String> {
        val wasmBytes =
            requireNotNull(javaClass.getResourceAsStream("/amphora-wasm/amphora_plugin_itch.wasm")) {
                "missing bundled amphora_plugin_itch.wasm test resource"
            }.readBytes()
        val kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val pubDer = kp.public.encoded
        val pubRaw = pubDer.copyOfRange(pubDer.size - 32, pubDer.size)
        val pubHex = pubRaw.toHex()
        val wasmSha = MessageDigest.getInstance("SHA-256").digest(wasmBytes).toHex()
        val manifestJson =
            """
            {
              "pluginId": "io.itch",
              "version": "0.1.0",
              "displayName": "itch.io",
              "summary": "Sandboxed Wasm itch.io plugin",
              "homepage": "https://itch.io",
              "publisherKeyId": "test-key",
              "publisherPublicKeyHex": "$pubHex",
              "wasmSha256": "$wasmSha",
              "wasmSize": ${wasmBytes.size},
              "allowedDomains": ["api.itch.io", "itch.io", "*.itch.io", "*.itch.zone"],
              "secretDomains": ["api.itch.io"],
              "secretSlots": ["api_key"],
              "capabilities": ["catalog", "install", "search", "feeds"],
              "maxMemoryBytes": 67108864,
              "maxFuelPerCall": 200000000,
              "minHostProtocolVersion": 1,
              "allowSecretRead": false
            }
            """.trimIndent()
        val sigHex =
            Signature.getInstance("Ed25519").apply {
                initSign(kp.private)
                update("amphora-plugin-v1\n$manifestJson".toByteArray(Charsets.UTF_8))
            }.sign().toHex()
        val apkg =
            buildZip(
                "manifest.json" to manifestJson.toByteArray(Charsets.UTF_8),
                "manifest.sig" to sigHex.toByteArray(Charsets.UTF_8),
                "plugin.wasm" to wasmBytes,
            )
        return apkg to pubHex
    }

    private fun buildZip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((name, data) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
