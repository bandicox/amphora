package build.amphora.sdk.engine

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** An imported ARM64 Vulkan HAL stored in Amphora's private files directory. */
public data class ImportedVulkanDriver(
    public val id: String,
    public val name: String,
    public val version: String,
    public val abi: String,
    /** Relative path to the Vulkan HAL inside [directory]. */
    public val entry: String,
    public val sha256: String,
    public val directory: File,
    /** Directories containing bundled shared-library dependencies, in loader search order. */
    public val libraryDirectories: List<File>,
    public val supportedGpu: List<String> = emptyList(),
)

/**
 * Imports custom Vulkan HALs through Android's document picker.
 *
 * ZIP packages must include a root driver.json (schemaVersion=1) with name, version,
 * abi="arm64-v8a", and entry. Only shared libraries, the manifest, and text license/readme
 * files are accepted. A standalone library must be named libvulkan_*.so.
 *
 * Import validates archive paths, size limits and the ELF64/AArch64 header. It does not
 * prove Vulkan HAL ABI completeness, symbol availability, dependency resolution, GPU
 * compatibility, or successful runtime loading.
 */
public class VulkanDriverManager internal constructor(context: Context) {
    private val app = context.applicationContext
    private val root = File(app.filesDir, "amphora/vulkan-drivers")
    private val selectionsFile = File(root, "selections.json")
    private val lock = Any()
    private val _drivers = MutableStateFlow<List<ImportedVulkanDriver>>(emptyList())

    /** Currently installed imported drivers, refreshed after every mutation. */
    public val drivers: StateFlow<List<ImportedVulkanDriver>> = _drivers

    init {
        refresh()
    }

    /** Imports a .zip package or standalone libvulkan_*.so into app-private storage. */
    public suspend fun importDriver(uri: Uri): ImportedVulkanDriver = withContext(Dispatchers.IO) {
        root.mkdirs()
        val work = File(root, ".import-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val incoming = File(work, "source.bin")
            val input = app.contentResolver.openInputStream(uri)
                ?: throw IOException("Android could not open the selected file")
            input.use { source ->
                FileOutputStream(incoming).use { target -> copyLimited(source, target, MAX_ARCHIVE_BYTES) }
            }
            val signature = ByteArray(4)
            FileInputStream(incoming).use { it.read(signature) }
            val driver = when {
                signature.contentEquals(ZIP_LOCAL_HEADER) ||
                    signature.contentEquals(ZIP_EMPTY_ARCHIVE) ||
                    signature.contentEquals(ZIP_SPANNED_HEADER) -> importZip(incoming, work)
                signature.contentEquals(ELF_MAGIC) -> {
                    val sourceName = displayName(uri)
                    if (!sourceName.matches(Regex("libvulkan_[A-Za-z0-9_.+-]+\\.so"))) {
                        throw IOException("A standalone library must be named libvulkan_*.so")
                    }
                    importStandalone(incoming, work, sourceName)
                }
                else -> throw IOException("Unsupported file. Select a driver .zip or libvulkan_*.so")
            }
            val destination = File(root, driver.id)
            if (destination.exists()) throw IOException("This exact driver is already imported")
            val ready = File(work, "package")
            if (!ready.renameTo(destination)) throw IOException("Could not commit imported driver to private storage")
            val committed = driver.copy(
                directory = destination,
                libraryDirectories = driver.libraryDirectories.map { File(destination, it.relativeTo(ready).path) },
            )
            refresh()
            committed
        } finally {
            work.deleteRecursively()
        }
    }

    /** Selects an imported driver for one game. Pass null to clear the imported override. */
    public fun selectForGame(gameId: String, driverId: String?): Boolean = synchronized(lock) {
        if (!SAFE_GAME_ID.matches(gameId)) return false
        if (driverId != null && _drivers.value.none { it.id == driverId }) return false
        val selections = readSelections().toMutableMap()
        if (driverId == null) selections.remove(gameId) else selections[gameId] = driverId
        writeSelections(selections)
        true
    }

    /** The imported driver selected for [gameId], if it is still installed. */
    public fun selectedForGame(gameId: String): ImportedVulkanDriver? {
        val id = synchronized(lock) { readSelections()[gameId] } ?: return null
        return _drivers.value.firstOrNull { it.id == id }
    }

