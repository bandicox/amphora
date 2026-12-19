package build.amphora.buildlogic

import com.android.build.api.dsl.LibraryExtension
import com.android.build.api.variant.LibraryAndroidComponentsExtension
import java.io.File
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.bundling.Jar
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.register
import org.gradle.process.ExecOperations

// NDK that links amphora-core for Android: r29, as amphora-engine builds the runtime
// with, and preinstalled on the GitHub ubuntu runners.
private const val NDK_VERSION = "29.0.14206865"
private const val ANDROID_TARGET = "aarch64-linux-android"
private const val ANDROID_ABI = "arm64-v8a"
private const val CRATE = "amphora-core"
private const val LIBRARY = "amphora_core"

/**
 * Packages the Rust workspace in `core/` (amphora-core, D20) as an Android
 * library: the arm64-v8a `.so` linked with the NDK, the UniFFI Kotlin bindings,
 * and a `hostNative` configuration carrying the host build of the library (plus
 * desktop JNA) for JVM unit tests of any module, found by JNA on the classpath.
 *
 * Generated bindings are not written for `-Xexplicit-api`, so this module stays
 * out of the library convention and holds nothing but the bindings.
 */
class AndroidRustLibraryConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        with(target) {
            pluginManager.apply("com.android.library")
            extensions.configure<LibraryExtension> {
                configureCommonAndroid()
                ndkVersion = NDK_VERSION
                defaultConfig {
                    minSdk = SDK_MIN
                    consumerProguardFiles("consumer-rules.pro")
                }
            }
            val workspace = layout.projectDirectory.dir("..")
            val sources =
                fileTree(workspace) {
                    include("Cargo.toml", "Cargo.lock", "rust-toolchain.toml", ".cargo/config.toml", "*/Cargo.toml")
                    include("*/src/**", "*/uniffi.toml")
                    exclude("target/**", "android/**", "plugins/**")
                }
            val wasmSources =
                fileTree(workspace) {
                    include("Cargo.toml", "Cargo.lock", "rust-toolchain.toml", ".cargo/config.toml")
                    include("amphora-plugin-proto/Cargo.toml", "amphora-plugin-proto/src/**")
                    include("plugins/itch/Cargo.toml", "plugins/itch/src/**")
                    exclude("target/**")
                }
            val components = extensions.getByType<LibraryAndroidComponentsExtension>()
            val linker =
                components.sdkComponents.ndkDirectory.map {
                    it.file("toolchains/llvm/prebuilt/${ndkHostTag()}/bin/$ANDROID_TARGET$SDK_MIN-clang").asFile.path
                }
            val generated = layout.buildDirectory.dir("generated/rust")

            val android =
                tasks.register<CargoBuild>("cargoBuildAndroid") {
                    this.sources.from(sources)
                    this.workspace.set(workspace)
                    arguments.set(listOf("--target", ANDROID_TARGET))
                    environment.put("CARGO_TARGET_${ANDROID_TARGET.uppercase().replace('-', '_')}_LINKER", linker)
                    artifact.set(workspace.file("target/$ANDROID_TARGET/release/lib$LIBRARY.so"))
                    artifactPath.set("$ANDROID_ABI/lib$LIBRARY.so")
                    outputDir.set(generated.map { it.dir("jniLibs") })
                }
            val hostLibrary = System.mapLibraryName(LIBRARY)
            val host =
                tasks.register<CargoBuild>("cargoBuildHost") {
                    this.sources.from(sources)
                    this.workspace.set(workspace)
                    arguments.set(emptyList())
                    artifact.set(workspace.file("target/release/$hostLibrary"))
                    artifactPath.set("${jnaResourcePrefix()}/$hostLibrary")
                    outputDir.set(generated.map { it.dir("host") })
                }
            val bindings =
                tasks.register<UniffiBindgen>("uniffiBindings") {
                    this.workspace.set(workspace)
                    library.set(host.flatMap { it.outputDir.file("${jnaResourcePrefix()}/$hostLibrary") })
                    outputDir.set(generated.map { it.dir("kotlin") })
                }
            components.onVariants { variant ->
                variant.sources.jniLibs?.addGeneratedSourceDirectory(android, CargoBuild::outputDir)
                variant.sources.kotlin?.addGeneratedSourceDirectory(bindings, UniffiBindgen::outputDir)
            }

