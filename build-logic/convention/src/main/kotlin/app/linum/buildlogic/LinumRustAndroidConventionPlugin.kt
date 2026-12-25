package app.linum.buildlogic

import com.android.build.api.variant.LibraryAndroidComponentsExtension
import java.io.File
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.register
import org.gradle.process.ExecOperations

/**
 * Integrates `cargo-ndk` into Android library builds with strict NDK pinning,
 * stale-ABI output cleanup, `--locked` reproducibility, and Gradle UP-TO-DATE checks.
 */
class LinumRustAndroidConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        with(target) {
            val rustRoot = rootProject.layout.projectDirectory.dir("rust")
            val abisProvider = providers.gradleProperty("linum.rust.targets")
                .orElse("arm64-v8a,armeabi-v7a,x86_64")
                .map { raw ->
                    raw.split(',')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                }
            val platformProvider = providers.gradleProperty("linum.rust.platform")
                .map { it.toInt() }
                .orElse(26)
            val cargoHomeProvider = providers.environmentVariable("CARGO_HOME")
                .filter { it.isNotBlank() }
                .orElse(providers.systemProperty("user.home").map { File(it, ".cargo").absolutePath })
            val callerRustFlagsProvider = providers.environmentVariable("RUSTFLAGS").orElse("")
            val callerEncodedRustFlagsProvider = providers.environmentVariable("CARGO_ENCODED_RUSTFLAGS").orElse("")
            val rustInputs = files(
                rustRoot.file("Cargo.toml"),
                rustRoot.file("Cargo.lock"),
                rustRoot.file("rust-toolchain.toml"),
                fileTree(rustRoot.dir("crates")) {
                    include("**/Cargo.toml", "**/build.rs", "**/src/**/*.rs")
                }
            )

            extensions.configure<LibraryAndroidComponentsExtension> {
                val resolvedNdkPath = sdkComponents.ndkDirectory.map { it.asFile.absolutePath }

                onVariants { variant ->
                    val isRelease = variant.buildType.equals("release", ignoreCase = true)
                    val capName = variant.name.replaceFirstChar { it.uppercaseChar() }
                    val outputDir = layout.buildDirectory.dir("generated/rustJniLibs/${variant.name}")

                    val rustTask = tasks.register<BuildRustAndroidTask>("buildRust$capName") {
                        group = "build"
                        description = "Compiles Rust linum-jni cdylib for ${variant.name} via cargo-ndk."
                        manifestFile.set(rustRoot.file("Cargo.toml"))
                        rustSources.from(rustInputs)
                        packageName.set("linum-jni")
                        androidAbis.set(abisProvider)
                        androidPlatform.set(platformProvider)
                        ndkHomePath.set(resolvedNdkPath)
                        releaseProfile.set(isRelease)
                        cargoHomePath.set(cargoHomeProvider)
                        callerRustFlags.set(callerRustFlagsProvider)
                        callerEncodedRustFlags.set(callerEncodedRustFlagsProvider)
                        jniLibsOutputDir.set(outputDir)
                    }

                    variant.sources.jniLibs?.addGeneratedSourceDirectory(
                        rustTask,
                        BuildRustAndroidTask::jniLibsOutputDir
                    )
                }
            }
        }
    }
}

/**
 * Configuration-cache-compatible Gradle task invoking `cargo ndk` with deterministic NDK pinning.
 */
abstract class BuildRustAndroidTask @Inject constructor(
    private val execOperations: ExecOperations,
    private val fileSystemOperations: FileSystemOperations
) : DefaultTask() {

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val manifestFile: RegularFileProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val rustSources: ConfigurableFileCollection

    @get:Input
    abstract val packageName: Property<String>

    @get:Input
    abstract val androidAbis: ListProperty<String>

    @get:Input
    abstract val androidPlatform: Property<Int>

    @get:Input
    abstract val ndkHomePath: Property<String>

    @get:Input
    abstract val releaseProfile: Property<Boolean>

    @get:Internal
    abstract val cargoHomePath: Property<String>

    @get:Input
    abstract val callerRustFlags: Property<String>

    @get:Input
    abstract val callerEncodedRustFlags: Property<String>

    @get:OutputDirectory
    abstract val jniLibsOutputDir: DirectoryProperty

    @TaskAction
    fun buildNativeLibraries() {
        val outDir: File = jniLibsOutputDir.get().asFile
        // Clear stale ABI outputs when `linum.rust.targets` narrows between builds.
        fileSystemOperations.delete {
            delete(outDir)
        }
        outDir.mkdirs()

        val cmd = mutableListOf("cargo", "ndk")
        for (abi in androidAbis.get()) {
            cmd += listOf("--target", abi)
        }
        cmd += listOf(
            "--platform",
            androidPlatform.get().toString(),
            "--output-dir",
            outDir.absolutePath,
            "--manifest-path",
            manifestFile.get().asFile.absolutePath,
            "build",
            "--locked",
            "--package",
            packageName.get()
        )
        if (releaseProfile.get()) {
            cmd += "--release"
        }

        val rustWorkspaceDir = manifestFile.get().asFile.parentFile
        execOperations.exec {
            workingDir = rustWorkspaceDir
            environment("ANDROID_NDK_HOME", ndkHomePath.get())
            if (releaseProfile.get()) {
                // Append host-path remapping to any caller flags for reproducible Linux release builds.
                val flags = mutableListOf<String>()
                val encoded = callerEncodedRustFlags.get()
                val plain = callerRustFlags.get()
                if (encoded.isNotEmpty()) {
                    flags += encoded.split('\u001f').filter { it.isNotEmpty() }
                } else if (plain.isNotEmpty()) {
                    flags += plain.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
                }

                val workspacePaths = linkedSetOf(
                    rustWorkspaceDir.canonicalFile.absolutePath,
                    rustWorkspaceDir.absolutePath
                )
                for (path in workspacePaths) {
                    flags += "--remap-path-prefix=$path=/linum-src"
                }

                val rawCargoHome = cargoHomePath.get().trim()
                if (rawCargoHome.isNotEmpty()) {
                    val cargoDir = File(rawCargoHome)
                    val cargoPaths = linkedSetOf(
                        runCatching { cargoDir.canonicalFile.absolutePath }.getOrDefault(cargoDir.absolutePath),
                        cargoDir.absolutePath
                    )
                    for (path in cargoPaths) {
                        flags += "--remap-path-prefix=$path=/cargo-home"
                    }
                }

                // Cargo rejects both RUSTFLAGS and CARGO_ENCODED_RUSTFLAGS being set simultaneously.
                environment.remove("RUSTFLAGS")
                environment("CARGO_ENCODED_RUSTFLAGS", flags.joinToString("\u001f"))
            }
            commandLine(cmd)
        }
    }
}
