/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

// Code adapted from Morphe, see third-party/NOTICE for more information.
// https://github.com/MorpheApp/morphe-manager/pull/1215
// https://github.com/MorpheApp/morphe-manager/pull/1565

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ArchiveOperations
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.jvm.toolchain.JavaLauncher
import org.gradle.process.ExecOperations
import org.tukaani.xz.ARM64Options
import org.tukaani.xz.ARMOptions
import org.tukaani.xz.FilterOptions
import org.tukaani.xz.X86Options
import java.io.File
import org.tukaani.xz.XZInputStream
import javax.inject.Inject

/**
 * Turns a Linux build of the JVM into the runtime the app ships for one ABI: the modules the
 * patcher needs linked into a new image, next to the native libraries and configuration of the
 * build, packed into one archive for the app's assets, see [writeXzArchive]. The image is left out
 * of the archive, as [EmbeddedJvmAssetsTask] ships the images of all ABIs as one.
 *
 * The build ships every module of the JDK, most of which patching never touches. Its classes are
 * relinked rather than replaced with those of another JDK, as an Android build carries changes of
 * its own in them.
 */
@CacheableTask
abstract class PrepareEmbeddedJvmTask : DefaultTask() {
    @get:Input
    abstract val url: Property<String>

    @get:Input
    abstract val sha256: Property<String>

    /** Architecture of the downloaded build, as Termux names it. */
    @get:Input
    abstract val arch: Property<String>

    /** Modules of the image. Whatever they require is linked in with them. */
    @get:Input
    abstract val modules: ListProperty<String>

    /** Files and directories taken from the build as they are, relative to its root. */
    @get:Input
    abstract val runtimeFiles: ListProperty<String>

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val termuxPackages: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val termuxFiles: RegularFileProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val overlay: DirectoryProperty

    /** The JDK whose tools link the image, which has to be of the same feature release. */
    @get:Nested
    abstract val jdk: Property<JavaLauncher>

    /** Where downloaded builds are kept between builds, as they rarely change. */
    @get:Internal
    abstract val downloadCache: DirectoryProperty

    @get:OutputFile
    abstract val outputArchive: RegularFileProperty

    /** The linked image, lib/modules of the runtime. */
    @get:OutputFile
    abstract val outputImage: RegularFileProperty

    @get:Inject
    abstract val archives: ArchiveOperations

    @get:Inject
    abstract val fileSystem: FileSystemOperations

    @get:Inject
    abstract val exec: ExecOperations

    @TaskAction
    fun prepare() {
        val work = temporaryDir.apply {
            deleteRecursively()
            mkdirs()
        }
        val jdkBin = jdk.get().metadata.installationPath.asFile.resolve("bin")
        fun tool(name: String) = jdkBin.resolve(name).takeIf { it.exists() }?.path ?: jdkBin.resolve("$name.exe").path

        val build = unpack(downloadPinned(url.get(), sha256.get(), downloadCache.get().asFile, logger), work)

        val support = work.resolve("support")
        unpackTermuxSupport(support)
        val jmods = build.resolve("jmods")
        support.resolve("jmods/java.desktop.jmod").copyTo(jmods.resolve("java.desktop.jmod"), overwrite = true)

        val linked = work.resolve("linked")
        run(
            tool("jlink"),
            "--module-path", jmods.path,
            "--add-modules", modules.get().joinToString(","),
            "--disable-plugin", "generate-jli-classes",
            "--strip-debug",
            "--no-header-files",
            "--no-man-pages",
            "--output", linked.path
        )

        // The license notices of every module the link took in, which the GPL has go with the binaries
        val legal = linkedModules(linked.resolve("release")).map { "legal/$it" }

        linked.resolve(IMAGE_PATH).copyTo(outputImage.get().asFile, overwrite = true)

        val image = work.resolve("image")
        fileSystem.copy {
            from(linked) { include("release") }
            from(build) { (runtimeFiles.get() + legal).forEach { include(it, "$it/**") } }
            from(support) { exclude("jmods/**") }
            from(overlay)
            into(image)
        }
        check(image.resolve("lib/server/libjvm.so").isFile && image.resolve("lib/libjli.so").isFile) {
            "Missing JVM libraries for ${arch.get()}"
        }
        writeXzArchive(
            outputArchive.get().asFile,
            image.walkTopDown().filter { it.isFile }.map { file ->
                file.relativeTo(image).invariantSeparatorsPath to { file.readBytes() }
            },
            bcjFor(arch.get())
        )
    }