            val itchWasm =
                tasks.register<CargoBuildWasm>("cargoBuildItchWasm") {
                    this.sources.from(wasmSources)
                    this.workspace.set(workspace)
                    crateName.set("amphora-plugin-itch")
                    artifact.set(workspace.file("target/wasm32-unknown-unknown/wasm-release/amphora_plugin_itch.wasm"))
                    artifactPath.set("amphora-wasm/amphora_plugin_itch.wasm")
                    outputDir.set(generated.map { it.dir("wasm") })
                }

            val jar =
                tasks.register<Jar>("hostNativeJar") {
                    archiveBaseName.set("$CRATE-host")
                    from(host.flatMap { it.outputDir })
                    from(itchWasm.flatMap { it.outputDir })
                }
            val desktopJna = configurations.dependencyScope("hostNativeDependencies")
            dependencies.add(desktopJna.name, libs.findLibrary("jna").get())
            configurations.consumable("hostNative") {
                extendsFrom(desktopJna.get())
                outgoing.artifact(jar)
            }
        }
    }
}

/** `cargo build --release -p amphora-core`, then copies the library into [outputDir]. */
abstract class CargoBuild : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Input
    abstract val arguments: ListProperty<String>

    @get:Input
    abstract val artifactPath: Property<String>

    // Machine-specific (the NDK path); what it selects is pinned by NDK_VERSION.
    @get:Internal
    abstract val environment: MapProperty<String, String>

    @get:Internal
    abstract val workspace: DirectoryProperty

    @get:Internal
    abstract val artifact: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:Inject
    abstract val exec: ExecOperations

    @TaskAction
    fun build() {
        exec.exec {
            workingDir(workspace)
            environment(this@CargoBuild.environment.get())
            commandLine(listOf(cargo(), "build", "--release", "--locked", "-p", CRATE) + arguments.get())
        }
        val out = outputDir.get().asFile
        out.deleteRecursively()
        artifact.get().asFile.copyTo(File(out, artifactPath.get()))
    }
}

/** `cargo build --profile wasm-release --target wasm32-unknown-unknown`, copying the `.wasm` for JVM tests only. */
abstract class CargoBuildWasm : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Input
    abstract val crateName: Property<String>

    @get:Input
    abstract val artifactPath: Property<String>

    @get:Internal
    abstract val workspace: DirectoryProperty

    @get:Internal
    abstract val artifact: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:Inject
    abstract val exec: ExecOperations

    @TaskAction
    fun build() {
        exec.exec {
            workingDir(workspace)
            commandLine(
                cargo(),
                "build",
                "--profile",
                "wasm-release",
                "--locked",
                "--target",
                "wasm32-unknown-unknown",
                "-p",
                crateName.get(),
            )
        }
        val out = outputDir.get().asFile
        out.deleteRecursively()
        artifact.get().asFile.copyTo(File(out, artifactPath.get()))
    }
}

/** Generates the Kotlin bindings from a built library (UniFFI library mode). */
abstract class UniffiBindgen : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val library: RegularFileProperty

    @get:Internal
    abstract val workspace: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:Inject
    abstract val exec: ExecOperations

    @TaskAction
    fun generate() {
        val out = outputDir.get().asFile
        out.deleteRecursively()
        exec.exec {
            workingDir(workspace)
            commandLine(
                cargo(), "run", "--release", "--locked", "-q", "-p", "uniffi-bindgen", "--",
                "generate", "--library", library.get().asFile.path,
                "--language", "kotlin", "--no-format", "--out-dir", out.path,
            )
        }
    }
}

/** rustup's cargo proxy, which honours core/rust-toolchain.toml; IDE-launched daemons may lack it on PATH. */
private fun cargo(): String = System.getenv("CARGO")
    ?: File(System.getProperty("user.home"), ".cargo/bin/cargo").takeIf { it.canExecute() }?.path
    ?: "cargo"

private fun ndkHostTag(): String = if (isMac()) "darwin-x86_64" else "linux-x86_64"

/** Where JNA looks for a library on the classpath (com.sun.jna.Platform.RESOURCE_PREFIX). */
private fun jnaResourcePrefix(): String {
    val arch =
        when (val a = System.getProperty("os.arch")) {
            "aarch64", "arm64" -> "aarch64"
            "x86_64", "amd64" -> "x86-64"
            else -> a
        }
    return "${if (isMac()) "darwin" else "linux"}-$arch"
}

private fun isMac(): Boolean = System.getProperty("os.name").startsWith("Mac")
