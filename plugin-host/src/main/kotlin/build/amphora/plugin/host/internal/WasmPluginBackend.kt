package build.amphora.plugin.host.internal

import android.util.Log
import build.amphora.core.CancelToken
import build.amphora.core.InstalledPluginSummary
import build.amphora.core.PluginCatalogPage
import build.amphora.core.PluginGameInfo
import build.amphora.core.PluginRuntimeException
import build.amphora.core.PluginSecretVault
import build.amphora.core.PluginSessionConfig
import build.amphora.core.TransferLimits
import build.amphora.core.TransferObserver
import build.amphora.core.WasmInstallOutcome
import build.amphora.core.WasmInstallRequest
import build.amphora.core.WasmLaunchPlan
import build.amphora.core.WasmLaunchPrepareRequest
import build.amphora.core.WasmPluginRuntime
import build.amphora.core.WasmPluginSession
import build.amphora.plugin.ArtworkKind
import build.amphora.plugin.CatalogFeed
import build.amphora.plugin.CatalogPage
import build.amphora.plugin.GameVariant
import build.amphora.plugin.InstallResult
import build.amphora.plugin.LaunchTargetSpec
import build.amphora.plugin.PluginContract
import build.amphora.plugin.PluginError
import build.amphora.plugin.PluginException
import build.amphora.plugin.PluginInfo
import build.amphora.plugin.SourceGame
import build.amphora.plugin.host.DiscoveredPlugin
import build.amphora.plugin.host.HandshakeResult
import build.amphora.plugin.host.TrustStatus
import build.amphora.plugin.host.WasmPluginBundleInfo
import build.amphora.plugin.pluginError
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Bridges `amphora-core`'s [WasmPluginRuntime] into `:plugin-host` so sandboxed `.apkg` Wasm
 * plugins appear alongside AIDL APK plugins with identical Store, Catalog, Cover, Download,
 * and `prepareLaunch` behavior.
 */
