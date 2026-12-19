package build.amphora.sdk.internal.engine

import build.amphora.core.AddonArtifact as CoreAddonArtifact
import build.amphora.core.BundledRuntimeRef
import build.amphora.core.ChannelRuntimeManifest
import build.amphora.core.ChannelSyncConfig
import build.amphora.core.ChannelSyncStatus
import build.amphora.core.ChannelSyncStep
import build.amphora.core.D3dInfo as CoreD3dInfo
import build.amphora.core.FexInfo as CoreFexInfo
import build.amphora.core.FossilizeInfo as CoreFossilizeInfo
import build.amphora.core.HttpGetResponse
import build.amphora.core.InstalledRuntimeInfo
import build.amphora.core.MediaInfo as CoreMediaInfo
import build.amphora.core.MesaInfo as CoreMesaInfo
import build.amphora.core.RuntimeArtifact as CoreRuntimeArtifact
import build.amphora.core.RuntimeChannelSession
import build.amphora.core.RuntimeManifest as CoreRuntimeManifest
import build.amphora.core.RuntimeStore
import build.amphora.core.RuntimeStoreConfig
import build.amphora.core.RuntimeTarget
import build.amphora.core.TrustedPublicKey
import build.amphora.core.WglInfo as CoreWglInfo
import build.amphora.core.channelSyncStatusCode
import build.amphora.core.componentFromSlug
import build.amphora.core.defaultTrustedPublicKeys
import build.amphora.sdk.engine.AddonArtifact
import build.amphora.sdk.engine.Component
import build.amphora.sdk.engine.D3dInfo
import build.amphora.sdk.engine.FexInfo
import build.amphora.sdk.engine.FossilizeInfo
import build.amphora.sdk.engine.InstalledRuntime
import build.amphora.sdk.engine.MediaInfo
import build.amphora.sdk.engine.MesaInfo
import build.amphora.sdk.engine.Recipe
import build.amphora.sdk.engine.RuntimeArtifact
import build.amphora.sdk.engine.RuntimeManifest
import build.amphora.sdk.engine.RuntimeUpdate
import build.amphora.sdk.engine.WglInfo
import build.amphora.sdk.engine.WineInfo
import build.amphora.sdk.internal.AmphoraLog
import build.amphora.sdk.internal.settings.CoreSettingsBridge.toSdk
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Thin Android host adapter over `amphora-core` S1 (`RuntimeStore` and
 * `RuntimeChannelSession`): maps between `:sdk`'s public Kotlin data classes
 * and UniFFI records, and provides bounded HTTP GET transport for Sans-I/O channels.
 */
internal object CoreRuntimeBridge {
    internal const val PROTOCOL_VERSION: UInt = 1u
    private const val CONNECT_TIMEOUT_MS: Int = 4_000
    private const val READ_TIMEOUT_MS: Int = 8_000

    internal data class HttpResponse(val code: Int, val bytes: ByteArray)

