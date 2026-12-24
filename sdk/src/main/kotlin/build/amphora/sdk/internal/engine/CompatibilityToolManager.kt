package build.amphora.sdk.internal.engine

import android.content.Context
import android.net.Uri
import build.amphora.core.CancelToken
import build.amphora.core.ExtractObserver
import build.amphora.core.ExtractProgress
import build.amphora.core.RuntimeStoreException
import build.amphora.sdk.engine.InstalledRuntime
import build.amphora.sdk.engine.Recipe
import build.amphora.sdk.engine.RuntimeArtifact
import build.amphora.sdk.internal.engine.CoreRuntimeBridge.toCore
import build.amphora.sdk.internal.engine.CoreRuntimeBridge.toSdk
import build.amphora.sdk.internal.io.writeTextAtomically
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** A complete, installed Amphora-compatible Proton/Wine runtime selectable for one game. */
public data class ImportedCompatibilityTool(
    public val id: String,
    public val name: String,
    public val version: String,
    public val abi: String,
    public val minSdk: Int,
    public val sha256: String,
)

/**
 * Imports and selects complete compatibility runtimes, similar to Steam Compatibility Tools.
 *
 * This accepts only Amphora runtime archives targeting Android ARM64/Bionic. Standard Steam
 * Proton and Proton-GE desktop archives target Linux x86-64/glibc and cannot be run directly
 * by the Android ARM64/Bionic session host.
 */
