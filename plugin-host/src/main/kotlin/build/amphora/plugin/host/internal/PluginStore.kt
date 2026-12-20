package build.amphora.plugin.host.internal

import android.util.Log
import build.amphora.plugin.host.ManagedGameRecord
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** An enabled plugin source and the certificate the user pinned (17 §5.3). */
@Serializable
internal data class RegistryEntry(
    val packageName: String,
    val pluginId: String,
    /** Lowercase hex SHA-256 of the pinned signing certificate. */
    val certSha256: String,
    val enabledAt: Long,
    /** Set when the package's certificate stopped matching: auto-disabled until enabled again. */
    val signatureChanged: Boolean = false,
    /** Bound service class name; null for legacy single-service entries written before multi-source support. */
    val serviceName: String? = null,
)

/** An install that has not reached a terminal state, re-attached after a host restart. */
@Serializable
internal data class InstallRecord(
    val installId: String,
    val pluginId: String,
    val sourceGameId: String,
    val variantId: String,
    val installedToken: String? = null,
    val gameDir: String,
    val startedAt: Long,
    val title: String? = null,
    val compatTier: Int = 0,
    val compatNote: String? = null,
    val controllerSupport: Int = 0,
    val preferDirectTouch: Boolean = false,
    val verify: Boolean = false,
    /** Host-generated operation ID persisted before calling `startInstall` (17 §8 / Fable §3.9). */
    val opId: String = "",
    /** True while `startInstall` has been persisted locally but has not yet committed a plugin `installId`. */
    val pendingStart: Boolean = false,
    val allowMetered: Boolean = false,
    /** Optional catalog-reported app id carried into `library.add` on completion. */
    val steamAppId: Long = 0L,
    /** True when a Wasm install was explicitly paused by the user. */
    val paused: Boolean = false,
)

@Serializable
internal data class RegistryFile(val format: Int = 1, val plugins: List<RegistryEntry> = emptyList())

@Serializable
internal data class InstallsFile(val format: Int = 1, val installs: List<InstallRecord> = emptyList())

@Serializable
internal data class GamesFile(val format: Int = 1, val games: Map<String, ManagedGameRecord> = emptyMap())

internal val PluginHostJson: Json =
    Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
        prettyPrint = true
        prettyPrintIndent = "  "
    }

/**
 * `plugin-host/registry.json`, `installs.json` and `games.json` under [dir]. Writes are atomic;
 * an unreadable file is kept aside as `<name>.corrupt-<time>` and read as empty. Not thread-safe:
 * the caller serializes access.
 */
internal class PluginStore(val dir: File) {
    val registryFile: File = File(dir, "registry.json")
    val installsFile: File = File(dir, "installs.json")
    val gamesFile: File = File(dir, "games.json")

    fun readRegistry(): List<RegistryEntry> = read(registryFile, RegistryFile.serializer())?.plugins.orEmpty()

    fun writeRegistry(entries: List<RegistryEntry>) {
        val sorted = entries.sortedWith(compareBy<RegistryEntry>({ it.packageName }, { it.pluginId }))
        write(registryFile, RegistryFile.serializer(), RegistryFile(plugins = sorted))
    }

    fun readInstalls(): List<InstallRecord> = read(installsFile, InstallsFile.serializer())?.installs.orEmpty()

    fun writeInstalls(installs: List<InstallRecord>) {
        write(installsFile, InstallsFile.serializer(), InstallsFile(installs = installs))
    }

    fun readGames(): Map<String, ManagedGameRecord> = read(gamesFile, GamesFile.serializer())?.games.orEmpty()

    fun writeGames(games: Map<String, ManagedGameRecord>) {
        write(gamesFile, GamesFile.serializer(), GamesFile(games = games.toSortedMap()))
    }

    private fun <T> read(file: File, serializer: KSerializer<T>): T? {
        if (!file.isFile) return null
        return try {
            PluginHostJson.decodeFromString(serializer, file.readText())
        } catch (e: SerializationException) {
            setAside(file, e)
        } catch (e: IllegalArgumentException) {
            setAside(file, e)
        } catch (e: IOException) {
            Log.e(TAG, "cannot read ${file.name}", e)
            throw e
        }
    }

    private fun setAside(file: File, e: Exception): Nothing? {
        Log.e(TAG, "${file.name} is unreadable; keeping it aside", e)
        file.renameTo(File(file.parentFile, "${file.name}.corrupt-${System.currentTimeMillis()}"))
        return null
    }

    private fun <T> write(file: File, serializer: KSerializer<T>, value: T) {
        writeAtomically(file, PluginHostJson.encodeToString(serializer, value).encodeToByteArray())
    }
}

/**
 * Replaces [file] with [bytes] so a reader sees the old or the new content, never a torn write:
 * write a sibling temp file, fsync it, rename it over the target.
 */
internal fun writeAtomically(file: File, bytes: ByteArray) {
    val dir = file.absoluteFile.parentFile ?: throw IOException("no parent directory: $file")
    if (!dir.isDirectory && !dir.mkdirs()) throw IOException("cannot create $dir")
    val tmp = File.createTempFile(".${file.name}.", ".tmp", dir)
    try {
        FileOutputStream(tmp).use { out ->
            out.write(bytes)
            out.fd.sync()
        }
        if (!tmp.renameTo(file)) throw IOException("cannot replace $file")
    } catch (t: Throwable) {
        tmp.delete()
        throw t
    }
}

internal const val TAG: String = "amphora-plugin"