    private fun unpackTermuxSupport(destination: File) {
        val filesByPackage = termuxFiles.get().asFile.tableRows().groupBy { it[0] }
        val suffixes = listOf("_${arch.get()}.deb", "_all.deb")
        val packages = termuxPackages.get().asFile.tableRows().filter { (path, _) ->
            suffixes.any(path::endsWith)
        }.associate { (path, hash) -> path.substringAfterLast('/').substringBefore('_') to (path to hash) }
        check(packages.keys == filesByPackage.keys) { "Incomplete Termux package pins for ${arch.get()}" }

        filesByPackage.forEach { (name, rows) ->
            val (path, hash) = packages.getValue(name)
            val archive = downloadPinned(TERMUX_REPOSITORY + path, hash, downloadCache.get().asFile, logger)
            val tar = temporaryDir.resolve("$name.tar")
            val files = rows.associate { (_, source, target) -> TERMUX_PREFIX + source to target }
            try {
                unpackDebData(archive, tar)
                fileSystem.copy {
                    from(archives.tarTree(tar)) {
                        include(files.keys)
                        eachFile { this.path = files.getValue(this.path) }
                        includeEmptyDirs = false
                    }
                    into(destination)
                }
                files.values.forEach { target ->
                    check(destination.resolve(target).length() > 0L) { "$name is missing $target" }
                }
            } finally {
                tar.delete()
            }
        }
        // Java's font loader searches for the versioned Fontconfig name.
        destination.resolve("lib/libfontconfig.so").copyTo(destination.resolve("lib/libfontconfig.so.1"))
    }

    // Debian archives contain the payload in a data.tar.xz member of an ar archive.
    private fun unpackDebData(archive: File, tar: File) {
        archive.inputStream().buffered().use { input ->
            check(input.readNBytes(8).decodeToString() == "!<arch>\n") { "Invalid Debian archive: $archive" }
            while (true) {
                val header = input.readNBytes(60).decodeToString()
                if (header.length != 60) throw GradleException("No data.tar.xz in $archive")
                val size = header.substring(48, 58).trim().toInt()
                if (header.substring(0, 16).trim().trimEnd('/') == "data.tar.xz") {
                    val payload = input.readNBytes(size)
                    check(payload.size == size) { "Truncated Debian payload: $archive" }
                    XZInputStream(payload.inputStream()).use { unpacked ->
                        tar.outputStream().buffered().use { unpacked.copyTo(it) }
                    }
                    return
                }
                input.skipNBytes(size.toLong() + size % 2)
            }
        }
    }

    private fun File.tableRows() = readLines().map(String::trim)
        .filter { it.isNotEmpty() && !it.startsWith('#') }
        .map { it.split(' ') }

    // The native libraries take up most of the archive. For 32-bit ARM, the ARM converter packs
    // the build tighter than the Thumb one.
    private fun bcjFor(arch: String): FilterOptions = when (arch) {
        "aarch64" -> ARM64Options()
        "arm" -> ARMOptions()
        "x86_64" -> X86Options()
        else -> throw GradleException("No branch converter for $arch")
    }

    private fun unpack(archive: File, work: File): File {
        val destination = work.resolve("build")
        val tar = work.resolve("build.tar")
        try {
            XZInputStream(archive.inputStream().buffered()).use { input ->
                tar.outputStream().use { input.copyTo(it) }
            }
            fileSystem.copy {
                from(archives.tarTree(tar))
                into(destination)
            }
        } finally {
            tar.delete()
        }
        return destination.listFiles()?.singleOrNull()?.takeIf { it.isDirectory }
            ?: destination
    }

    // The modules jlink resolved, required ones included, as it lists them in the image's release file
    private fun linkedModules(release: File): List<String> =
        release.readLines()
            .firstOrNull { it.startsWith(RELEASE_MODULES) }
            ?.removePrefix(RELEASE_MODULES)
            ?.trim('"')
            ?.split(' ')
            ?.filter { it.isNotBlank() }
            ?: throw GradleException("$release lists no modules")

    private fun run(vararg command: String) {
        exec.exec { commandLine(*command) }
    }

    private companion object {
        const val TERMUX_REPOSITORY = "https://packages.termux.dev/apt/termux-main/"
        const val TERMUX_PREFIX = "data/data/com.termux/files/usr/"
        const val RELEASE_MODULES = "MODULES="
        const val IMAGE_PATH = "lib/modules"
    }
}