    internal fun httpGet(url: String, maxBytes: Int): HttpResponse {
        val conn =
            (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Amphora-SDK/1")
                setRequestProperty("Accept", "application/json")
            }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            if (stream == null) return HttpResponse(code, ByteArray(0))
            val out = ByteArrayOutputStream()
            stream.use { input ->
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > maxBytes) error("response exceeds $maxBytes bytes")
                    out.write(buf, 0, n)
                }
            }
            return HttpResponse(code, out.toByteArray())
        } finally {
            conn.disconnect()
        }
    }

    internal data class ChannelSyncResult(val status: ChannelSyncStatus, val manifest: ChannelRuntimeManifest?) {
        val statusCode: String get() = channelSyncStatusCode(status)
    }

    internal fun defaultTrustedPublicKeysMap(): Map<String, ByteArray> =
        defaultTrustedPublicKeys().associate { it.keyId to it.publicKey }

    /**
     * Runs a blocking [block] (e.g. JNA `amphora-core` extraction or `HttpURLConnection` I/O)
     * while wiring immediate coroutine cancellation to [onCancel].
     *
     * Unlike `Job.invokeOnCompletion` (which only fires *after* the blocked thread returns),
     * `suspendCancellableCoroutine.invokeOnCancellation` fires synchronously inside `job.cancel()`
     * even while [block] is actively executing on a thread or single-threaded test dispatcher.
     */
    internal suspend inline fun <T> withImmediateCancelHook(
        crossinline onCancel: () -> Unit,
        crossinline block: suspend () -> T,
    ): T = coroutineScope {
        val completed = AtomicBoolean(false)
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            suspendCancellableCoroutine<Nothing> { cont ->
                cont.invokeOnCancellation {
                    if (!completed.get()) onCancel()
                }
            }
        }
        try {
            block()
        } finally {
            completed.set(true)
            watcher.cancel()
        }
    }

    internal fun createStore(
        runtimesDir: File,
        channelDir: File,
        bundled: Recipe,
        trustedPublicKeys: Map<String, ByteArray>,
    ): RuntimeStore = RuntimeStore(
        RuntimeStoreConfig(
            runtimesDir = runtimesDir.path,
            channelDir = channelDir.path,
            target = RuntimeTarget.ANDROID_ARM64_BIONIC,
            protocol = PROTOCOL_VERSION,
            bundled = BundledRuntimeRef(
                recipeId = bundled.id,
                channelSeq = bundled.channelSeq.coerceAtLeast(0).toUInt(),
                artifact = bundled.runtime.toCore(),
            ),
            trustedKeys = trustedPublicKeys.toCoreKeys(),
        ),
    )

    internal fun syncChannel(
        baseUrl: String?,
        channelDir: File,
        trustedPublicKeys: Map<String, ByteArray>,
        force: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        protocol: UInt = PROTOCOL_VERSION,
        httpGet: (url: String, maxBytes: Int) -> HttpResponse = CoreRuntimeBridge::httpGet,
    ): ChannelSyncResult {
        val session = RuntimeChannelSession(
            ChannelSyncConfig(
                baseUrl = baseUrl,
                channelDir = channelDir.path,
                target = RuntimeTarget.ANDROID_ARM64_BIONIC,
                protocol = protocol,
                trustedKeys = trustedPublicKeys.toCoreKeys(),
                force = force,
            ),
        )
        return session.use { s ->
            var step = s.begin(nowMs)
            while (step is ChannelSyncStep.Fetch) {
                val req = step.request
                step = try {
                    val resp = httpGet(req.url, req.maxBytes.toInt())
                    s.advance(HttpGetResponse(resp.code.toUShort(), resp.bytes), nowMs)
                } catch (e: CancellationException) {
                    // L13: never record an error backoff when the caller cancels sync.
                    throw e
                } catch (e: Exception) {
                    AmphoraLog.w("runtime-channel: sync failed", e)
                    s.failTransport(e.message ?: e.javaClass.simpleName, nowMs)
                }
            }
            val done = step as ChannelSyncStep.Done
            ChannelSyncResult(done.status, done.manifest)
        }
    }

    internal fun Map<String, ByteArray>.toCoreKeys(): List<TrustedPublicKey> =
        entries.map { (id, bytes) -> TrustedPublicKey(id, bytes) }

    internal fun RuntimeArtifact.toCore(): CoreRuntimeArtifact = CoreRuntimeArtifact(
        name = name,
        url = url,
        sha256 = sha256,
        size = size.toULong(),
        files = files.toULong(),
        bytes = bytes.toULong(),
    )

    internal fun CoreRuntimeArtifact.toSdk(): RuntimeArtifact = RuntimeArtifact(
        name = name,
        url = url,
        sha256 = sha256,
        size = size.toLong(),
        files = files.toInt(),
        bytes = bytes.toLong(),
    )

    internal fun CoreAddonArtifact.toSdk(): AddonArtifact = AddonArtifact(
        name = name,
        version = version,
        url = url,
        sha256 = sha256,
        size = size.toLong(),
        files = files.toInt(),
        bytes = bytes.toLong(),
    )

    internal fun InstalledRuntimeInfo.toSdk(): InstalledRuntime = InstalledRuntime(
        manifest = manifest.toSdk(),
        dir = File(dir),
    )

    internal fun CoreRuntimeManifest.toSdk(): RuntimeManifest = RuntimeManifest(
        target = when (target) {
            RuntimeTarget.ANDROID_ARM64_BIONIC -> RuntimeManifest.TARGET_ANDROID
            RuntimeTarget.MACOS_ARM64_DARWIN -> "macos-arm64-darwin"
        },
        name = name,
        abi = abi,
        minSdk = minSdk?.toInt() ?: 0,
        wine = WineInfo(
            version = wine.version,
            commit = wine.commit,
            upstreamTag = wine.upstreamTag ?: wine.tag ?: "",
            archs = wine.archs,
        ),
        fex = fex?.toSdk(),
        dxvk = dxvk?.toSdk(),
        vkd3d = vkd3d?.toSdk(),
        mesa = mesa?.toSdk(),
        media = media?.toSdk(),
        fossilize = fossilize?.toSdk(),
        loader = loader,
        server = server,
        libraryPath = libraryPath,
        files = files.toInt(),
        bytes = bytes.toLong(),
    )

    private fun CoreFexInfo.toSdk(): FexInfo = FexInfo(version = version, commit = commit)

    private fun CoreD3dInfo.toSdk(): D3dInfo = D3dInfo(version = version, commit = commit, dir = dir, dlls = dlls)

    private fun CoreWglInfo.toSdk(): WglInfo = WglInfo(dir = dir, dlls = dlls)

    private fun CoreMesaInfo.toSdk(): MesaInfo = MesaInfo(
        version = version,
        vulkanDriver = vulkanDriver,
        wgl = wgl?.toSdk(),
        vulkanWrapper = vulkanWrapper,
        wrapperCommit = wrapperCommit,
    )

    private fun CoreMediaInfo.toSdk(): MediaInfo = MediaInfo(
        gstreamerVersion = gstreamerVersion.orEmpty(),
        ffmpegVersion = ffmpegVersion.orEmpty(),
        pluginDir = pluginDir,
    )

    private fun CoreFossilizeInfo.toSdk(): FossilizeInfo = FossilizeInfo(
        commit = commit,
        layer = layer,
        replayer = replayer,
    )

    internal fun ChannelRuntimeManifest.toRecipe(base: Recipe): Recipe = base.copy(
        id = id,
        channelSeq = channelSeq.toInt(),
        runtime = runtime.toSdk(),
        components = components.mapNotNull(::parseComponent).toSet().ifEmpty { setOf(Component.Wine) },
        mono = mono?.toSdk() ?: base.mono,
    )

    internal fun ChannelRuntimeManifest.toPublicUpdate(): RuntimeUpdate = RuntimeUpdate(
        recipeId = id,
        channelSeq = channelSeq.toInt(),
        runtime = runtime.toSdk(),
        updatedAt = updatedAt,
        notes = notes,
    )

    private fun parseComponent(slug: String): Component? = componentFromSlug(slug)?.toSdk()
}