    /** Removes one imported package and clears every per-game selection that references it. */
    public suspend fun removeDriver(driverId: String): Boolean = withContext(Dispatchers.IO) {
        if (!SAFE_ID.matches(driverId)) return@withContext false
        synchronized(lock) {
            val directory = File(root, driverId).canonicalFile
            if (!directory.toPath().startsWith(root.canonicalFile.toPath()) || !directory.isDirectory) {
                return@synchronized false
            }
            if (!directory.deleteRecursively()) return@synchronized false
            writeSelections(readSelections().filterValues { it != driverId })
            refresh()
            true
        }
    }

    /** Re-reads the on-disk driver catalog, discarding incomplete or modified packages. */
    public fun refresh() {
        _drivers.value = root.listFiles().orEmpty()
            .filter { it.isDirectory && SAFE_ID.matches(it.name) }
            .mapNotNull(::readInstalled)
            .sortedBy { it.name.lowercase() }
    }

    private fun importStandalone(source: File, work: File, sourceName: String): ImportedVulkanDriver {
        if (source.length() > MAX_SO_BYTES) throw IOException("Driver library exceeds the 128 MiB limit")
        val packageDir = File(work, "package").apply { mkdirs() }
        val target = File(packageDir, sourceName)
        source.copyTo(target)
        validateElf(target)
        val digest = sha256(target)
        writeMetadata(packageDir, "Imported Vulkan HAL", "standalone", sourceName, digest, emptyList(), emptyList())
        return ImportedVulkanDriver(
            id = "driver-${digest.take(16)}",
            name = "Imported Vulkan HAL",
            version = "standalone",
            abi = ABI_ARM64,
            entry = sourceName,
            sha256 = digest,
            directory = packageDir,
            libraryDirectories = emptyList(),
        )
    }