internal class WasmPluginBackend(
    val rootDir: File,
    private val vaultFactory: () -> PluginSecretVault = { WasmAndroidKeystoreVault(File(rootDir, "vault")) },
    private val allowLoopbackTest: Boolean = false,
    private val apiBaseOverride: String? = null,
) {
    private val runtime: WasmPluginRuntime = WasmPluginRuntime(rootDir.path, allowLoopbackTest)
    val partDir: File = File(rootDir, "parts")

    fun listInstalled(): List<DiscoveredPlugin> = runCatching {
        runtime.listInstalled().map { it.toDiscoveredPlugin() }
    }.onFailure { err ->
        Log.w(TAG, "failed to list installed Wasm plugins", err)
    }.getOrDefault(emptyList())

    fun inspectBundle(bundleBytes: ByteArray): WasmPluginBundleInfo {
        val summary = mapWasmError("inspect bundle") { runtime.inspectPackageBundle(bundleBytes) }
        return summary.toBundleInfo()
    }

    fun installBundle(bundleBytes: ByteArray, trustedPublicKeyHex: String): DiscoveredPlugin {
        val normalized = PluginTrust.normalizeCert(trustedPublicKeyHex)
        val summary = mapWasmError("install bundle") {
            runtime.installPackageBundle(bundleBytes, listOf(normalized))
        }
        return summary.toDiscoveredPlugin()
    }

    fun removePlugin(pluginId: String) {
        mapWasmError("remove plugin $pluginId") {
            runtime.removePlugin(pluginId, vaultFactory())
        }
    }

    fun cancelPendingOp(opId: String) {
        runCatching { runtime.cancelPendingOp(opId) }
    }

    /** Removes all `.part` files and `xfer-*` chunk staging directories belonging to [opId]. */
    fun cleanupOpParts(opId: String) {
        if (!partDir.isDirectory || opId.isBlank()) return
        val safe = sanitizeOpFilename(opId)
        val entries = partDir.listFiles() ?: return
        for (entry in entries) {
            val name = entry.name
            val matches =
                name == safe ||
                    name == "$safe.part" ||
                    (name.startsWith("$safe-j") && name.endsWith(".part")) ||
                    name == "xfer-$safe" ||
                    name.startsWith("xfer-$safe-j")
            if (matches) {
                runCatching { deleteTree(entry) }
                    .onFailure { Log.w(TAG, "could not delete staging path ${entry.path}", it) }
            }
        }
    }

    fun openSession(plugin: DiscoveredPlugin, locale: String): WasmBackedSession {
        val http = WasmPluginHttpClient()
        val fetcher = WasmByteFetcher()
        val session = mapWasmError("open session ${plugin.pluginId}") {
            runtime.openSession(
                config =
                PluginSessionConfig(
                    pluginId = plugin.pluginId,
                    locale = locale,
                    apiBaseOverride = apiBaseOverride,
                    recordTranscript = false,
                ),
                http = http,
                vault = vaultFactory(),
                fetcher = fetcher,
                workRunner = WasmJvmWorkRunner(),
            )
        }
        return WasmBackedSession(
            plugin = plugin,
            session = session,
            http = http,
            fetcher = fetcher,
        )
    }

    companion object {
        const val WASM_PACKAGE_PREFIX = "wasm:"
        const val WASM_SERVICE_NAME = "wasm"
        const val MAX_ARTWORK_BYTES: UInt = 8_388_608u

        fun isWasmPackage(packageName: String): Boolean = packageName.startsWith(WASM_PACKAGE_PREFIX)

        fun pluginIdFromWasmPackage(packageName: String): String? =
            packageName.takeIf { it.startsWith(WASM_PACKAGE_PREFIX) }?.removePrefix(WASM_PACKAGE_PREFIX)
                ?.takeIf { it.isNotBlank() }

        fun InstalledPluginSummary.toDiscoveredPlugin(): DiscoveredPlugin = DiscoveredPlugin(
            packageName = "$WASM_PACKAGE_PREFIX$pluginId",
            serviceName = WASM_SERVICE_NAME,
            pluginId = pluginId,
            displayName = displayName.ifBlank { pluginId },
            homepage = homepage.takeIf { it.isNotBlank() },
            apiVersion = PluginContract.API_VERSION,
            uid = -1,
            certSha256 = listOf(publisherPublicKeyHex.lowercase()),
            pinnedCertSha256 = publisherPublicKeyHex.lowercase(),
            trust = TrustStatus.Enabled,
            isWasm = true,
            version = version.takeIf { it.isNotBlank() },
            summary = summary.takeIf { it.isNotBlank() },
            allowedDomains = allowedDomains,
            secretDomains = secretDomains,
            allowSecretRead = allowSecretRead,
        )

        fun InstalledPluginSummary.toBundleInfo(): WasmPluginBundleInfo = WasmPluginBundleInfo(
            pluginId = pluginId,
            version = version,
            displayName = displayName.ifBlank { pluginId },
            summary = summary,
            homepage = homepage.takeIf { it.isNotBlank() },
            publisherKeyId = publisherKeyId,
            publisherPublicKeyHex = publisherPublicKeyHex.lowercase(),
            wasmSha256 = wasmSha256.lowercase(),
            wasmSizeBytes = wasmSize.toLong(),
            allowedDomains = allowedDomains,
            secretDomains = secretDomains,
            capabilities = capabilities,
            allowSecretRead = allowSecretRead,
        )

        fun toInstallResult(outcome: WasmInstallOutcome, steamAppId: Long = 0L): InstallResult = InstallResult().apply {
            variantId = outcome.variantId
            buildToken = outcome.buildToken
            this.steamAppId = steamAppId
            launchTargets =
                ArrayList(
                    outcome.launchTargets.map { target ->
                        LaunchTargetSpec().apply {
                            exeRelPath = target.exeRelPath
                            workingDirRel = target.workingDirRel
                            args = target.args.toTypedArray()
                            label = target.label
                            primary = target.primary
                        }
                    },
                )
        }

        private fun sanitizeOpFilename(opId: String): String {
            val cleaned =
                opId.map { c ->
                    if (c.isLetterOrDigit() || c == '-' || c == '_') c else '_'
                }.joinToString("").take(64)
            return cleaned.ifEmpty { "op" }
        }

        fun mapRuntimeException(e: PluginRuntimeException): PluginException {
            val err =
                when (e) {
                    is PluginRuntimeException.PluginException -> {
                        val mappedCode =
                            when (e.code.toInt()) {
                                1 -> PluginError.CODE_UNSUPPORTED
                                2 -> PluginError.CODE_NEEDS_SETUP
                                3 -> PluginError.CODE_NETWORK
                                4 -> PluginError.CODE_STORAGE
                                5 -> PluginError.CODE_NOT_FOUND
                                6 -> PluginError.CODE_IO
                                7 -> PluginError.CODE_CORRUPT
                                else -> PluginError.CODE_UNKNOWN
                            }
                        pluginError(
                            mappedCode,
                            e.userMessage.ifBlank { e.debugMessage.ifBlank { "Plugin error" } },
                            retryable = e.retryable,
                        )
                    }
                    is PluginRuntimeException.SignatureInvalid,
                    is PluginRuntimeException.DigestMismatch,
                    is PluginRuntimeException.InvalidManifest,
                    is PluginRuntimeException.ImportsDisallowed,
                    is PluginRuntimeException.WasmInvalid,
                    is PluginRuntimeException.ProtocolException,
                    -> pluginError(PluginError.CODE_CORRUPT, e.message ?: "Invalid Wasm plugin", retryable = false)
                    is PluginRuntimeException.PermissionDenied ->
                        pluginError(PluginError.CODE_UNSUPPORTED, e.message, retryable = false)
                    is PluginRuntimeException.PluginNotFound ->
                        pluginError(PluginError.CODE_NOT_FOUND, e.message, retryable = false)
                    is PluginRuntimeException.TransferFailed ->
                        pluginError(PluginError.CODE_NETWORK, e.message, retryable = true)
                    is PluginRuntimeException.Io ->
                        pluginError(PluginError.CODE_STORAGE, e.message, retryable = true)
                    is PluginRuntimeException.Cancelled ->
                        pluginError(PluginError.CODE_UNKNOWN, "Operation cancelled", retryable = true)
                    else ->
                        pluginError(PluginError.CODE_UNKNOWN, e.message ?: e.javaClass.simpleName, retryable = true)
                }
            return PluginException(err, e)
        }

        internal inline fun <T> mapWasmError(action: String, block: () -> T): T = try {
            block()
        } catch (e: PluginRuntimeException) {
            Log.w(TAG, "Wasm plugin $action failed: ${e.message}")
            throw mapRuntimeException(e)
        }
    }
}

