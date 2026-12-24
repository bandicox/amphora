package build.amphora.sdk.container

import android.content.Context
import android.os.StatFs
import build.amphora.sdk.R
import build.amphora.sdk.engine.InstalledRuntime
import build.amphora.sdk.engine.Recipe
import build.amphora.sdk.internal.AmphoraJson
import build.amphora.sdk.internal.AmphoraLog
import build.amphora.sdk.internal.AmphoraPaths
import build.amphora.sdk.internal.container.DriveMount
import build.amphora.sdk.internal.container.PrefixBuilder
import build.amphora.sdk.internal.container.PrefixDrives
import build.amphora.sdk.internal.container.PrefixInitializer
import build.amphora.sdk.internal.container.PrefixMonoSetup
import build.amphora.sdk.internal.container.PrefixTemplates
import build.amphora.sdk.internal.container.PrefixVersionSetter
import build.amphora.sdk.internal.container.PrepareStep
import build.amphora.sdk.internal.container.TemplateRecord
import build.amphora.sdk.internal.container.WineBoot
import build.amphora.sdk.internal.io.linkTarget
import build.amphora.sdk.internal.io.linkTo
import build.amphora.sdk.internal.io.measureTree
import build.amphora.sdk.internal.io.moveToTrashAndDelete
import build.amphora.sdk.internal.io.readTextOrNull
import build.amphora.sdk.internal.io.writeTextAtomically
import build.amphora.sdk.internal.sdkString
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

/** What we record about a prefix in `<prefix>/.amphora/prefix.json`. */
@Serializable
public data class PrefixRecord(
    val id: String,
    val recipe: String,
    val runtime: String,
    val createdAt: Long,
    /** Made from the template: system files are links into the runtime. False for a prefix Wine filled itself. */
    val thin: Boolean = false,
    /** Which installation of the runtime the links point into. */
    val stamp: Long = 0,
    /** [TemplateRecord.format] the prefix was copied from. */
    val templateFormat: Int = 0,
) {
    internal companion object {
        const val FILE = ".amphora/prefix.json"
    }
}

/** What is on disk for one prefix, and its `C:\users` kept outside it (12 §3.3). */
public data class PrefixInfo(
    val id: String,
    val dir: File,
    /** Null until the first session creates the prefix. */
    val record: PrefixRecord?,
    /** Ready to run in (system.reg exists). */
    val initialized: Boolean,
    /** Bytes in real files: the registry and whatever was installed or modified. Links take no data. */
    val bytes: Long,
    val files: Int,
    val links: Int,
    /**
     * Made for another recipe or runtime: the next launch rebuilds it (keeps
     * `C:\users`, game-written registry keys, and user-placed real files).
     */
    val stale: Boolean,
    /** `C:\users` of this prefix. It is outside the prefix, so a rebuild keeps saves. */
    val userdata: File,
    val userdataBytes: Long,
    val userdataFiles: Int,
)

/**
 * Game-written Windows registry delta (`Software\<vendor>\...`, excluding Wine/OS/Microsoft)
 * serialized as `WINE REGISTRY Version 2` text for save backup and restore.
 */
public data class PrefixRegistrySnapshot(val userReg: String? = null, val systemReg: String? = null) {
    /** True when neither hive carries any exported game registry keys. */
    public val isEmpty: Boolean get() = userReg.isNullOrBlank() && systemReg.isNullOrBlank()
}

/** The template prefixes are made from: built on the device, once per installed runtime. */
public data class TemplateInfo(
    val recipe: String,
    val runtime: String,
    val builtAt: Long,
    /** How long the build took: Wine's own initialization plus linking. */
    val buildMillis: Long,
    val bytes: Long,
    val files: Int,
    val links: Int,
)

