package build.amphora.sdk.engine

import build.amphora.sdk.internal.AmphoraJson
import build.amphora.sdk.internal.AmphoraPaths
import build.amphora.sdk.internal.engine.Downloader
import build.amphora.sdk.internal.engine.TarWriter
import build.amphora.sdk.internal.engine.TarWriter.Companion.MODE_EXEC
import build.amphora.sdk.internal.engine.TarWriter.Companion.MODE_FILE
import build.amphora.sdk.internal.io.sha256
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.EdECPrivateKeySpec
import java.security.spec.NamedParameterSpec
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream

class RuntimeManagerTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var paths: AmphoraPaths
    private lateinit var server: HttpServer
    private lateinit var baseUrl: String

    @Before
    fun setUp() {
        paths = AmphoraPaths(temp.newFolder("files"), temp.newFolder("cache"), temp.newFolder("sideload"))
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}"
    }

    @After
    fun tearDown() {
        server.stop(0)
    }

    @Test
    fun `downloads, verifies, extracts, cleans stale runtimes, and verifies on disk`() = runTest {
        val archive = buildArchive(File(temp.root, "$NAME.tar.xz"))
        val archiveBytes = archive.readBytes()
        server.createContext("/$NAME.tar.xz") { ex ->
            ex.sendResponseHeaders(200, archiveBytes.size.toLong())
            ex.responseBody.use { it.write(archiveBytes) }
        }
        val stale = File(paths.runtimes, "old-runtime").apply { mkdirs() }
        File(stale, "leftover").writeText("old")

        val manager = manager(recipe(archive), backgroundScope)
        assertTrue(manager.state.first { it !is RuntimeState.Checking } is RuntimeState.Missing)

        manager.install()
        val ready = manager.state.first { it is RuntimeState.Ready || it is RuntimeState.Failed }
        assertTrue("expected Ready, got $ready", ready is RuntimeState.Ready)
        assertFalse("stale runtime should be cleaned", stale.exists())
        assertTrue(manager.verify().ok)
    }

    @Test
    fun `uses a matching side-loaded archive without touching the network`() = runTest {
        val sideloaded = buildArchive(File(paths.sideload!!, "$NAME.tar.xz"))
        val manager = manager(recipe(sideloaded, url = "http://127.0.0.1:1/unreachable.tar.xz"), backgroundScope)
        val initial = manager.state.first { it !is RuntimeState.Checking } as RuntimeState.Missing
        assertTrue(initial.sideloaded)

        manager.install()
        val ready = manager.state.first { it is RuntimeState.Ready || it is RuntimeState.Failed }
        assertTrue("expected Ready from sideload, got $ready", ready is RuntimeState.Ready)
    }

    @Test
    fun `integrity mismatch deletes the partial download and reports Integrity error`() = runTest {
        val archive = buildArchive(File(temp.root, "$NAME.tar.xz"))
        val archiveBytes = archive.readBytes()
        server.createContext("/bad.tar.xz") { ex ->
            ex.sendResponseHeaders(200, archiveBytes.size.toLong())
            ex.responseBody.use { it.write(archiveBytes) }
        }
        val badRecipe = recipe(archive, url = "$baseUrl/bad.tar.xz", sha256Override = "f".repeat(64))
        val manager = manager(badRecipe, backgroundScope)
        manager.state.first { it !is RuntimeState.Checking }

        manager.install()
        val failed = manager.state.first { it is RuntimeState.Failed } as RuntimeState.Failed
        assertTrue(failed.error is RuntimeError.Integrity)
        assertFalse(File(paths.downloads, "$NAME.tar.xz.part").exists())
    }

    @Test
    fun `insufficient free space fails before downloading`() = runTest {
        val archive = buildArchive(File(temp.root, "$NAME.tar.xz"))
        val manager = manager(recipe(archive), backgroundScope, freeBytes = 1024L)
        manager.state.first { it !is RuntimeState.Checking }

        manager.install()
        val failed = manager.state.first { it is RuntimeState.Failed } as RuntimeState.Failed
        assertTrue(failed.error is RuntimeError.Storage)
    }

    @Test
    fun `verify detects missing files and uninstall is refused while session is busy`() = runTest {
        val sideloaded = buildArchive(File(paths.sideload!!, "$NAME.tar.xz"))
        var busy = true
        val manager = manager(recipe(sideloaded), backgroundScope, sessionBusy = { busy })
        manager.state.first { it !is RuntimeState.Checking }
        manager.install()
        val ready = manager.state.first { it is RuntimeState.Ready } as RuntimeState.Ready

        assertTrue(manager.verify().ok)
        val dir = ready.runtime.dir
        dir.setWritable(true)
        File(dir, "lib").setWritable(true)
        assertTrue(File(dir, "lib/libfreetype.so").delete())
        assertFalse(manager.verify().ok)

        try {
            manager.uninstall()
            fail("uninstall should be refused while a session is active")
        } catch (_: IllegalStateException) {
            // expected
        }

        busy = false
        manager.uninstall()
        assertTrue(manager.state.first { it is RuntimeState.Missing } is RuntimeState.Missing)
    }

    @Test
    fun `applies verified OTA update, retains N-1 bundled runtime, refuses switch when busy, and rolls back offline`() =
        runTest {
            val bundledArchive = buildArchive(File(paths.sideload!!, "$NAME.tar.xz"), NAME)
            val nextName = "amphora-wine-11.0-next"
            val nextArchive = buildArchive(File(paths.sideload!!, "$nextName.tar.xz"), nextName)
            val remoteManifest =
                TestChannelManifest(
                    protocol = 1,
                    id = "2026.12-m3.30",
                    channelSeq = 30,
                    updatedAt = "2026-12-13T14:00:00Z",
                    runtime = artifactFor(nextName, nextArchive),
                    components = setOf(Component.Wine),
                    notes = "Next runtime",
                )
            serveSignedManifest(remoteManifest)

            var busy = false
            val bundled =
                recipe(bundledArchive, id = "2026.12-m3.29", channelSeq = 29, shaderCacheUrl = baseUrl)
            val manager =
                manager(
                    bundled,
                    backgroundScope,
                    sessionBusy = { busy },
                    trustedPublicKeys = mapOf(TEST_KEY_ID to TEST_PUBLIC_KEY),
                )
            manager.state.first { it !is RuntimeState.Checking }
            manager.install()
            val readyBundled = manager.state.first { it is RuntimeState.Ready } as RuntimeState.Ready
            assertEquals(NAME, readyBundled.runtime.manifest.name)

            // Check discovers the newer signed update
            val check = manager.checkForUpdates(force = true)
            assertTrue("expected Available, got $check", check is UpdateCheckResult.Available)
            assertEquals("2026.12-m3.30", manager.availableUpdate.value?.recipeId)

            // Refused while a game session is active
            busy = true
            assertTrue(manager.applyUpdate() is RuntimeSwitchResult.Busy)
            busy = false

            // Apply switches recipe, installs nextName, and retains bundled NAME on disk as N-1 slot
            val switched = manager.applyUpdate()
            assertTrue("expected Switched, got $switched", switched is RuntimeSwitchResult.Switched)
            val readyNext =
                manager.state.first {
                    it is RuntimeState.Ready && it.runtime.manifest.name == nextName
                } as RuntimeState.Ready
            assertEquals(nextName, readyNext.runtime.manifest.name)
            assertEquals("2026.12-m3.30", manager.recipe.value.id)
            assertEquals(RuntimeSource.Channel, manager.source.value)
            assertTrue(manager.canRollback.value)
            assertNull(manager.availableUpdate.value)
            assertTrue(
                "N-1 bundled runtime must be retained for instant rollback",
                File(paths.runtimes, NAME).isDirectory,
            )

            // Remove sideloaded archives to prove rollback works strictly offline from the retained N-1 slot
            assertTrue(bundledArchive.delete())
            assertTrue(nextArchive.delete())

            busy = true
            assertTrue(manager.rollback() is RuntimeSwitchResult.Busy)
            busy = false

            val rolledBack = manager.rollback()
            assertTrue("expected Switched on rollback, got $rolledBack", rolledBack is RuntimeSwitchResult.Switched)
            val restored = manager.state.value as RuntimeState.Ready
            assertEquals(NAME, restored.runtime.manifest.name)
            assertEquals("2026.12-m3.29", manager.recipe.value.id)
            assertEquals(RuntimeSource.Bundled, manager.source.value)
            assertFalse(manager.canRollback.value)
            assertEquals("2026.12-m3.30", manager.availableUpdate.value?.recipeId)
            assertFalse(
                "rollback must reclaim superseded channel runtime directory",
                File(paths.runtimes, nextName).exists(),
            )
        }

    @Test
    fun `transactional OTA failure on 29 to 30 to 31 keeps 30 active, Ready, and intact on disk`() = runTest {
        val rt29Archive = buildArchive(File(paths.sideload!!, "$NAME.tar.xz"), NAME)
        val rt30Name = "amphora-wine-11.0-r30"
        val rt30Archive = buildArchive(File(paths.sideload!!, "$rt30Name.tar.xz"), rt30Name)
        val manifest30 =
            TestChannelManifest(
                protocol = 1,
                id = "2026.12-m3.30",
                channelSeq = 30,
                updatedAt = "2026-12-13T14:00:00Z",
                runtime = artifactFor(rt30Name, rt30Archive),
                components = setOf(Component.Wine),
            )
        serveSignedManifest(manifest30)

        val bundled = recipe(rt29Archive, id = "2026.12-m3.29", channelSeq = 29, shaderCacheUrl = baseUrl)
        val manager =
            manager(
                bundled,
                backgroundScope,
                trustedPublicKeys = mapOf(TEST_KEY_ID to TEST_PUBLIC_KEY),
            )
        manager.state.first { it !is RuntimeState.Checking }
        manager.install()
        manager.state.first { it is RuntimeState.Ready }

        assertTrue(manager.checkForUpdates(force = true) is UpdateCheckResult.Available)
        assertTrue(manager.applyUpdate() is RuntimeSwitchResult.Switched)
        assertEquals("2026.12-m3.30", manager.recipe.value.id)
        assertTrue(File(paths.runtimes, NAME).isDirectory)
        assertTrue(File(paths.runtimes, rt30Name).isDirectory)

        // Now publish 31 whose archive fails integrity verification (bad sha256 on sideloaded archive).
        val rt31Name = "amphora-wine-11.0-r31"
        val rt31Archive = buildArchive(File(paths.sideload!!, "$rt31Name.tar.xz"), rt31Name)
        val manifest31 =
            TestChannelManifest(
                protocol = 1,
                id = "2026.12-m3.31",
                channelSeq = 31,
                updatedAt = "2026-12-14T10:00:00Z",
                runtime = artifactFor(rt31Name, rt31Archive, sha256Override = "f".repeat(64)),
                components = setOf(Component.Wine),
            )
        serveSignedManifest(manifest31)

        assertTrue(manager.checkForUpdates(force = true) is UpdateCheckResult.Available)
        val failed = manager.applyUpdate()
        assertTrue("expected Failed on corrupt 31, got $failed", failed is RuntimeSwitchResult.Failed)
        // Must remain on healthy 30, Ready, with 29 + 30 intact and 31 still retryable.
        assertEquals("2026.12-m3.30", manager.recipe.value.id)
        assertEquals(RuntimeSource.Channel, manager.source.value)
        assertTrue(manager.canRollback.value)
        val state = manager.state.value as RuntimeState.Ready
        assertEquals(rt30Name, state.runtime.manifest.name)
        assertEquals("2026.12-m3.31", manager.availableUpdate.value?.recipeId)
        assertTrue(File(paths.runtimes, NAME).isDirectory)
        assertTrue(File(paths.runtimes, rt30Name).isDirectory)
        assertFalse(File(paths.runtimes, rt31Name).exists())
    }

    @Test
    fun `apk catch-up refresh cleans orphaned OTA dir and uninstall clears templates and refreshes availableUpdate`() =
        runTest {
            val bundledArchive = buildArchive(File(paths.sideload!!, "$NAME.tar.xz"), NAME)
            val nextName = "amphora-wine-11.0-next2"
            val nextArchive = buildArchive(File(paths.sideload!!, "$nextName.tar.xz"), nextName)
            val manifest =
                TestChannelManifest(
                    protocol = 1,
                    id = "2026.12-m3.30",
                    channelSeq = 30,
                    updatedAt = "2026-12-14T10:00:00Z",
                    runtime = artifactFor(nextName, nextArchive),
                    components = setOf(Component.Wine),
                )
            serveSignedManifest(manifest)

            val bundled = recipe(bundledArchive, id = "2026.12-m3.29", channelSeq = 29, shaderCacheUrl = baseUrl)
            val manager =
                manager(
                    bundled,
                    backgroundScope,
                    trustedPublicKeys = mapOf(TEST_KEY_ID to TEST_PUBLIC_KEY),
                )
            manager.state.first { it !is RuntimeState.Checking }
            manager.install()
            manager.state.first { it is RuntimeState.Ready }

            // Simulate an orphaned OTA runtime dir left after an APK catch-up; a fresh manager's startup refresh
            // must reclaim it once the bundled runtime is found Ready.
            val orphanOta = File(paths.runtimes, "amphora-wine-11.0-orphan-ota").apply { mkdirs() }
            File(orphanOta, "marker").writeText("old")
            val restarted =
                manager(
                    bundled,
                    backgroundScope,
                    trustedPublicKeys = mapOf(TEST_KEY_ID to TEST_PUBLIC_KEY),
                )
            assertTrue(restarted.state.first { it !is RuntimeState.Checking } is RuntimeState.Ready)
            assertFalse("APK catch-up refresh must remove orphaned OTA dir", orphanOta.exists())

            // Apply update, create a dummy template dir, then uninstall: templates cleared + availableUpdate recomputed.
            assertTrue(restarted.checkForUpdates(force = true) is UpdateCheckResult.Available)
            assertTrue(restarted.applyUpdate() is RuntimeSwitchResult.Switched)
            val tpl = File(paths.templates, "2026.12-m3.30").apply { mkdirs() }
            File(tpl, "dummy").writeText("t")
            restarted.uninstall()
            assertFalse("uninstall must delete templates", paths.templates.exists())
            assertEquals("2026.12-m3.30", restarted.availableUpdate.value?.recipeId)
        }

    @Test
    fun `ignores lagging signed channel manifest so newer bundled APK is never downgraded`() = runTest {
        val bundledArchive = buildArchive(File(paths.sideload!!, "$NAME.tar.xz"), NAME)
        val staleName = "amphora-wine-11.0-stale"
        val staleManifest =
            TestChannelManifest(
                protocol = 1,
                id = "2026.12-m3.28",
                channelSeq = 28,
                updatedAt = "2026-12-12T10:00:00Z",
                runtime =
                RuntimeArtifact(
                    name = staleName,
                    url =
                    "https://github.com/amphora-build/amphora-engine/releases/download/" +
                        "$staleName/$staleName.tar.xz",
                    sha256 = "ab".repeat(32),
                    size = 1024L,
                    files = 3,
                    bytes = 4096L,
                ),
                components = setOf(Component.Wine),
            )
        serveSignedManifest(staleManifest)

        val bundled = recipe(bundledArchive, id = "2026.12-m3.29", channelSeq = 29, shaderCacheUrl = baseUrl)
        val manager =
            manager(
                bundled,
                backgroundScope,
                trustedPublicKeys = mapOf(TEST_KEY_ID to TEST_PUBLIC_KEY),
            )
        manager.state.first { it !is RuntimeState.Checking }

        assertEquals(UpdateCheckResult.UpToDate, manager.checkForUpdates(force = true))
        assertNull(manager.availableUpdate.value)
        assertTrue(manager.applyUpdate() is RuntimeSwitchResult.Unavailable)
    }

    @Test
    fun `rejects expired remote channel manifest`() = runTest {
        val bundledArchive = buildArchive(File(paths.sideload!!, "$NAME.tar.xz"), NAME)
        val nextName = "amphora-wine-11.0-expired"
        val nextArchive = buildArchive(File(paths.sideload!!, "$nextName.tar.xz"), nextName)
        val expiredManifest =
            TestChannelManifest(
                protocol = 1,
                id = "2026.12-m3.30",
                channelSeq = 30,
                updatedAt = "2026-12-01T00:00:00Z",
                runtime = artifactFor(nextName, nextArchive),
                components = setOf(Component.Wine),
            )
        // expiresAt is in the past relative to TEST_NOW_MS (2026-12-19T12:00:00Z)
        serveSignedManifest(expiredManifest, expiresAt = "2026-12-10T00:00:00Z")

        val bundled = recipe(bundledArchive, id = "2026.12-m3.29", channelSeq = 29, shaderCacheUrl = baseUrl)
        val manager =
            manager(
                bundled,
                backgroundScope,
                trustedPublicKeys = mapOf(TEST_KEY_ID to TEST_PUBLIC_KEY),
            )
        manager.state.first { it !is RuntimeState.Checking }

        val check = manager.checkForUpdates(force = true)
        assertTrue(
            "expected Failed(rejected_expired), got $check",
            check is UpdateCheckResult.Failed && check.status == "rejected_expired",
        )
        assertNull(manager.availableUpdate.value)
        assertTrue(manager.applyUpdate() is RuntimeSwitchResult.Unavailable)
    }

    @Test
    fun `cached-manifest race during applyUpdate commits exact staged version, not concurrent newer cache`() = runTest {
        val bundledArchive = buildArchive(File(paths.sideload!!, "$NAME.tar.xz"), NAME)
        val rt30Name = "amphora-wine-11.0-r30"
        val rt30Archive = buildArchive(File(paths.sideload!!, "$rt30Name.tar.xz"), rt30Name)
        val rt31Name = "amphora-wine-11.0-r31"
        val rt31Archive = buildArchive(File(paths.sideload!!, "$rt31Name.tar.xz"), rt31Name)

        val manifest30 =
            TestChannelManifest(
                protocol = 1,
                id = "2026.12-m3.30",
                channelSeq = 30,
                updatedAt = "2026-12-13T14:00:00Z",
                runtime = artifactFor(rt30Name, rt30Archive),
                components = setOf(Component.Wine),
            )
        val manifest31 =
            TestChannelManifest(
                protocol = 1,
                id = "2026.12-m3.31",
                channelSeq = 31,
                updatedAt = "2026-12-14T14:00:00Z",
                runtime = artifactFor(rt31Name, rt31Archive),
                components = setOf(Component.Wine),
            )
        serveSignedManifest(manifest30)

        var interceptStaging = false
        val stagingStarted = CountDownLatch(1)
        val allowStagingFinish = CountDownLatch(1)
        val bundled = recipe(bundledArchive, id = "2026.12-m3.29", channelSeq = 29, shaderCacheUrl = baseUrl)
        val manager =
            manager(
                bundled,
                backgroundScope,
                freeBytes = 10L shl 30,
                freeSpaceProvider = {
                    if (interceptStaging) {
                        interceptStaging = false
                        stagingStarted.countDown()
                        allowStagingFinish.await(5, TimeUnit.SECONDS)
                    }
                    10L shl 30
                },
                trustedPublicKeys = mapOf(TEST_KEY_ID to TEST_PUBLIC_KEY),
            )
        manager.state.first { it !is RuntimeState.Checking }
        manager.install()
        manager.state.first { it is RuntimeState.Ready }

        assertTrue(manager.checkForUpdates(force = true) is UpdateCheckResult.Available)
        interceptStaging = true
        val applyDeferred = async(Dispatchers.IO) { manager.applyUpdate() }

        // Wait until v30 ticket is prepared and staging is in flight, then overwrite channel cache with v31!
        assertTrue(stagingStarted.await(5, TimeUnit.SECONDS))
        serveSignedManifest(manifest31)
        val midFlightCheck = manager.checkForUpdates(force = true)
        assertTrue(
            "expected v31 cached mid-flight, got $midFlightCheck",
            midFlightCheck is UpdateCheckResult.Available,
        )
        allowStagingFinish.countDown()

        val switched = applyDeferred.await()
        assertTrue("expected Switched to v30, got $switched", switched is RuntimeSwitchResult.Switched)
        assertEquals("2026.12-m3.30", (switched as RuntimeSwitchResult.Switched).recipeId)
        assertEquals("2026.12-m3.30", manager.recipe.value.id)
        assertEquals(rt30Name, manager.current?.manifest?.name)
        assertEquals("2026.12-m3.31", manager.availableUpdate.value?.recipeId)
        assertTrue("disk must have v30", File(paths.runtimes, rt30Name).isDirectory)
        assertFalse("v31 was never staged and must not exist on disk", File(paths.runtimes, rt31Name).exists())
    }

    @Test
    fun `startup recovery sweeps staging and trash and keeps active channel offline past expiresAt`() = runTest {
        val bundledArchive = buildArchive(File(paths.sideload!!, "$NAME.tar.xz"), NAME)
        val nextName = "amphora-wine-11.0-offline"
        val nextArchive = buildArchive(File(paths.sideload!!, "$nextName.tar.xz"), nextName)
        val manifest =
            TestChannelManifest(
                protocol = 1,
                id = "2026.12-m3.30",
                channelSeq = 30,
                updatedAt = "2026-12-13T14:00:00Z",
                runtime = artifactFor(nextName, nextArchive),
                components = setOf(Component.Wine),
            )
        serveSignedManifest(manifest, expiresAt = "2027-01-01T00:00:00Z")

        val bundled = recipe(bundledArchive, id = "2026.12-m3.29", channelSeq = 29, shaderCacheUrl = baseUrl)
        val manager =
            manager(
                bundled,
                backgroundScope,
                trustedPublicKeys = mapOf(TEST_KEY_ID to TEST_PUBLIC_KEY),
            )
        manager.state.first { it !is RuntimeState.Checking }
        manager.install()
        manager.state.first { it is RuntimeState.Ready }
        assertTrue(manager.checkForUpdates(force = true) is UpdateCheckResult.Available)
        assertTrue(manager.applyUpdate() is RuntimeSwitchResult.Switched)

        // Leave staging/trash leftovers behind as if a prior process crashed mid-install.
        val strayStaging = File(paths.runtimes, ".staging-crash").apply { mkdirs() }
        val strayTrash = File(paths.runtimes, ".trash-crash").apply { mkdirs() }
        File(strayStaging, "tmp").writeText("x")
        File(strayTrash, "tmp").writeText("y")

        val (_, recoveredRecipe, recoveredSource) =
            RuntimeManager.recoverStartup(
                bundled = bundled,
                paths = paths,
                trustedPublicKeys = mapOf(TEST_KEY_ID to TEST_PUBLIC_KEY),
            )
        assertEquals(RuntimeSource.Channel, recoveredSource)
        assertEquals("2026.12-m3.30", recoveredRecipe.id)
        assertFalse(strayStaging.exists())
        assertFalse(strayTrash.exists())
    }

    @Test
    fun `shared sessionGuardLock serializes applyUpdate against concurrent session launch`() = runTest {
        val bundledArchive = buildArchive(File(paths.sideload!!, "$NAME.tar.xz"), NAME)
        val nextName = "amphora-wine-11.0-guarded"
        val nextArchive = buildArchive(File(paths.sideload!!, "$nextName.tar.xz"), nextName)
        serveSignedManifest(
            TestChannelManifest(
                protocol = 1,
                id = "2026.12-m3.30",
                channelSeq = 30,
                updatedAt = "2026-12-13T14:00:00Z",
                runtime = artifactFor(nextName, nextArchive),
                components = setOf(Component.Wine),
            ),
        )

        val sharedLock = Mutex()
        var busy = false
        val bundled = recipe(bundledArchive, id = "2026.12-m3.29", channelSeq = 29, shaderCacheUrl = baseUrl)
        val manager =
            manager(
                bundled,
                backgroundScope,
                sessionBusy = { busy },
                sessionGuardLock = sharedLock,
                trustedPublicKeys = mapOf(TEST_KEY_ID to TEST_PUBLIC_KEY),
            )
        manager.state.first { it !is RuntimeState.Checking }
        manager.install()
        manager.state.first { it is RuntimeState.Ready }
        assertTrue(manager.checkForUpdates(force = true) is UpdateCheckResult.Available)

        // Hold the shared lock (as SessionController does while transitioning launching = true).
        val applyResult =
            sharedLock.withLock {
                val pending = async(Dispatchers.IO) { manager.applyUpdate() }
                busy = true
                pending
            }.await()
        assertTrue("expected Busy after lock handoff, got $applyResult", applyResult is RuntimeSwitchResult.Busy)
        assertEquals("2026.12-m3.29", manager.recipe.value.id)
    }

    @Test
    fun `mid-extraction cancel interrupts Rust installTicket promptly and cleans staging`() = runTest {
        // 64 MiB of zeros compresses to ~10 KiB .tar.xz but yields ~64 1-MiB extract progress ticks.
        val bigName = "amphora-wine-11.0-big"
        val bigBytes = ByteArray(64 * 1024 * 1024)
        val extra = linkedMapOf("lib/big.bin" to bigBytes)
        val bigArchive = buildArchiveWithRaw(File(paths.sideload!!, "$bigName.tar.xz"), bigName, extra)
        val bigArtifact =
            RuntimeArtifact(
                name = bigName,
                url = "https://example.invalid/$bigName.tar.xz",
                sha256 = sha256(bigArchive),
                size = bigArchive.length(),
                files = PAYLOAD.size + 1,
                bytes = PAYLOAD.values.sumOf { it.encodeToByteArray().size.toLong() } + bigBytes.size.toLong(),
            )
        val bigRecipe =
            Recipe(
                id = "test-big",
                channelSeq = 1,
                runtime = bigArtifact,
                components = setOf(Component.Wine),
            )
        val manager = manager(bigRecipe, backgroundScope)
        manager.state.first { it !is RuntimeState.Checking }

        manager.install()
        manager.state.first { it is RuntimeState.Working && it.phase == InstallPhase.Extracting }
        manager.cancel()
        val settled = manager.state.first { it !is RuntimeState.Working }
        assertTrue("expected Missing after mid-extract cancel, got $settled", settled is RuntimeState.Missing)
        val stagingLeft = paths.runtimes.listFiles()?.filter { it.name.startsWith(".staging-") }.orEmpty()
        assertEquals("staging must be cleaned on cancel", emptyList<File>(), stagingLeft)
        assertFalse("runtime must not be committed after cancel", File(paths.runtimes, bigName).exists())
    }

    @Test
    fun `fresh install direct OTA upgrade refuses offline rollback when bundled is absent and keeps OTA intact`() =
        runTest {
            val bundledArchive = buildArchive(File(temp.root, "$NAME.tar.xz"), NAME)
            val nextName = "amphora-wine-11.0-direct"
            val nextArchive = buildArchive(File(paths.sideload!!, "$nextName.tar.xz"), nextName)
            serveSignedManifest(
                TestChannelManifest(
                    protocol = 1,
                    id = "2026.12-m3.30",
                    channelSeq = 30,
                    updatedAt = "2026-12-13T14:00:00Z",
                    runtime = artifactFor(nextName, nextArchive),
                    components = setOf(Component.Wine),
                ),
            )

            // Do NOT install bundled runtime; jump straight to OTA v30.
            val bundled = recipe(bundledArchive, id = "2026.12-m3.29", channelSeq = 29, shaderCacheUrl = baseUrl)
            val manager =
                manager(
                    bundled,
                    backgroundScope,
                    trustedPublicKeys = mapOf(TEST_KEY_ID to TEST_PUBLIC_KEY),
                )
            manager.state.first { it !is RuntimeState.Checking }
            assertTrue(manager.checkForUpdates(force = true) is UpdateCheckResult.Available)
            assertTrue(manager.applyUpdate() is RuntimeSwitchResult.Switched)

            // H3: bundled is NOT on disk, so canRollback must be false and rollback() must refuse safely.
            assertFalse("canRollback must be false when bundled is absent", manager.canRollback.value)
            val rb = manager.rollback()
            assertTrue("expected Unavailable when bundled absent, got $rb", rb is RuntimeSwitchResult.Unavailable)
            assertEquals("2026.12-m3.30", manager.recipe.value.id)
            assertEquals(RuntimeSource.Channel, manager.source.value)
            assertTrue("active OTA runtime must remain intact", File(paths.runtimes, nextName).isDirectory)
            assertTrue(manager.state.value is RuntimeState.Ready)
        }

    @Test
    fun `startup refresh preserves cached pending OTA partial download for cross-process resume`() = runTest {
        val bundledArchive = buildArchive(File(paths.sideload!!, "$NAME.tar.xz"), NAME)
        val nextName = "amphora-wine-11.0-resume-ota"
        val nextArchive = buildArchive(File(temp.root, "$nextName.tar.xz"), nextName)
        serveSignedManifest(
            TestChannelManifest(
                protocol = 1,
                id = "2026.12-m3.30",
                channelSeq = 30,
                updatedAt = "2026-12-13T14:00:00Z",
                runtime = artifactFor(nextName, nextArchive),
                components = setOf(Component.Wine),
            ),
        )

        val bundled = recipe(bundledArchive, id = "2026.12-m3.29", channelSeq = 29, shaderCacheUrl = baseUrl)
        val manager =
            manager(
                bundled,
                backgroundScope,
                trustedPublicKeys = mapOf(TEST_KEY_ID to TEST_PUBLIC_KEY),
            )
        manager.state.first { it !is RuntimeState.Checking }
        manager.install()
        manager.state.first { it is RuntimeState.Ready }
        assertTrue(manager.checkForUpdates(force = true) is UpdateCheckResult.Available)

        // Simulate partial OTA download saved before process death.
        paths.downloads.mkdirs()
        val otaPart = File(paths.downloads, "$nextName.tar.xz.part").apply { writeBytes(ByteArray(128) { 7 }) }
        val stalePart = File(paths.downloads, "unrelated-old.tar.xz.part").apply { writeBytes(ByteArray(16)) }

        // Restarted manager runs startup refresh() -> must keep otaPart and remove stalePart!
        val restarted =
            manager(
                bundled,
                backgroundScope,
                trustedPublicKeys = mapOf(TEST_KEY_ID to TEST_PUBLIC_KEY),
            )
        assertTrue(restarted.state.first { it !is RuntimeState.Checking } is RuntimeState.Ready)
        assertTrue("pending OTA .part must survive restart refresh", otaPart.isFile && otaPart.length() == 128L)
        assertFalse("unrelated stale .part should still be cleaned", stalePart.exists())
    }

    @Test
    fun `cancelling applyUpdate caller stops staging cleanly and restores Ready state`() = runTest {
        val baseArchive = buildArchive(File(temp.root, "base.tar.xz"), NAME)
        baseArchive.copyTo(File(paths.sideload!!, "$NAME.tar.xz"), overwrite = true)
        val bundled = recipe(baseArchive, id = "2026.12-m3.1", channelSeq = 1, shaderCacheUrl = baseUrl)
        val nextName = "amphora-wine-cancel-caller"
        val nextArchive = buildArchive(File(temp.root, "next.tar.xz"), nextName)
        nextArchive.copyTo(File(paths.sideload!!, "$nextName.tar.xz"), overwrite = true)

        val stageEntered = java.util.concurrent.CountDownLatch(1)
        val allowFinish = java.util.concurrent.CountDownLatch(1)
        val manager =
            manager(
                bundled,
                backgroundScope,
                trustedPublicKeys = mapOf(TEST_KEY_ID to TEST_PUBLIC_KEY),
                freeSpaceProvider = {
                    if (paths.runtime(NAME).isDirectory) {
                        stageEntered.countDown()
                        allowFinish.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    10L shl 30
                },
            )
        assertTrue(manager.state.first { it !is RuntimeState.Checking } is RuntimeState.Missing)
        manager.install()
        assertTrue(manager.state.first { it is RuntimeState.Ready } is RuntimeState.Ready)

        serveSignedManifest(
            TestChannelManifest(
                protocol = 1,
                id = "2026.12-m3.2",
                channelSeq = 2,
                updatedAt = "2026-12-10T07:00:00Z",
                runtime = artifactFor(nextName, nextArchive),
                components = setOf(Component.Wine),
            ),
        )
        assertTrue(manager.checkForUpdates(force = true) is UpdateCheckResult.Available)

        // N1: cancelling caller coroutine must cancel & join stageJob and settle back to Ready(base)
        val callerJob = launch(Dispatchers.IO) { manager.applyUpdate() }
        assertTrue(stageEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        callerJob.cancel()
        allowFinish.countDown()
        callerJob.join()

        val stateAfterCallerCancel = manager.state.value
        assertTrue(
            "state must return to Ready after caller cancel, got $stateAfterCallerCancel",
            stateAfterCallerCancel is RuntimeState.Ready,
        )
        assertEquals(NAME, (stateAfterCallerCancel as RuntimeState.Ready).runtime.manifest.name)
        assertFalse("orphaned next runtime must not remain active", paths.runtime(nextName).exists())

        // N2: user calling manager.cancel() returns RuntimeSwitchResult.Failed without cancelling caller
        val stageEntered2 = java.util.concurrent.CountDownLatch(1)
        val allowFinish2 = java.util.concurrent.CountDownLatch(1)
        val manager2 =
            manager(
                bundled,
                backgroundScope,
                trustedPublicKeys = mapOf(TEST_KEY_ID to TEST_PUBLIC_KEY),
                freeSpaceProvider = {
                    stageEntered2.countDown()
                    allowFinish2.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    10L shl 30
                },
            )
        assertTrue(manager2.state.first { it !is RuntimeState.Checking } is RuntimeState.Ready)
        val applyResult = async(Dispatchers.IO) { manager2.applyUpdate() }
        assertTrue(stageEntered2.await(5, java.util.concurrent.TimeUnit.SECONDS))
        manager2.cancel()
        allowFinish2.countDown()
        val result = applyResult.await()
        assertTrue(
            "manager.cancel() must yield Failed result to active caller, got $result",
            result is RuntimeSwitchResult.Failed,
        )
        assertTrue("state must settle back to Ready", manager2.state.value is RuntimeState.Ready)
    }

    private fun manager(
        recipe: Recipe,
        scope: kotlinx.coroutines.CoroutineScope,
        sessionBusy: suspend () -> Boolean = { false },
        sessionGuardLock: Mutex = Mutex(),
        freeBytes: Long = 10L shl 30,
        freeSpaceProvider: (File) -> Long = { freeBytes },
        trustedPublicKeys: Map<String, ByteArray> = emptyMap(),
        nowMs: () -> Long = { TEST_NOW_MS },
    ) = RuntimeManager(
        recipe = recipe,
        paths = paths,
        scope = scope,
        io = Dispatchers.IO,
        downloader = Downloader("AmphoraTest", Dispatchers.IO, attempts = 1),
        sessionBusy = sessionBusy,
        sessionGuardLock = sessionGuardLock,
        freeSpace = freeSpaceProvider,
        trustedPublicKeys = trustedPublicKeys,
        nowMs = nowMs,
    )

    private suspend fun artifactFor(
        name: String,
        archive: File,
        urlOverride: String? = null,
        sha256Override: String? = null,
    ): RuntimeArtifact = RuntimeArtifact(
        name = name,
        url =
        urlOverride ?: "https://github.com/amphora-build/amphora-engine/releases/download/$name/$name.tar.xz",
        sha256 = sha256Override ?: sha256(archive),
        size = archive.length(),
        files = PAYLOAD.size,
        bytes = PAYLOAD.values.sumOf { it.encodeToByteArray().size.toLong() },
    )

    private suspend fun recipe(
        archive: File,
        url: String = "$baseUrl/$NAME.tar.xz",
        sha256Override: String? = null,
        id: String = "test-recipe",
        channelSeq: Int = 0,
        shaderCacheUrl: String? = null,
    ): Recipe = Recipe(
        id = id,
        channelSeq = channelSeq,
        shaderCacheUrl = shaderCacheUrl,
        runtime = artifactFor(NAME, archive, urlOverride = url, sha256Override = sha256Override),
        components = setOf(Component.Wine),
    )

    @Serializable
    private data class TestChannelManifest(
        val target: String = RuntimeManifest.TARGET_ANDROID,
        val protocol: Int,
        val id: String,
        val channelSeq: Int = 0,
        val updatedAt: String,
        val runtime: RuntimeArtifact,
        val components: Set<Component> = emptySet(),
        val mono: AddonArtifact? = null,
        val notes: String? = null,
    )

    @Serializable
    private data class TestChannelMeta(
        val target: String,
        val protocol: Int,
        val id: String,
        val sha256: String,
        val size: Long,
        val updatedAt: String,
        val expiresAt: String,
        val signature: String,
        val keyId: String,
    )

    private fun serveSignedManifest(
        manifest: TestChannelManifest,
        expiresAt: String = DEFAULT_EXPIRES_AT,
        target: String = RuntimeManifest.TARGET_ANDROID,
    ) {
        val bodyBytes = AmphoraJson.encodeToString(TestChannelManifest.serializer(), manifest).toByteArray()
        val sha = MessageDigest.getInstance("SHA-256").digest(bodyBytes).joinToString("") { "%02x".format(it) }
        val payload =
            "amphora-channel-v1\nruntime\n$target\np${manifest.protocol}\n$sha\n${bodyBytes.size}\n${manifest.updatedAt}\n$expiresAt"
                .toByteArray(Charsets.UTF_8)
        val priv =
            KeyFactory.getInstance("Ed25519")
                .generatePrivate(EdECPrivateKeySpec(NamedParameterSpec.ED25519, TEST_SEED))
        val sig =
            Signature.getInstance("Ed25519").run {
                initSign(priv)
                update(payload)
                sign()
            }.joinToString("") { "%02x".format(it) }
        val meta =
            TestChannelMeta(
                target = target,
                protocol = manifest.protocol,
                id = manifest.id,
                sha256 = sha,
                size = bodyBytes.size.toLong(),
                updatedAt = manifest.updatedAt,
                expiresAt = expiresAt,
                signature = sig,
                keyId = TEST_KEY_ID,
            )
        val metaBytes = AmphoraJson.encodeToString(TestChannelMeta.serializer(), meta).toByteArray()
        val metaPath = "/v1/runtime/$target/p${manifest.protocol}.meta.json"
        val bodyPath = "/v1/runtime/$target/p${manifest.protocol}.json"
        runCatching { server.removeContext(metaPath) }
        runCatching { server.removeContext(bodyPath) }
        server.createContext(metaPath) { ex ->
            ex.sendResponseHeaders(200, metaBytes.size.toLong())
            ex.responseBody.use { it.write(metaBytes) }
        }
        server.createContext(bodyPath) { ex ->
            ex.sendResponseHeaders(200, bodyBytes.size.toLong())
            ex.responseBody.use { it.write(bodyBytes) }
        }
    }

    private fun buildArchive(dest: File, name: String = NAME): File = buildArchiveWithRaw(dest, name, emptyMap())

    private fun buildArchiveWithRaw(dest: File, name: String, extraRaw: Map<String, ByteArray>): File {
        val totalFiles = PAYLOAD.size + extraRaw.size
        val totalBytes =
            PAYLOAD.values.sumOf { it.encodeToByteArray().size.toLong() } + extraRaw.values.sumOf { it.size.toLong() }
        val manifest =
            RuntimeManifest(
                target = RuntimeManifest.TARGET_ANDROID,
                name = name,
                abi = "arm64-v8a",
                minSdk = 30,
                wine = WineInfo("11.0", "deadbeef", "wine-11.0", listOf("aarch64")),
                loader = "lib/wine/aarch64-unix/wine",
                server = "bin/wineserver",
                libraryPath = listOf("lib", "lib/wine/aarch64-unix"),
                files = totalFiles,
                bytes = totalBytes,
            )
        val tar = TarWriter()
        tar.file(
            RuntimeManifest.FILE_NAME,
            AmphoraJson.encodeToString(RuntimeManifest.serializer(), manifest),
            MODE_FILE,
        )
        for ((rel, text) in PAYLOAD) {
            tar.file(rel, text, if (rel in EXECUTABLES) MODE_EXEC else MODE_FILE)
        }
        for ((rel, raw) in extraRaw) {
            tar.file(rel, raw, MODE_FILE)
        }
        tar.end()
        XZOutputStream(dest.outputStream(), LZMA2Options(1)).use { it.write(tar.bytes()) }
        return dest
    }

    private companion object {
        const val NAME = "amphora-wine-11.0-test"
        const val TEST_NOW_MS = 1797681600000L // 2026-12-19T12:00:00Z
        const val DEFAULT_EXPIRES_AT = "2027-01-18T12:00:00Z"
        val PAYLOAD =
            linkedMapOf(
                "lib/wine/aarch64-unix/wine" to "loader",
                "bin/wineserver" to "server",
                "lib/libfreetype.so" to "ft",
            )
        val EXECUTABLES = setOf("lib/wine/aarch64-unix/wine", "bin/wineserver")
        const val TEST_KEY_ID = "test-runtime-2026"
        val TEST_SEED =
            "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60".chunked(2)
                .map { it.toInt(16).toByte() }.toByteArray()
        val TEST_PUBLIC_KEY =
            "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a".chunked(2)
                .map { it.toInt(16).toByte() }.toByteArray()
    }
}
