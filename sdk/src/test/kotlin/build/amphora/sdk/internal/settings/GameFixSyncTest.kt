package build.amphora.sdk.internal.settings

import build.amphora.sdk.engine.Component
import build.amphora.sdk.engine.FixMatch
import build.amphora.sdk.engine.GameFix
import build.amphora.sdk.engine.Recipe
import build.amphora.sdk.engine.RuntimeArtifact
import build.amphora.sdk.internal.AmphoraJson
import build.amphora.sdk.internal.AmphoraPaths
import build.amphora.sdk.library.Game
import build.amphora.sdk.library.PeArch
import build.amphora.sdk.settings.SettingsRepository
import build.amphora.sdk.settings.SettingsStore
import build.amphora.sdk.settings.ValueSource
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.EdECPrivateKeySpec
import java.security.spec.NamedParameterSpec
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GameFixSyncTest {
    @get:Rule
    val tmp = TemporaryFolder()

    // RFC 8032 test vector #1 seed + public key.
    private val testKeyId = "test-fixes-2026"
    private val testSeed = hex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
    private val testPublicKey = hex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
    private val trustedKeys = mapOf(testKeyId to testPublicKey)

    private fun sign(payload: ByteArray): String {
        val priv =
            KeyFactory.getInstance("Ed25519")
                .generatePrivate(EdECPrivateKeySpec(NamedParameterSpec.ED25519, testSeed))
        val sig =
            Signature.getInstance("Ed25519").run {
                initSign(priv)
                update(payload)
                sign()
            }
        return sig.joinToString("") { "%02x".format(it) }
    }

    private fun signedMeta(
        bundleBytes: ByteArray,
        updatedAt: String = "2026-12-10T06:00:00Z",
        keyId: String? = testKeyId,
        tamperSig: Boolean = false,
    ): GameFixSync.RemoteFixMeta {
        val sha = sha256(bundleBytes)
        val payload = GameFixSync.signedPayload(GameFixSync.BUNDLE_FORMAT, sha, bundleBytes.size.toLong(), updatedAt)
        val rawSig = sign(payload)
        val sig =
            if (tamperSig) {
                (if (rawSig.startsWith("0")) "1" else "0") + rawSig.substring(1)
            } else {
                rawSig
            }
        return GameFixSync.RemoteFixMeta(
            format = GameFixSync.BUNDLE_FORMAT,
            sha256 = sha,
            size = bundleBytes.size.toLong(),
            updatedAt = updatedAt,
            signature = sig,
            keyId = keyId,
        )
    }

    @Test
    fun `downloads verifies persists reloads and skips redownload when unchanged`() {
        val fix =
            GameFix(
                match = FixMatch(steamAppId = 250900),
                values = mapOf("fex.tso" to "off"),
                reason = "Faster archive decompression on single-threaded startup",
                source = "Y700 verified",
            )
        val bundle = GameFixSync.RemoteFixBundle(format = 1, updatedAt = "2026-12-10T06:00:00Z", fixes = listOf(fix))
        val bundleBytes = AmphoraJson.encodeToString(GameFixSync.RemoteFixBundle.serializer(), bundle).toByteArray()
        val meta = signedMeta(bundleBytes)
        val metaBytes = AmphoraJson.encodeToString(GameFixSync.RemoteFixMeta.serializer(), meta).toByteArray()

        val metaHits = AtomicInteger(0)
        val bundleHits = AtomicInteger(0)
        withServer(
            metaHandler = {
                metaHits.incrementAndGet()
                200 to metaBytes
            },
            bundleHandler = {
                bundleHits.incrementAndGet()
                200 to bundleBytes
            },
        ) { baseUrl ->
            val fixesDir = File(tmp.root, "fixes")
            val t0 = 1_700_000_000_000L

            val first = GameFixSync.sync(baseUrl, fixesDir, nowMs = t0, trustedPublicKeys = trustedKeys)
            assertEquals("updated", first.status)
            assertEquals(listOf(fix), first.fixes)
            assertEquals(1, metaHits.get())
            assertEquals(1, bundleHits.get())

            // Reload from disk verifies signature + digest.
            assertEquals(listOf(fix), GameFixSync.loadCached(fixesDir, trustedPublicKeys = trustedKeys))

            // Within TTL: zero HTTP calls.
            val skipped = GameFixSync.sync(baseUrl, fixesDir, nowMs = t0 + 1_000L, trustedPublicKeys = trustedKeys)
            assertEquals("ttl_skip", skipped.status)
            assertNull(skipped.fixes)
            assertEquals(1, metaHits.get())

            // Past TTL with same sha256: fetches meta only, skips bundle download.
            val upToDate =
                GameFixSync.sync(
                    baseUrl,
                    fixesDir,
                    nowMs = t0 + GameFixSync.SUCCESS_TTL_MS + 1L,
                    trustedPublicKeys = trustedKeys,
                )
            assertEquals("up_to_date", upToDate.status)
            assertEquals(2, metaHits.get())
            assertEquals(1, bundleHits.get())
        }
    }

    @Test
    fun `rejects tampered signature digest mismatch and purges tampered local cache`() {
        val fix = GameFix(FixMatch(steamAppId = 70), mapOf("fex.tso" to "off"), "reason", "source")
        val bundle = GameFixSync.RemoteFixBundle(format = 1, updatedAt = "2026-12-10T06:00:00Z", fixes = listOf(fix))
        val bundleBytes = AmphoraJson.encodeToString(GameFixSync.RemoteFixBundle.serializer(), bundle).toByteArray()

        val badMeta = signedMeta(bundleBytes, tamperSig = true)
        assertEquals("bad_signature", GameFixSync.verifyMeta(badMeta, trustedKeys))
        assertEquals("untrusted_key", GameFixSync.verifyMeta(signedMeta(bundleBytes, keyId = "unknown"), trustedKeys))
        assertEquals("unsigned", GameFixSync.verifyMeta(badMeta.copy(signature = null), trustedKeys))

        // Digest mismatch on remote bundle must not persist.
        val goodMetaBytes =
            AmphoraJson.encodeToString(GameFixSync.RemoteFixMeta.serializer(), signedMeta(bundleBytes)).toByteArray()
        withServer(
            metaHandler = { 200 to goodMetaBytes },
            bundleHandler = { 200 to (bundleBytes.copyOf().also { it[0] = ' '.code.toByte() }) },
        ) { baseUrl ->
            val dir = File(tmp.root, "mismatch")
            val outcome = GameFixSync.sync(baseUrl, dir, nowMs = 1_000L, trustedPublicKeys = trustedKeys)
            assertEquals("rejected_digest_mismatch", outcome.status)
            assertTrue(GameFixSync.loadCached(dir, trustedKeys).isEmpty())
        }

        // Valid cache then tampered on disk is purged cleanly.
        withServer(
            metaHandler = { 200 to goodMetaBytes },
            bundleHandler = { 200 to bundleBytes },
        ) { baseUrl ->
            val dir = File(tmp.root, "tampered-disk")
            assertEquals(
                "updated",
                GameFixSync.sync(baseUrl, dir, nowMs = 1_000L, trustedPublicKeys = trustedKeys).status,
            )
            File(dir, "v1.json").appendText(" ")
            assertTrue(GameFixSync.loadCached(dir, trustedKeys).isEmpty())
            assertTrue(!File(dir, "v1.json").exists())
        }
    }

    @Test
    fun `sanitizes unknown or invalid settings forward-compatibly`() {
        val mixed =
            GameFix(
                match = FixMatch(steamAppId = 250900),
                values =
                mapOf(
                    "fex.tso" to "off",
                    "future.setting" to "on",
                    "d3d12.featureLevel" to "not_a_level",
                ),
                reason = "mixed",
                source = "test",
            )
        val invalidOnly = GameFix(FixMatch(steamAppId = 99), mapOf("unknown.key" to "1"), "bad", "test")
        val noTarget = GameFix(FixMatch(), mapOf("fex.tso" to "off"), "missing match", "test")

        val sanitized = GameFixSync.sanitizeFixes(listOf(mixed, invalidOnly, noTarget))
        assertEquals(1, sanitized.size)
        assertEquals(mapOf("fex.tso" to "off"), sanitized.single().values)
    }

    @Test
    fun `remote snapshot replaces bundled fixes and stays below user per-game overrides`() = runBlocking {
        val paths = AmphoraPaths(File(tmp.root, "files"), File(tmp.root, "cache"), null)
        val store = SettingsStore(paths, Dispatchers.IO)
        val bundled = GameFix(FixMatch(steamAppId = 250900), mapOf("fex.tso" to "on"), "bundled", "recipe")
        val remote = GameFix(FixMatch(steamAppId = 250900), mapOf("fex.tso" to "off"), "ota override", "Y700")
        val recipe =
            Recipe(
                id = "test",
                runtime = RuntimeArtifact("r", "https://example.invalid/r.tar.xz", "00".repeat(32), 1, 1, 1),
                components = setOf(Component.Wine, Component.Fex),
                fixes = listOf(bundled),
            )
        val repo = SettingsRepository(store, recipe)
        val game =
            Game(
                id = "isaac",
                title = "Isaac",
                exePath = "/games/isaac-ng.exe",
                exeSha256 = "11".repeat(32),
                exeSize = 1L,
                arch = PeArch.X86,
                detectedAppId = 250900L,
                addedAt = 0L,
            )

        // Initially uses bundled fix.
        assertEquals("on", repo.resolve(game).value("fex.tso"))

        repo.updateExtraFixes(listOf(remote.copy(match = FixMatch(steamAppId = 999L))))
        assertTrue(repo.matchingFixes(game).isEmpty())
        repo.updateExtraFixes(emptyList())
        assertEquals(listOf(bundled), repo.matchingFixes(game))
        repo.updateExtraFixes(listOf(remote))
        assertEquals(listOf(remote), repo.matchingFixes(game))
        val resolved = repo.game(game).first()
        assertEquals("off", resolved.value("fex.tso"))
        assertEquals(ValueSource.Fix(remote), resolved.items.first { it.spec.id == "fex.tso" }.source)

        // User per-game override still wins over remote fix (D15).
        assertNull(repo.setGame(game, "fex.tso", "on"))
        assertEquals("on", repo.resolve(game).value("fex.tso"))
        assertEquals(ValueSource.Game, repo.resolve(game).items.first { it.spec.id == "fex.tso" }.source)
    }

    @Test
    fun `invalidates stale cached OTA fixes when APK bundled fixes change`() {
        val fix = GameFix(FixMatch(steamAppId = 250900), mapOf("fex.tso" to "off"), "ota", "Y700")
        val bundle = GameFixSync.RemoteFixBundle(format = 1, updatedAt = "2026-12-13T10:00:00Z", fixes = listOf(fix))
        val bundleBytes =
            AmphoraJson.encodeToString(GameFixSync.RemoteFixBundle.serializer(), bundle).toByteArray()
        val meta = signedMeta(bundleBytes, "2026-12-13T10:00:00Z")
        val metaBytes = AmphoraJson.encodeToString(GameFixSync.RemoteFixMeta.serializer(), meta).toByteArray()
        withServer(metaHandler = { 200 to metaBytes }, bundleHandler = { 200 to bundleBytes }) { baseUrl ->
            val dir = File(tmp.root, "bundled-stamp")
            val oldStamp = "2026.12-m3.29:29:oldhash"
            val newStamp = "2026.12-m3.30:30:newhash"
            assertEquals(
                "updated",
                GameFixSync.sync(baseUrl, dir, nowMs = 1_000L, trustedPublicKeys = trustedKeys, bundledStamp = oldStamp)
                    .status,
            )
            assertEquals(1, GameFixSync.loadCached(dir, trustedKeys, bundledStamp = oldStamp).size)
            // After an APK upgrade changes bundled fixes, stale cache is purged instead of downgrading APK fixes.
            assertTrue(GameFixSync.loadCached(dir, trustedKeys, bundledStamp = newStamp).isEmpty())
            assertTrue(!File(dir, "v1.json").exists())
            assertTrue(!File(dir, "v1.checked").exists())
        }
    }

    private fun withServer(
        metaHandler: () -> Pair<Int, ByteArray>,
        bundleHandler: () -> Pair<Int, ByteArray>,
        block: (String) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/fixes/v1.meta.json") { ex ->
            val (code, body) = metaHandler()
            ex.sendResponseHeaders(code, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/v1/fixes/v1.json") { ex ->
            val (code, body) = bundleHandler()
            ex.sendResponseHeaders(code, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { i ->
        s.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }
}