    private fun importZip(source: File, work: File): ImportedVulkanDriver {
        val packageDir = File(work, "package").apply { mkdirs() }
        var total = 0L
        var count = 0
        ZipInputStream(FileInputStream(source).buffered()).use { zip ->
            while (true) {
                val zipEntry = zip.nextEntry ?: break
                count++
                if (count > MAX_ENTRIES) throw IOException("Driver archive contains too many entries")
                val relative = safeArchivePath(zipEntry.name.trimEnd('/'))
                if (zipEntry.isDirectory) {
                    File(packageDir, relative).apply {
                        if (!canonicalFile.toPath().startsWith(packageDir.canonicalFile.toPath())) {
                            throw IOException("Archive path escapes the package directory")
                        }
                        mkdirs()
                    }
                    zip.closeEntry()
                    continue
                }
                val leaf = relative.substringAfterLast('/')
                if (relative != MANIFEST_NAME && !relative.endsWith(".so") &&
                    !leaf.startsWith("LICENSE", ignoreCase = true) &&
                    !leaf.startsWith("README", ignoreCase = true)
                ) {
                    throw IOException("Unsupported file in driver package: $relative")
                }
                val output = File(packageDir, relative)
                if (!output.canonicalFile.toPath().startsWith(packageDir.canonicalFile.toPath())) {
                    throw IOException("Archive path escapes the package directory")
                }
                if (output.exists()) throw IOException("Duplicate archive path: $relative")
                output.parentFile?.mkdirs()
                FileOutputStream(output).use { sink ->
                    total += copyLimited(zip, sink, MAX_UNPACKED_BYTES - total)
                }
                if (total > MAX_UNPACKED_BYTES) throw IOException("Expanded driver package exceeds the size limit")
                zip.closeEntry()
            }
        }

        val manifestFile = File(packageDir, MANIFEST_NAME)
        if (!manifestFile.isFile || manifestFile.length() > MAX_MANIFEST_BYTES) {
            throw IOException("Driver ZIP is missing a small root driver.json manifest")
        }
        val manifest = runCatching { Json.parseToJsonElement(manifestFile.readText()).jsonObject }
            .getOrElse { throw IOException("driver.json is invalid JSON", it) }
        val schema = manifest["schemaVersion"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
        if (schema != 1) throw IOException("Unsupported driver.json schemaVersion")
        val name = manifest["name"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() && it.length <= 80 } ?: throw IOException("driver.json needs a valid name")
        val version = manifest["version"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() && it.length <= 40 } ?: throw IOException("driver.json needs a valid version")
        if (manifest["abi"]?.jsonPrimitive?.contentOrNull != ABI_ARM64) {
            throw IOException("Only ABI arm64-v8a is supported")
        }
        val minApi = manifest["minApi"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
        if (minApi > Build.VERSION.SDK_INT) throw IOException("Driver requires Android API $minApi")
        val entry = safeArchivePath(
            manifest["entry"]?.jsonPrimitive?.contentOrNull ?: throw IOException("driver.json needs an entry path"),
        )
        if (!entry.endsWith(".so")) throw IOException("The entry must be a Vulkan .so library")
        val hal = File(packageDir, entry)
        if (!hal.isFile) throw IOException("Vulkan HAL entry does not exist: $entry")
        val libraries = packageDir.walkTopDown().filter { it.isFile && it.extension == "so" }.toList()
        if (libraries.isEmpty() || libraries.size > MAX_SO_COUNT) throw IOException("Invalid shared-library count")
        libraries.forEach(::validateElf)
        val gpuArray = manifest["supportedGpu"] as? JsonArray
        val supportedGpu = gpuArray?.mapNotNull {
            it.jsonPrimitive.contentOrNull?.trim()?.takeIf(String::isNotEmpty)?.take(64)
        }.orEmpty().take(MAX_GPU_LABELS)
        val digest = sha256(hal)
        val libraryDirs = libraries.map { it.parentFile }.distinct()
            .map { it.relativeTo(packageDir).path }.filter { it.isNotEmpty() }
        writeMetadata(packageDir, name, version, entry, digest, supportedGpu, libraryDirs)
        return ImportedVulkanDriver(
            id = "driver-${digest.take(16)}",
            name = name,
            version = version,
            abi = ABI_ARM64,
            entry = entry,
            sha256 = digest,
            directory = packageDir,
            libraryDirectories = libraryDirs.map { File(packageDir, it) },
            supportedGpu = supportedGpu,
        )
    }

    private fun writeMetadata(
        directory: File,
        name: String,
        version: String,
        entry: String,
        digest: String,
        supportedGpu: List<String>,
        libraryDirs: List<String>,
    ) {
        val metadata = buildJsonObject {
            put("schemaVersion", 1)
            put("name", name)
            put("version", version)
            put("abi", ABI_ARM64)
            put("entry", entry)
            put("sha256", digest)
            putJsonArray("supportedGpu") { supportedGpu.forEach { add(JsonPrimitive(it)) } }
            putJsonArray("libraryDirectories") { libraryDirs.forEach { add(JsonPrimitive(it)) } }
        }
        File(directory, MANIFEST_NAME).writeText(metadata.toString())
    }

    private fun readInstalled(directory: File): ImportedVulkanDriver? = runCatching {
        val manifest = Json.parseToJsonElement(File(directory, MANIFEST_NAME).readText()).jsonObject
        val entry = safeArchivePath(manifest.getValue("entry").jsonPrimitive.content)
        val abi = manifest.getValue("abi").jsonPrimitive.content
        val hal = File(directory, entry).canonicalFile
        require(abi == ABI_ARM64 && hal.isFile && hal.toPath().startsWith(directory.canonicalFile.toPath()))
        require(sha256(hal) == manifest.getValue("sha256").jsonPrimitive.content)
        val libraryDirs = manifest["libraryDirectories"]?.let { element ->
            (element as? JsonArray)?.mapNotNull { item ->
                item.jsonPrimitive.contentOrNull?.let { path ->
                    File(directory, safeArchivePath(path)).canonicalFile.takeIf { file ->
                        file.isDirectory && file.toPath().startsWith(directory.canonicalFile.toPath())
                    }
                }
            }
        }.orEmpty()
        ImportedVulkanDriver(
            id = directory.name,
            name = manifest.getValue("name").jsonPrimitive.content,
            version = manifest.getValue("version").jsonPrimitive.content,
            abi = abi,
            entry = entry,
            sha256 = manifest.getValue("sha256").jsonPrimitive.content,
            directory = directory,
            libraryDirectories = libraryDirs,
            supportedGpu = (manifest["supportedGpu"] as? JsonArray)?.mapNotNull {
                it.jsonPrimitive.contentOrNull
            }.orEmpty(),
        )
    }.getOrNull()

    private fun readSelections(): Map<String, String> = runCatching {
        Json.parseToJsonElement(selectionsFile.readText()).jsonObject.mapNotNull { (game, driver) ->
            driver.jsonPrimitive.contentOrNull?.let { game to it }
        }.toMap()
    }.getOrDefault(emptyMap())

    private fun writeSelections(values: Map<String, String>) {
        root.mkdirs()
        val payload = buildJsonObject { values.forEach { (game, driver) -> put(game, driver) } }
        val temporary = File(root, "selections.json.tmp")
        temporary.writeText(payload.toString())
        if (!temporary.renameTo(selectionsFile)) {
            selectionsFile.delete()
            if (!temporary.renameTo(selectionsFile)) throw IOException("Could not save driver selections")
        }
    }

    private fun validateElf(file: File) {
        if (file.length() < 64L || file.length() > MAX_SO_BYTES) {
            throw IOException("Invalid shared library size: ${file.name}")
        }
        val header = ByteArray(20)
        FileInputStream(file).use {
            if (it.read(header) != header.size) throw IOException("Truncated ELF header")
        }
        if (!header.copyOfRange(0, 4).contentEquals(ELF_MAGIC) ||
            header[4].toInt() != 2 || header[5].toInt() != 1 ||
            (header[18].toInt() and 0xff) != 183 || header[19].toInt() != 0
        ) {
            throw IOException("${file.name} is not a little-endian ELF64 AArch64 library")
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(COPY_BUFFER)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun displayName(uri: Uri): String {
        app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                return cursor.getString(0).orEmpty()
            }
        }
        return uri.lastPathSegment.orEmpty()
    }

    private fun copyLimited(input: java.io.InputStream, output: java.io.OutputStream, limit: Long): Long {
        var copied = 0L
        val buffer = ByteArray(COPY_BUFFER)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            copied += read
            if (copied > limit) throw IOException("Import exceeds the configured size limit")
            output.write(buffer, 0, read)
        }
        return copied
    }

    private fun safeArchivePath(path: String): String {
        if (path.isBlank() || path.startsWith('/') || path.startsWith('\\') || path.contains('\\') ||
            path.contains(':') || path.contains('\u0000')
        ) throw IOException("Unsafe path in driver archive")
        val parts = path.split('/')
        if (parts.any { it.isBlank() || it == "." || it == ".." }) {
            throw IOException("Unsafe path in driver archive")
        }
        return parts.joinToString("/")
    }

    public companion object {
        private const val ABI_ARM64 = "arm64-v8a"
        private const val MANIFEST_NAME = "driver.json"
        private const val MAX_ARCHIVE_BYTES = 256L * 1024L * 1024L
        private const val MAX_UNPACKED_BYTES = 384L * 1024L * 1024L
        private const val MAX_SO_BYTES = 128L * 1024L * 1024L
        private const val MAX_MANIFEST_BYTES = 16L * 1024L
        private const val MAX_ENTRIES = 128
        private const val MAX_SO_COUNT = 24
        private const val MAX_GPU_LABELS = 16
        private const val COPY_BUFFER = 64 * 1024
        private val SAFE_ID = Regex("[a-zA-Z0-9][a-zA-Z0-9._-]{0,95}")
        private val SAFE_GAME_ID = Regex("[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}")
        private val ELF_MAGIC = byteArrayOf(0x7f, 0x45, 0x4c, 0x46)
        private val ZIP_LOCAL_HEADER = byteArrayOf(0x50, 0x4b, 0x03, 0x04)
        private val ZIP_EMPTY_ARCHIVE = byteArrayOf(0x50, 0x4b, 0x05, 0x06)
        private val ZIP_SPANNED_HEADER = byteArrayOf(0x50, 0x4b, 0x07, 0x08)
    }
}