public class CompatibilityToolManager(
    context: Context,
    dataRoot: File,
    private val bundledRecipe: Recipe,
    private val sessionBusy: suspend () -> Boolean = { false },
) {
    private val app = context.applicationContext
    private val area = File(dataRoot, "compatibility-tools")
    private val runtimesDir = File(area, "runtimes")
    private val channelDir = File(area, "channel")
    private val incomingDir = File(area, "incoming")
    private val catalogFile = File(area, "catalog.json")
    private val selectionsFile = File(area, "selections.json")
    private val lock = Any()
    private val mutationMutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private val _tools = MutableStateFlow<List<ImportedCompatibilityTool>>(emptyList())
    private val _selections = MutableStateFlow<Map<String, String>>(emptyMap())

    /** Installed compatibility tools, newest imports first. */
    public val tools: StateFlow<List<ImportedCompatibilityTool>> = _tools.asStateFlow()

    /** Per-game tool IDs. Missing entries mean the built-in Amphora runtime. */
    public val selections: StateFlow<Map<String, String>> = _selections.asStateFlow()

    private val store = CoreRuntimeBridge.createStore(
        runtimesDir = runtimesDir,
        channelDir = channelDir,
        bundled = bundledRecipe,
        trustedPublicKeys = CoreRuntimeBridge.defaultTrustedPublicKeysMap(),
    )

    /**
     * Imports an XZ-compressed tar package (.tar.xz or .txz) through SAF, validates its Android target, then
     * installs it with the same Rust RuntimeStore used by Amphora's bundled runtime.
     */
    public suspend fun importTool(uri: Uri): ImportedCompatibilityTool = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            if (sessionBusy()) throw IOException("Cannot import a compatibility tool while a game session is active")
            area.mkdirs()
            incomingDir.mkdirs()
            val archive = File(incomingDir, "import-${UUID.randomUUID()}.tar.xz")
            try {
                val source = app.contentResolver.openInputStream(uri)
                    ?: throw IOException("Android could not open the selected archive")
                source.use { input ->
                    FileOutputStream(archive).use { output ->
                        copyLimited(input, output, MAX_ARCHIVE_BYTES)
                        output.fd.sync()
                    }
                }
                if (archive.length() == 0L) throw IOException("The selected archive is empty")

                val manifest = CompatibilityToolArchive.readManifest(archive)
                val digest = sha256(archive)
                val toolId = digest.take(24)
                val existing = readCatalog()
                if (existing.any { it.artifact.name == manifest.name }) {
                    throw IOException(
                        "A compatibility tool named ${manifest.name} is already installed; use a unique versioned build name",
                    )
                }

                val artifact = RuntimeArtifact(
                    name = manifest.name,
                    url = "file://local-compatibility-tool",
                    sha256 = digest,
                    size = archive.length(),
                    files = manifest.files,
                    bytes = manifest.bytes,
                )
                val ticket = store.ticketForArtifact(
                    recipeId = "compatibility-tool-$toolId",
                    channelSeq = bundledRecipe.channelSeq.coerceAtLeast(0).toUInt(),
                    artifact = artifact.toCore(),
                )
                if (sessionBusy()) {
                    throw IOException(
                        "A game session started before installation; compatibility tool import was stopped",
                    )
                }
                val cancelToken = CancelToken()
                CoreRuntimeBridge.withImmediateCancelHook(onCancel = { cancelToken.cancel() }) {
                    store.installTicket(
                        ticket = ticket,
                        archivePath = archive.absolutePath,
                        observer = object : ExtractObserver {
                            override fun onProgress(progress: ExtractProgress) = Unit
                        },
                        cancel = cancelToken,
                    )
                }

                val record = CompatibilityToolRecord(id = toolId, artifact = artifact)
                try {
                    writeCatalog(existing + record)
                } catch (error: Exception) {
                    runCatching { store.cleanStale(existing.map { it.artifact.name }) }
                    throw error
                }
                refresh()
                _tools.value.firstOrNull { it.id == toolId }
                    ?: throw IOException("Compatibility tool was installed but failed its post-install verification")
            } catch (error: RuntimeStoreException.Cancelled) {
                throw CancellationException("Compatibility tool import cancelled", error)
            } finally {
                archive.delete()
            }
        }
    }

    /** Selects an imported tool for a game, or clears its override when toolId is null. */
    public fun selectForGame(gameId: String, toolId: String?): Boolean = synchronized(lock) {
        if (!SAFE_GAME_ID.matches(gameId)) return false
        if (toolId != null && _tools.value.none { it.id == toolId }) return false
        val updated = readSelections().toMutableMap()
        if (toolId == null) updated.remove(gameId) else updated[gameId] = toolId
        writeSelections(updated)
        _selections.value = updated
        true
    }

    /** Returns the selected tool ID, or null when the built-in Amphora runtime is selected. */
    public fun selectedToolId(gameId: String): String? = synchronized(lock) {
        readSelections()[gameId]?.takeIf { id -> _tools.value.any { it.id == id } }
    }

    /** Removes an imported tool and clears all game selections referring to it. */
    public suspend fun removeTool(toolId: String): Boolean = withContext(Dispatchers.IO) {
        if (!SAFE_TOOL_ID.matches(toolId) || sessionBusy()) return@withContext false
        mutationMutex.withLock {
            if (sessionBusy()) return@withLock false
            val records = readCatalog()
            val record = records.firstOrNull { it.id == toolId } ?: return@withLock false
            val root = runtimesDir.canonicalFile
            val target = File(runtimesDir, record.artifact.name).canonicalFile
            if (!target.toPath().startsWith(root.toPath()) || target == root) {
                return@withLock false
            }
            if (sessionBusy()) return@withLock false
            val keepNames = records.filterNot { it.id == toolId }.map { it.artifact.name }
            if (runCatching { store.cleanStale(keepNames) }.isFailure || target.exists()) {
                return@withLock false
            }
            writeCatalog(records.filterNot { it.id == toolId })
            val updatedSelections = readSelections().filterValues { it != toolId }
            writeSelections(updatedSelections)
            refresh()
            true
        }
    }

    /** Revalidates the on-disk catalog. Safe to call after import/removal or app restart. */
    public fun refresh(): Unit = synchronized(lock) {
        val visible = readCatalog().mapNotNull { record ->
            val installed = runCatching { store.inspectInstalled(record.artifact.toCore())?.toSdk() }.getOrNull()
                ?: return@mapNotNull null
            val manifest = installed.manifest
            ImportedCompatibilityTool(
                id = record.id,
                name = manifest.name,
                version = manifest.wine.upstreamTag.ifBlank { manifest.wine.version },
                abi = manifest.abi,
                minSdk = manifest.minSdk,
                sha256 = record.artifact.sha256,
            )
        }.sortedBy { it.name.lowercase() }
        _tools.value = visible
        val validIds = visible.mapTo(HashSet()) { it.id }
        _selections.value = readSelections().filterValues { it in validIds }
    }

    /**
     * Resolves the selected full runtime for session planning.
     * Re-reads metadata so the SDK process sees changes made by the app's manager instance.
     */
    internal fun selectedForGame(gameId: String): InstalledRuntime? = synchronized(lock) {
        if (!SAFE_GAME_ID.matches(gameId)) return null
        val id = readSelections()[gameId] ?: return null
        val record = readCatalog().firstOrNull { it.id == id } ?: return null
        runCatching { store.inspectInstalled(record.artifact.toCore())?.toSdk() }.getOrNull()
    }

    private fun readCatalog(): List<CompatibilityToolRecord> {
        if (!catalogFile.isFile) return emptyList()
        return runCatching {
            val parsed = json.decodeFromString<CompatibilityToolCatalog>(catalogFile.readText())
            if (parsed.schemaVersion != CATALOG_SCHEMA) {
                emptyList()
            } else {
                parsed.tools
                    .filter { SAFE_TOOL_ID.matches(it.id) && it.id == it.artifact.sha256.take(24) }
            }
        }.getOrDefault(emptyList())
    }

    private fun writeCatalog(records: List<CompatibilityToolRecord>) {
        area.mkdirs()
        writeTextAtomically(
            catalogFile,
            json.encodeToString(CompatibilityToolCatalog(tools = records)),
        )
    }

    private fun readSelections(): Map<String, String> {
        if (!selectionsFile.isFile) return emptyMap()
        return runCatching { json.decodeFromString<Map<String, String>>(selectionsFile.readText()) }
            .getOrDefault(emptyMap())
            .filter { (gameId, toolId) -> SAFE_GAME_ID.matches(gameId) && SAFE_TOOL_ID.matches(toolId) }
    }

    private fun writeSelections(selections: Map<String, String>) {
        area.mkdirs()
        writeTextAtomically(selectionsFile, json.encodeToString(selections.toSortedMap()))
    }

    private fun copyLimited(input: java.io.InputStream, output: FileOutputStream, limit: Long) {
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (count == 0) continue
            total += count.toLong()
            if (total > limit) throw IOException("Compatibility tool archive exceeds the 2 GiB import limit")
            output.write(buffer, 0, count)
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(COPY_BUFFER_BYTES)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count > 0) digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    @Serializable
    private data class CompatibilityToolCatalog(
        val schemaVersion: Int = CATALOG_SCHEMA,
        val tools: List<CompatibilityToolRecord> = emptyList(),
    )

    @Serializable
    private data class CompatibilityToolRecord(val id: String, val artifact: RuntimeArtifact)

    private companion object {
        const val CATALOG_SCHEMA = 1
        const val MAX_ARCHIVE_BYTES = 2L * 1024L * 1024L * 1024L
        const val COPY_BUFFER_BYTES = 64 * 1024
        val SAFE_TOOL_ID = Regex("[a-f0-9]{24}")
        val SAFE_GAME_ID = Regex("[A-Za-z0-9_-][A-Za-z0-9._-]{0,127}")
    }
}
