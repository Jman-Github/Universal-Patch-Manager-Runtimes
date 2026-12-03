import java.util.Properties
// Code adapted from Morphe Manager; see third-party/NOTICE.txt.
// https://github.com/MorpheApp/morphe-manager/pull/1302
plugins { alias(libs.plugins.android.application) }
val runtimeVersion = Properties().apply { project.file("version.properties").inputStream().use(::load) }
// Adapted from Morphe Manager for UPM's independently signed support APK.
// https://github.com/MorpheApp/morphe-manager/pull/1565
val embeddedJvmRelease = "jdk-25.0.5.1-1"
val embeddedJvmDownloads = File(gradle.gradleUserHomeDir, "caches/upm-embedded-jvm")
val jvmArchiveDirectory = "bionic-$embeddedJvmRelease"
val embeddedJvms = mapOf(
    "arm64-v8a" to ("aarch64" to "6706c3d07b5c9d378bc55f2d7f4fd7073106e1852a994237e6a1cf40b10b347e"),
    "armeabi-v7a" to ("arm" to "2919d1d34df22d968f2554435ed7927ae8603e744e9d05f113d0634d77d34da7"),
    "x86_64" to ("x86_64" to "139563de162d0030863d6098dc7a05036761b84e19b81409bd3df2b1654a5e3f")
)

/**
 * The modules patching can reach: what the patcher and its libraries use, plus what ART offers patches
 * beyond that, so a patch that runs inside the app also runs in the JVM.
 */
val embeddedJvmModules = listOf(
    "java.base", "java.logging", "java.xml", "java.sql", "jdk.unsupported", "jdk.charsets",
    // GC collection time used to fail runs whose heap is too small.
    "java.management",
    // Apktool decodes nine-patch PNGs using Raster, BufferedImage and ImageIO.
    "java.desktop"
)

/**
 * Keep the server VM, native module dependencies, and configuration.
 */
val embeddedJvmFiles = listOf(
    "lib/libjli.so", "lib/server/libjvm.so",
    "lib/libjava.so", "lib/libjimage.so", "lib/libzip.so", "lib/libnet.so", "lib/libnio.so",
    "lib/libverify.so", "lib/libmanagement.so", "lib/libprefs.so",
    // JDK 25 resolves java.base native symbols through this library.
    "lib/libsyslookup.so",
    "lib/libandroid-spawn.so", "lib/libc++_shared.so", "lib/libz.so.1",
    "legal/libandroid-spawn", "legal/zlib",
    // Headless AWT and ImageIO still need native image and font support on Android.
    "lib/libawt.so", "lib/libawt_headless.so", "lib/libjavajpeg.so",
    "lib/liblcms.so", "lib/libmlib_image.so",
    "lib/fontconfig*", "lib/psfont*",
    "lib/jvm.cfg", "lib/tzdb.dat", "lib/security", "conf"
)

val embeddedJvmTasks = embeddedJvms.map { (abi, build) ->
    val (arch, digest) = build
    tasks.register<PrepareEmbeddedJvmTask>("prepareEmbeddedJvm${abi.replace("-", "").replace("_", "").replaceFirstChar(Char::uppercase)}") {
        group = "build"
        description = "Links the embedded JVM for $abi."
        url.set("https://github.com/MorpheApp/morphe-jvm/releases/download/$embeddedJvmRelease/openjdk-$arch.tar.xz")
        sha256.set(digest)
        this.arch.set(arch)
        termuxPackages.set(layout.projectDirectory.file("jvm/termux-packages.txt"))
        termuxFiles.set(layout.projectDirectory.file("jvm/termux-files.txt"))
        overlay.set(layout.projectDirectory.dir("jvm/overlay"))
        modules.set(embeddedJvmModules)
        runtimeFiles.set(embeddedJvmFiles)
        jdk.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) })
        downloadCache.set(embeddedJvmDownloads)
        outputArchive.set(layout.buildDirectory.file("intermediates/embeddedJvm/$abi.zip.xz"))
        outputImage.set(layout.buildDirectory.file("intermediates/embeddedJvm/$abi.modules"))
    }
}

/** Assets the embedded JVM runs from, read by JvmInstallation. */
val embeddedJvmAssets = tasks.register<EmbeddedJvmAssetsTask>("embeddedJvmAssets") {
    group = "build"
    description = "Lays out the embedded JVM runtimes and the patcher host as assets."
    runtimes.from(embeddedJvmTasks.map { it.flatMap { task -> task.outputArchive } })
    images.from(embeddedJvmTasks.map { it.flatMap { task -> task.outputImage } })
    baseAbi.set("arm64-v8a")
    runtimeDirectory.set(jvmArchiveDirectory)
    hostJar.from(emptyList<File>())
    outputDirectory.set(layout.buildDirectory.dir("generated/embeddedJvm"))
}

val jvmHost by configurations.creating
val copyJvmHost = tasks.register<PluginJvmHostTask>("copyJvmHost") {
    hostJars.from(jvmHost)
    outputDirectory.set(layout.buildDirectory.dir("generated/jvmHost"))
}
android {
    namespace = "app.universal.patch.manager.support.runtime"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    defaultConfig {
        applicationId = "app.universal.patch.manager.support.runtime"
        minSdk = 26
        targetSdk = 36
        versionCode = runtimeVersion.getProperty("versionCode").toInt()
        versionName = runtimeVersion.getProperty("versionName")
        manifestPlaceholders["runtimeUpstreamVersion"] = "OpenJDK ${embeddedJvmRelease.removePrefix("jdk-")}"
    }
    val keystoreFile = rootProject.file("keystore.jks")
    val password = System.getenv("KEYSTORE_PASSWORD")
    val alias = System.getenv("KEYSTORE_ENTRY_ALIAS")
    val entryPassword = System.getenv("KEYSTORE_ENTRY_PASSWORD")
    val hasCredentials = keystoreFile.exists() && !password.isNullOrBlank() && !alias.isNullOrBlank() && !entryPassword.isNullOrBlank()
    if (System.getenv("CI").toBoolean() && !project.hasProperty("signAsDebug") && !hasCredentials) {
        throw GradleException("Release signing credentials are required in CI.")
    }
    val signing = if (hasCredentials && !project.hasProperty("signAsDebug")) signingConfigs.create("release") {
        storeFile = keystoreFile
        storePassword = password
        keyAlias = alias
        keyPassword = entryPassword
    } else signingConfigs.getByName("debug")
    buildTypes {
        release { signingConfig = signing }
        debug { signingConfig = signing }
    }
    androidResources { noCompress += listOf("xz", "jar") }
}
dependencies { jvmHost(project(":tools-patcher-core", "hostJar")) }
androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(embeddedJvmAssets, EmbeddedJvmAssetsTask::outputDirectory)
        variant.sources.assets?.addGeneratedSourceDirectory(copyJvmHost, PluginJvmHostTask::outputDirectory)
        variant.outputs.forEach { it.outputFileName.set("shared-support-plugin.apk") }
    }
}