/** Live handle wrapping one [WasmPluginSession] and its per-session HTTP/transfer adapters. */
internal class WasmBackedSession(
    val plugin: DiscoveredPlugin,
    private val session: WasmPluginSession,
    private val http: WasmPluginHttpClient,
    private val fetcher: WasmByteFetcher,
) {
    private val coverUrls = ConcurrentHashMap<String, String>()

    fun handshake(): HandshakeResult {
        val status = session.status()
        val info =
            PluginInfo().apply {
                pluginId = plugin.pluginId
                displayName = plugin.displayName
                apiVersion = PluginContract.API_VERSION
                implVersion = plugin.version ?: "0.1.0"
                capabilities = status.capabilities.toInt()
                state = if (status.ready) PluginInfo.STATE_READY else PluginInfo.STATE_NEEDS_SETUP
                accountName = status.accountName
                setupHint = status.setupHint
                setupIntent = null
                feeds =
                    ArrayList(
                        status.feeds.map { f ->
                            CatalogFeed().apply {
                                id = f.id
                                label = f.label
                            }
                        },
                    )
            }
        return HandshakeResult(info)
    }

    fun listGames(pageToken: String?, pageSize: Int, cancel: CancelToken): CatalogPage =
        WasmPluginBackend.mapWasmError("listGames") {
            session.listGames(pageToken, pageSize.toUInt(), cancel).toCatalogPage()
        }

    fun listFeedGames(feedId: String, pageToken: String?, pageSize: Int, cancel: CancelToken): CatalogPage =
        WasmPluginBackend.mapWasmError("listFeedGames") {
            session.listFeedGames(feedId, pageToken, pageSize.toUInt(), cancel).toCatalogPage()
        }

    fun searchGames(query: String, pageToken: String?, pageSize: Int, cancel: CancelToken): CatalogPage =
        WasmPluginBackend.mapWasmError("searchGames") {
            session.searchGames(query, pageToken, pageSize.toUInt(), cancel).toCatalogPage()
        }

    fun getGame(sourceGameId: String, cancel: CancelToken): SourceGame? = WasmPluginBackend.mapWasmError("getGame") {
        session.getGame(sourceGameId, cancel)?.toSourceGame()
    }

    fun fetchArtworkBytes(sourceGameId: String, kind: String, cancel: CancelToken): ByteArray? {
        if (kind != ArtworkKind.COVER) return null
        var url = coverUrls[sourceGameId]
        if (url.isNullOrBlank()) {
            val game = runCatching { session.getGame(sourceGameId, cancel) }.getOrNull()
            url = game?.coverUrl?.takeIf { it.isNotBlank() }
            if (url != null) {
                rememberCoverUrl(sourceGameId, url)
            }
        }
        if (url.isNullOrBlank()) return null
        return runCatching {
            session.fetchAllowedUrl(url, WasmPluginBackend.MAX_ARTWORK_BYTES, cancel)
        }.onFailure { err ->
            Log.w(TAG, "fetchArtworkBytes(${plugin.pluginId}/$sourceGameId) failed: ${err.message}")
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    fun installGame(request: WasmInstallRequest, observer: TransferObserver, cancel: CancelToken): WasmInstallOutcome =
        session.installGame(request, observer, cancel)

    fun prepareLaunch(
        request: WasmLaunchPrepareRequest,
        observer: TransferObserver,
        cancel: CancelToken,
    ): WasmLaunchPlan? = WasmPluginBackend.mapWasmError("prepareLaunch") {
        session.prepareLaunch(request, observer, cancel)
    }

    fun cancelNetwork() {
        http.cancelAll()
        fetcher.cancelAll()
    }

    fun close() {
        cancelNetwork()
        runCatching { session.close() }
    }

    private fun rememberCoverUrl(sourceGameId: String, url: String) {
        if (coverUrls.size > MAX_CACHED_COVER_URLS) {
            coverUrls.clear()
        }
        coverUrls[sourceGameId] = url
    }

    private fun PluginCatalogPage.toCatalogPage(): CatalogPage = CatalogPage().apply {
        games = ArrayList(this@toCatalogPage.games.map { it.toSourceGame() })
        nextPageToken = this@toCatalogPage.nextPageToken
    }

    private fun PluginGameInfo.toSourceGame(): SourceGame {
        coverUrl?.takeIf { it.isNotBlank() }?.let { rememberCoverUrl(sourceGameId, it) }
        return SourceGame().apply {
            sourceGameId = this@toSourceGame.sourceGameId
            title = this@toSourceGame.title
            developer = this@toSourceGame.developer
            steamAppId = this@toSourceGame.steamAppId.toLong()
            sizeBytes = this@toSourceGame.sizeBytes.toLong()
            version = this@toSourceGame.version
            unsupportedReason = this@toSourceGame.unsupportedReason
            variants =
                ArrayList(
                    this@toSourceGame.variants.map { v ->
                        GameVariant().apply {
                            id = v.id
                            label = v.label
                            sizeBytes = v.sizeBytes.toLong()
                            buildToken = v.buildToken
                            isDefault = v.isDefault
                        }
                    },
                )
            summary = this@toSourceGame.summary
            storeUrl = this@toSourceGame.storeUrl
            owned = this@toSourceGame.owned
            priceLabel = this@toSourceGame.priceLabel
        }
    }

    companion object {
        private const val MAX_CACHED_COVER_URLS = 512

        fun defaultTransferLimits(concurrency: Int, availableBytes: Long?, maxAttempts: Int = 8): TransferLimits =
            TransferLimits(
                maxConcurrency = concurrency.coerceIn(1, 16).toUInt(),
                maxAttempts = maxAttempts.coerceIn(1, 16).toUInt(),
                baseBackoffMs = 400uL,
                maxBackoffMs = 8_000uL,
                maxBytesPerSec = 0uL,
                minFreeBytes = 0uL,
                availableBytes = availableBytes?.coerceAtLeast(0L)?.toULong(),
            )
    }
}
