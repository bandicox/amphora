package build.amphora.sdk.internal.settings

import build.amphora.core.verifyEd25519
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.Serializable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GameFixSyncTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Serializable
    private data class TestFixMeta(
        val kind: String = "fixes",
        val target: String = "all",
        val slot: String = "v1",
        val channelSeq: Int,
        val sha256: String,
        val size: Long,
        val updatedAt: String,
        val expiresAt: String,
        val signature: String? = null,
        val keyId: String? = null,
    )

    @Serializable
    private data class TestFixBundle(
        val channelSeq: Int,
        val updatedAt: String,
        val fixes: List<GameFix> = emptyList(),
    )

    // RFC 8032 test vector #1 seed + public key.
    private val testKeyId = "test-fixes-2026"
    private val testSeed = hex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
    private val testPublicKey = hex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
    private val trustedKeys = mapOf(testKeyId to testPublicKey)
    private val testNowMs = 1_797_724_800_000L // 2026-12-20T00:00:00Z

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
        channelSeq: Int = 1,
        updatedAt: String = "2026-12-10T06:00:00Z",
        expiresAt: String = "2027-01-09T06:00:00Z",
        keyId: String? = testKeyId,
        tamperSig: Boolean = false,
    ): TestFixMeta {
        val sha = sha256(bundleBytes)
        val payload =
            "amphora-channel-v1\nfixes\nall\nv1\n$sha\n${bundleBytes.size}\n$updatedAt\n$expiresAt"
                .toByteArray(Charsets.UTF_8)
        val rawSig = sign(payload)
        val sig =
            if (tamperSig) {
                (if (rawSig.startsWith("0")) "1" else "0") + rawSig.substring(1)
            } else {
                rawSig
            }
        return TestFixMeta(
            channelSeq = channelSeq,
            sha256 = sha,
            size = bundleBytes.size.toLong(),
            updatedAt = updatedAt,
            expiresAt = expiresAt,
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
        val bundle = TestFixBundle(channelSeq = 2, updatedAt = "2026-12-10T06:00:00Z", fixes = listOf(fix))
        val bundleBytes = AmphoraJson.encodeToString(TestFixBundle.serializer(), bundle).toByteArray()
        val meta = signedMeta(bundleBytes, channelSeq = 2)
        val metaBytes = AmphoraJson.encodeToString(TestFixMeta.serializer(), meta).toByteArray()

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
            assertNull(CoreSettingsBridge.loadCachedFixes(fixesDir, trustedPublicKeys = trustedKeys))

            val first = CoreSettingsBridge.syncFixes(
                baseUrl,
                fixesDir,
                nowMs = testNowMs,
                trustedPublicKeys = trustedKeys,
            )
            assertEquals("updated", first.status)
            assertEquals(listOf(fix), first.fixes)
            assertEquals(1, metaHits.get())
            assertEquals(1, bundleHits.get())

            // Reload from disk verifies signature + digest.
            assertEquals(listOf(fix), CoreSettingsBridge.loadCachedFixes(fixesDir, trustedPublicKeys = trustedKeys))

            // Within TTL: zero HTTP calls.
            val skipped =
                CoreSettingsBridge.syncFixes(
                    baseUrl,
                    fixesDir,
                    nowMs = testNowMs + 1_000L,
                    trustedPublicKeys = trustedKeys,
                )
            assertEquals("ttl_skip", skipped.status)
            assertNull(skipped.fixes)
            assertEquals(1, metaHits.get())

            // Past TTL with same sha256: fetches meta only, skips bundle download.
            val upToDate =
                CoreSettingsBridge.syncFixes(
                    baseUrl,
                    fixesDir,
                    nowMs = testNowMs + CoreSettingsBridge.SUCCESS_TTL_MS + 1L,
                    trustedPublicKeys = trustedKeys,
                )
            assertEquals("up_to_date", upToDate.status)
            assertEquals(2, metaHits.get())
            assertEquals(1, bundleHits.get())
        }
    }

    @Test
    fun `rejects tampered signature expired meta downgrade digest mismatch and purges tampered local cache`() {
        val fix = GameFix(FixMatch(steamAppId = 70), mapOf("fex.tso" to "off"), "reason", "source")
        val bundle = TestFixBundle(channelSeq = 3, updatedAt = "2026-12-10T06:00:00Z", fixes = listOf(fix))
        val bundleBytes = AmphoraJson.encodeToString(TestFixBundle.serializer(), bundle).toByteArray()

        // Tampered signature rejected
        val badSigBytes =
            AmphoraJson.encodeToString(
                TestFixMeta.serializer(),
                signedMeta(bundleBytes, channelSeq = 3, tamperSig = true),
            )
                .toByteArray()
        withServer(metaHandler = { 200 to badSigBytes }, bundleHandler = { 200 to bundleBytes }) { baseUrl ->
            val outcome = CoreSettingsBridge.syncFixes(
                baseUrl,
                File(tmp.root, "badsig"),
                nowMs = testNowMs,
                trustedPublicKeys = trustedKeys,
            )
            assertEquals("rejected_bad_signature", outcome.status)
        }

        // Expired metadata rejected on fresh fetch
        val expiredMetaBytes =
            AmphoraJson.encodeToString(
                TestFixMeta.serializer(),
                signedMeta(
                    bundleBytes,
                    channelSeq = 3,
                    updatedAt = "2026-11-01T00:00:00Z",
                    expiresAt = "2026-12-01T00:00:00Z",
                ),
            ).toByteArray()
        withServer(metaHandler = { 200 to expiredMetaBytes }, bundleHandler = { 200 to bundleBytes }) { baseUrl ->
            val outcome = CoreSettingsBridge.syncFixes(
                baseUrl,
                File(tmp.root, "expired"),
                nowMs = testNowMs,
                trustedPublicKeys = trustedKeys,
            )
            assertEquals("rejected_expired", outcome.status)
        }

        // Digest mismatch on remote bundle must not persist.
        val goodMetaBytes =
            AmphoraJson.encodeToString(TestFixMeta.serializer(), signedMeta(bundleBytes, channelSeq = 3)).toByteArray()
        withServer(
            metaHandler = { 200 to goodMetaBytes },
            bundleHandler = { 200 to (bundleBytes.copyOf().also { it[0] = ' '.code.toByte() }) },
        ) { baseUrl ->
            val dir = File(tmp.root, "mismatch")
            val outcome = CoreSettingsBridge.syncFixes(baseUrl, dir, nowMs = testNowMs, trustedPublicKeys = trustedKeys)
            assertEquals("rejected_digest_mismatch", outcome.status)
            assertNull(CoreSettingsBridge.loadCachedFixes(dir, trustedKeys))
        }

        // Valid cache then downgrade rejected, and tampered on disk purged cleanly.
        val dir = File(tmp.root, "tampered-disk")
        withServer(metaHandler = { 200 to goodMetaBytes }, bundleHandler = { 200 to bundleBytes }) { baseUrl ->
            assertEquals(
                "updated",
                CoreSettingsBridge.syncFixes(baseUrl, dir, nowMs = testNowMs, trustedPublicKeys = trustedKeys).status,
            )
        }
        val olderBundle = TestFixBundle(channelSeq = 2, updatedAt = "2026-12-09T06:00:00Z", fixes = emptyList())
        val olderBytes = AmphoraJson.encodeToString(TestFixBundle.serializer(), olderBundle).toByteArray()
        val olderMeta = AmphoraJson.encodeToString(
            TestFixMeta.serializer(),
            signedMeta(olderBytes, channelSeq = 2),
        ).toByteArray()
        withServer(metaHandler = { 200 to olderMeta }, bundleHandler = { 200 to olderBytes }) { baseUrl ->
            val down = CoreSettingsBridge.syncFixes(
                baseUrl,
                dir,
                nowMs = testNowMs,
                trustedPublicKeys = trustedKeys,
                force = true,
            )
            assertEquals("rejected_downgrade", down.status)
        }
        val envFile = File(dir, "v1.envelope.json")
        envFile.writeText(envFile.readText().replace("reason", "tampered"))
        assertNull(CoreSettingsBridge.loadCachedFixes(dir, trustedKeys))
        assertTrue(!envFile.exists())
        assertTrue(!File(dir, "v1.checked").exists())
    }

    @Test
    fun `sanitizes unknown invalid and platform-excluded settings forward-compatibly`() {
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
        val macOnly =
            GameFix(
                match = FixMatch(steamAppId = 88),
                values = mapOf("fex.tso" to "off"),
                reason = "macOS only",
                source = "test",
                platforms = listOf("macos-arm64-darwin"),
            )

        val sanitized = CoreSettingsBridge.sanitizeFixes(listOf(mixed, invalidOnly, noTarget, macOnly))
        assertEquals(1, sanitized.size)
        assertEquals(mapOf("fex.tso" to "off"), sanitized.single().values)
    }

    @Test
    fun `remote snapshot enforces full-snapshot semantics including empty list and stays below user overrides`() =
        runBlocking {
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

            // Non-matching OTA snapshot replaces bundled fixes.
            repo.updateOtaFixes(listOf(remote.copy(match = FixMatch(steamAppId = 999L))))
            assertTrue(repo.matchingFixes(game).isEmpty())

            // Verified EMPTY OTA snapshot supersedes bundled fixes (full-snapshot semantics; never falls back!).
            repo.updateOtaFixes(emptyList())
            assertTrue(repo.matchingFixes(game).isEmpty())

            // Explicit null (no verified OTA snapshot) restores bundled layer.
            repo.updateOtaFixes(null)
            assertEquals(listOf(bundled), repo.matchingFixes(game))

            // Active OTA fix wins over global, yields to user per-game override (D15).
            repo.updateOtaFixes(listOf(remote))
            assertEquals(listOf(remote), repo.matchingFixes(game))
            val resolved = repo.game(game).first()
            assertEquals("off", resolved.value("fex.tso"))
            assertEquals(ValueSource.Fix(remote), resolved.items.first { it.spec.id == "fex.tso" }.source)

            assertNull(repo.setGame(game, "fex.tso", "on"))
            assertEquals("on", repo.resolve(game).value("fex.tso"))
            assertEquals(ValueSource.Game, repo.resolve(game).items.first { it.spec.id == "fex.tso" }.source)
        }

    @Test
    fun `freshness floor prevents older or equal live OTA from overwriting newer bundled fixes`() {
        val fix = GameFix(FixMatch(steamAppId = 250900), mapOf("fex.tso" to "off"), "ota", "Y700")
        val bundle = TestFixBundle(channelSeq = 2, updatedAt = "2026-12-13T10:00:00Z", fixes = listOf(fix))
        val bundleBytes = AmphoraJson.encodeToString(TestFixBundle.serializer(), bundle).toByteArray()
        val meta =
            signedMeta(
                bundleBytes,
                channelSeq = 2,
                updatedAt = "2026-12-13T10:00:00Z",
                expiresAt = "2027-01-12T10:00:00Z",
            )
        val metaBytes = AmphoraJson.encodeToString(TestFixMeta.serializer(), meta).toByteArray()
        withServer(metaHandler = { 200 to metaBytes }, bundleHandler = { 200 to bundleBytes }) { baseUrl ->
            val dir = File(tmp.root, "fixes-floor")
            // Bundled fixesSeq=3 > live channelSeq=2 -> UpToDate, never overwrites bundled!
            val localDev =
                CoreSettingsBridge.syncFixes(
                    baseUrl,
                    dir,
                    nowMs = testNowMs,
                    trustedPublicKeys = trustedKeys,
                    minChannelSeq = 3,
                    force = true,
                )
            assertEquals("up_to_date", localDev.status)
            assertNull(localDev.fixes)
            assertNull(CoreSettingsBridge.loadCachedFixes(dir, trustedKeys, minChannelSeq = 3))

            // Older APK with bundled fixesSeq=1 accepts live channelSeq=2
            assertEquals(
                "updated",
                CoreSettingsBridge.syncFixes(
                    baseUrl,
                    dir,
                    nowMs = testNowMs,
                    trustedPublicKeys = trustedKeys,
                    minChannelSeq = 1,
                    force = true,
                ).status,
            )
            assertEquals(1, CoreSettingsBridge.loadCachedFixes(dir, trustedKeys, minChannelSeq = 1)?.size)

            // After an APK upgrade ships fixesSeq=2, stale seq=2 OTA + .checked are purged cleanly
            assertNull(CoreSettingsBridge.loadCachedFixes(dir, trustedKeys, minChannelSeq = 2))
            assertTrue(!File(dir, "v1.envelope.json").exists())
            assertTrue(!File(dir, "v1.checked").exists())
        }
    }

    @Test
    fun `initialFixesReady gates resolveWithFixes until startup cached OTA load finishes`() = runBlocking {
        val paths = AmphoraPaths(File(tmp.root, "m1-files"), File(tmp.root, "m1-cache"), null)
        val store = SettingsStore(paths, Dispatchers.IO)
        val bundled = GameFix(FixMatch(steamAppId = 250900), mapOf("fex.tso" to "on"), "bundled", "recipe")
        val recipe =
            Recipe(
                id = "test",
                runtime = RuntimeArtifact("r", "https://example.invalid/r.tar.xz", "00".repeat(32), 1, 1, 1),
                components = setOf(Component.Wine, Component.Fex),
                fixes = listOf(bundled),
            )
        val ready = CompletableDeferred<Unit>()
        val repo = SettingsRepository(store, recipe, initialFixesReady = ready)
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

        val resolverJob = async { repo.resolveWithFixes(game) }
        yield()
        assertTrue("resolveWithFixes must wait for initialFixesReady", resolverJob.isActive)
        // Verified empty OTA finishes loading before completing the gate.
        repo.updateOtaFixes(emptyList())
        ready.complete(Unit)
        val (resolved, matched) = resolverJob.await()
        assertTrue(matched.isEmpty())
        assertEquals(ValueSource.Default, resolved.items.first { it.spec.id == "fex.tso" }.source)
    }

    @Test
    fun `cross-repo golden Ed25519 fixes signature vector verifies`() {
        val goldenPub = hex("fafec48f84e32f7bb99ca13cfc136b7faa6b0543977d7752820e58246dffcd74")
        val msg =
            "amphora-channel-v1\nfixes\nall\nv1\n${"56".repeat(32)}\n2048\n2026-12-10T07:00:00Z\n2027-01-09T07:00:00Z"
                .toByteArray(Charsets.UTF_8)
        val sig =
            hex(
                "7c27e8c561e4b9e056800e0feb26a9159a4a1fae0e7f8bb92d60c2a77eba8c70" +
                    "c145bfd5b8c6fee2313f282704f7c41b58ca589a8698276e65a5061845a09305",
            )
        assertTrue(verifyEd25519(goldenPub, msg, sig))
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