/**
 * Wine prefixes (12 §3.3, D13). A prefix is thin: its system files are
 * links into the installed runtime, and the wineserver copies one into the
 * prefix before it is modified (`WINE_COW_STORE`). Only the registry and what
 * a game installs or changes take space.
 *
 * Prefixes are copies of a template that Wine initializes once per runtime
 * ([template]); making one runs nothing. A stale prefix made for another
 * recipe or runtime is rebuilt at the next launch: `C:\users` lives outside
 * the prefix, game-written registry keys are replayed, and user/installer
 * real files under `drive_c` are carried over by content ownership.
 *
 * Ids are separate from game ids, so games can share a prefix: each game has
 * its own, built-in tools run in [build.amphora.sdk.library.Game.DEFAULT_PREFIX].
 *
 * Wine Mono, once installed ([build.amphora.sdk.engine.MonoManager]), is linked
 * into every prefix rather than copied ([syncMono]).
 */
public class PrefixStore internal constructor(
    private val paths: AmphoraPaths,
    recipe: Recipe,
    private val io: CoroutineContext,
    initializer: PrefixInitializer? = null,
    versionSetter: PrefixVersionSetter? = null,
    freeSpace: (File) -> Long = { StatFs(it.path).availableBytes },
    private val context: Context? = null,
    /** The installed Wine Mono directory, or null; read at every prepare. */
    private val mono: () -> File? = { null },
    monoSetup: PrefixMonoSetup? = null,
    private val defaultDrives: () -> List<DriveMount> = { PrefixDrives.discover(context) },
    private val recipeProvider: (() -> Recipe)? = null,
    private val sessionBusy: suspend () -> Boolean = { false },
) {
    private val initialRecipe: Recipe = recipe
    private val recipe: Recipe get() = recipeProvider?.invoke() ?: initialRecipe
    private val wineBoot: WineBoot? = if (initializer == null ||
        versionSetter == null ||
        monoSetup == null
    ) {
        WineBoot(paths, context)
    } else {
        null
    }
    private val templates =
        PrefixTemplates(
            paths,
            initialRecipe,
            initializer ?: requireNotNull(wineBoot),
            freeSpace,
            context,
            recipeProvider = { recipe },
        )
    private val versionSetter: PrefixVersionSetter = versionSetter ?: requireNotNull(wineBoot)
    private val monoSetup: PrefixMonoSetup = monoSetup ?: requireNotNull(wineBoot)
    private val builder = PrefixBuilder(paths)

    /** One change to prefixes or the template at a time. */
    private val lock = Mutex()

    /** What is on disk for prefix [id]: its record, real vs linked bytes, and its `C:\users`. */
    public suspend fun info(id: String): PrefixInfo = withContext(io) { inspect(id, templates.current()) }

    /** Every prefix on disk, and user data whose prefix was deleted; the default prefix first. */
    public suspend fun list(): List<PrefixInfo> = withContext(io) {
        val template = templates.current()
        (names(paths.prefixes) + names(paths.userdata))
            .sortedWith(compareBy<String> { it != DEFAULT }.thenBy { it })
            .map { inspect(it, template) }
    }

    /** The template of this recipe; null until the first launch has built it. */
    public suspend fun template(): TemplateInfo? = withContext(io) {
        templates.current()?.let {
            TemplateInfo(it.recipe, it.runtime, it.builtAt, it.buildMillis, it.bytes, it.files, it.links)
        }
    }

    /**
     * Deletes the prefix; the next launch makes a fresh one. `C:\users`
     * (saves, the user's documents) is kept, and so are the game's own files:
     * links are never followed.
     */
    public suspend fun reset(id: String) {
        check(id)
        lock.withLock {
            check(!sessionBusy()) {
                context.sdkString(
                    R.string.amphora_err_prefix_busy_reset,
                    "Cannot rebuild prefix while a session is running",
                )
            }
            withContext(io) {
                moveToTrashAndDelete(File(paths.prefixes, "${PrefixBuilder.STAGING}$id"), paths.trash)
                moveToTrashAndDelete(paths.prefix(id), paths.trash)
            }
        }
    }

    /** Deletes the prefix and its `C:\users`: everything the game wrote outside its own directory. */
    public suspend fun delete(id: String) {
        check(id)
        lock.withLock {
            check(!sessionBusy()) {
                context.sdkString(
                    R.string.amphora_err_prefix_busy_delete,
                    "Cannot delete prefix while a session is running",
                )
            }
            withContext(io) {
                moveToTrashAndDelete(File(paths.prefixes, "${PrefixBuilder.STAGING}$id"), paths.trash)
                moveToTrashAndDelete(paths.prefix(id), paths.trash)
                moveToTrashAndDelete(paths.userdata(id), paths.trash)
            }
        }
    }

    /**
     * Restores missing Wine `C:\users` template directories and symlinks in [id]'s userdata
     * without overwriting any existing save files (e.g. after restoring a save backup archive).
     */
    public suspend fun repairUserdata(id: String) {
        check(id)
        lock.withLock {
            withContext(io) {
                if (templates.current() == null) return@withContext
                val userdata = paths.userdata(id)
                if (!userdata.exists()) userdata.mkdirs()
                builder.repairUserdata(templates.tree, userdata)
            }
        }
    }

    /**
     * Exports game-written registry keys (`Software\<vendor>\...`, excluding Wine/OS/Microsoft)
     * from prefix [id] for save backup archives (e.g. Unity `PlayerPrefs`).
     */
    public suspend fun exportRegistry(id: String): PrefixRegistrySnapshot {
        check(id)
        return lock.withLock {
            withContext(io) {
                val templateDir = if (templates.current() != null) templates.tree else null
                builder.exportRegistry(id, templateDir)
            }
        }
    }

    /**
     * Restores game-written registry keys from [snapshot] into prefix [id]. Only game-owned
     * `Software\<vendor>` sections are accepted; if the prefix does not exist yet, keys are
     * staged and replayed automatically when the prefix is first created.
     */
    public suspend fun importRegistry(id: String, snapshot: PrefixRegistrySnapshot) {
        check(id)
        if (snapshot.isEmpty) return
        lock.withLock {
            check(!sessionBusy()) {
                context.sdkString(
                    R.string.amphora_err_prefix_busy_reset,
                    "Cannot rebuild prefix while a session is running",
                )
            }
            withContext(io) {
                builder.importRegistry(id, snapshot)
            }
        }
    }

    /**
     * Makes prefix [id] ready for a session with [runtime] and returns its
     * directory: builds the template if this runtime has none yet, (re)builds
     * the prefix unless it is current, and syncs storage drives (`D:` primary
     * shared storage, `E:`+ removable volumes). [onStep] is told what is slow.
     */
    internal suspend fun prepare(
        id: String,
        runtime: InstalledRuntime,
        drives: List<DriveMount> = defaultDrives(),
        windowsVersion: String = DEFAULT_WINDOWS_VERSION,
        useWineMono: Boolean = true,
        onStep: (PrepareStep) -> Unit = {},
    ): File {
        check(id)
        require(windowsVersion in SUPPORTED_WINDOWS_VERSIONS) { "unsupported windows version: $windowsVersion" }
        return lock.withLock {
            withContext(io) {
                val template = templates.ensure(runtime) { onStep(PrepareStep.Template) }
                val dir = paths.prefix(id)
                builder.cleanUp()
                val existing = readRecord(dir)
                if (!current(dir, existing, template)) {
                    onStep(PrepareStep.Prefix)
                    builder.rebuild(
                        templates.tree,
                        PrefixRecord(
                            id = id,
                            recipe = recipe.id,
                            runtime = runtime.manifest.name,
                            createdAt = System.currentTimeMillis(),
                            thin = true,
                            stamp = template.stamp,
                            templateFormat = template.format,
                        ),
                        old = existing,
                    )
                }
                syncDrives(dir, drives)
                applyWindowsVersion(dir, runtime, windowsVersion)
                if (useWineMono) applyMono(dir, runtime, onStep) else linkMono(dir, null)
                dir
            }
        }
    }

    /**
     * The slow steps [prepare] would take for prefix [id] with [runtime] right now (building the
     * template, (re)building the prefix), for launch estimates. A read-only peek: a concurrent
     * change can make it stale, and [prepare] reports what it really does.
     */
    internal suspend fun pendingSteps(id: String, runtime: InstalledRuntime): List<PrepareStep> = withContext(io) {
        check(id)
        val template = templates.current(runtime)
        val dir = paths.prefix(id)
        buildList {
            if (template == null) add(PrepareStep.Template)
            if (template == null || !current(dir, readRecord(dir), template)) add(PrepareStep.Prefix)
        }
    }

    /**
     * Links (or unlinks) Wine Mono in every prefix on disk, e.g. right after it
     * was installed or removed, so no prefix keeps a link to nothing. Its
     * support package is registered at the prefix's next [prepare].
     */
    internal suspend fun syncMono() {
        lock.withLock {
            withContext(io) {
                val target = mono()
                names(paths.prefixes).forEach { linkMono(paths.prefix(it), target) }
            }
        }
    }

    /**
     * Wine's mscoree looks for Mono first in `C:\windows\mono\mono-2.0`
     * (`get_mono_path_local`, then the registry, `WINEDATADIR` and fixed unix
     * paths; there is no environment variable for it), so that is where the
     * installed add-on is linked. The first time a prefix sees a Mono version,
     * its support package is registered too, as wineboot would have; a failure
     * there is logged, recorded and not retried until the prefix is rebuilt:
     * Mono itself runs without it.
     */
    private suspend fun applyMono(prefix: File, runtime: InstalledRuntime, onStep: (PrepareStep) -> Unit) {
        val target = mono()
        linkMono(prefix, target)
        if (target == null || !Files.isSymbolicLink(File(prefix, MONO_LINK).toPath())) return
        val stamp = File(prefix, MONO_FILE)
        val version = target.name
        if (stamp.readTextOrNull()?.trim()?.substringBefore(' ') == version) return
        onStep(PrepareStep.Mono)
        val ok =
            try {
                monoSetup.installMonoSupport(prefix, runtime, File(prefix, MONO_LOG))
                true
            } catch (e: IOException) {
                AmphoraLog.w("wine-mono support package failed in ${prefix.name}", e)
                false
            }
        writeTextAtomically(stamp, if (ok) version else "$version failed")
    }

    /** Points `C:\windows\mono\mono-2.0` at [target], or removes our link when there is none. */
    private fun linkMono(prefix: File, target: File?) {
        val link = File(prefix, MONO_LINK)
        val path = link.toPath()
        val linked = Files.isSymbolicLink(path)
        if (target == null) {
            runCatching { File(prefix, MONO_FILE).delete() }
            if (!linked) return
            Files.delete(path)
            link.parentFile?.takeIf { it.list()?.isEmpty() == true }?.delete()
            return
        }
        if (linked && linkTarget(path) == target.absoluteFile.toPath().normalize()) return
        // A Mono installed into the prefix by hand is a real directory: it wins.
        if (!linked && Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        if (!File(prefix, "drive_c/windows").isDirectory) return
        link.parentFile?.mkdirs()
        linkTo(link, target)
    }

    private suspend fun applyWindowsVersion(prefix: File, runtime: InstalledRuntime, version: String) {
        val stamp = File(prefix, WINVER_FILE)
        val recorded = stamp.readTextOrNull()?.trim().orEmpty().ifEmpty { DEFAULT_WINDOWS_VERSION }
        if (recorded == version) return
        versionSetter.setWindowsVersion(prefix, runtime, version, File(prefix, WINVER_LOG))
        writeTextAtomically(stamp, version)
    }

    private fun inspect(id: String, template: TemplateRecord?): PrefixInfo {
        check(id)
        val dir = paths.prefix(id)
        val record = readRecord(dir)
        val tree = measureTree(dir)
        val userdata = paths.userdata(id)
        val saved = measureTree(userdata)
        val initialized = File(dir, "system.reg").isFile
        return PrefixInfo(
            id = id,
            dir = dir,
            record = record,
            initialized = initialized,
            bytes = tree.bytes,
            files = tree.files,
            links = tree.links,
            // Without a template nothing is current; say so only once there is a prefix to speak of.
            stale = (record != null || initialized) && (template == null || !current(dir, record, template)),
            userdata = userdata,
            userdataBytes = saved.bytes,
            userdataFiles = saved.files,
        )
    }

    /** Whether the prefix at [dir] was made from [template] and is complete. */
    private fun current(dir: File, record: PrefixRecord?, template: TemplateRecord): Boolean = record != null &&
        record.thin &&
        record.recipe == template.recipe &&
        record.runtime == template.runtime &&
        record.stamp == template.stamp &&
        record.templateFormat == template.format &&
        File(dir, "system.reg").isFile

    private fun syncDrives(prefix: File, mounts: List<DriveMount>) {
        val dosdevices = ensureDosDevices(prefix)
        val byLetter = mounts.associateBy { it.letter }
        for (letter in DriveMount.FIRST_LETTER..DriveMount.LAST_LETTER) {
            val link = File(dosdevices, "$letter:").toPath()
            val target = byLetter[letter]?.target?.toPath()
            if (target != null) {
                if (Files.isSymbolicLink(link) && runCatching { Files.readSymbolicLink(link) }.getOrNull() == target) {
                    continue
                }
                if (Files.exists(link, LinkOption.NOFOLLOW_LINKS)) Files.delete(link)
                Files.createSymbolicLink(link, target)
            } else if (Files.exists(link, LinkOption.NOFOLLOW_LINKS)) {
                Files.delete(link)
            }
        }
    }

    /**
     * The template brings `dosdevices` with C: and Z:. Should it ever not:
     * Wine creates them only when it creates `dosdevices` itself (ntdll
     * `setup_config_dir`), so a directory made here for D: would leave the
     * prefix without C:. Create all of them the way Wine does.
     */
    private fun ensureDosDevices(prefix: File): File {
        val dosdevices = File(prefix, "dosdevices")
        if (dosdevices.isDirectory) return dosdevices
        if (!dosdevices.mkdirs()) throw IOException("cannot create $dosdevices")
        File(prefix, "drive_c").mkdirs()
        Files.createSymbolicLink(File(dosdevices, "c:").toPath(), File("../drive_c").toPath())
        Files.createSymbolicLink(File(dosdevices, "z:").toPath(), File("/").toPath())
        return dosdevices
    }

    private fun readRecord(dir: File): PrefixRecord? {
        val text = File(dir, PrefixRecord.FILE).readTextOrNull() ?: return null
        return try {
            AmphoraJson.decodeFromString(PrefixRecord.serializer(), text)
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /** Prefix ids under [dir]; names starting with a dot are ours (staging). */
    private fun names(dir: File): Set<String> =
        dir.listFiles { file -> file.isDirectory && ID.matches(file.name) }?.mapTo(HashSet()) { it.name }.orEmpty()

    private fun check(id: String) {
        require(ID.matches(id)) { "not a prefix id: $id" }
    }

    internal companion object {
        const val DEFAULT = "default"
        const val DEFAULT_WINDOWS_VERSION = "win10"
        const val WINVER_FILE = ".amphora/winver"
        const val WINVER_LOG = ".amphora/winver.log"
        const val MONO_LINK = "drive_c/windows/mono/mono-2.0"
        const val MONO_FILE = ".amphora/mono"
        const val MONO_LOG = ".amphora/mono.log"
        val SUPPORTED_WINDOWS_VERSIONS = setOf("win10", "win7", "winxp")

        /** A single path component that cannot be hidden or climb out of the directory. */
        val ID = Regex("[A-Za-z0-9_-][A-Za-z0-9._-]*")
    }
}
