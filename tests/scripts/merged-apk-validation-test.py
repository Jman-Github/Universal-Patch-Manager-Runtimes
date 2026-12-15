"""Check that all runtime copies preserve ZIP errors instead of reporting absent APK files."""
import os
from pathlib import Path
import subprocess
import tempfile
import tomllib

ROOT = Path(__file__).resolve().parents[2]
CACHE = Path(os.environ.get("GRADLE_USER_HOME", ROOT / ".gradle-user-home")) / "caches/modules-2/files-2.1"
JAVA = Path(os.environ.get("JAVA_HOME", r"C:\Program Files\Java\jdk-17")) / "bin/java.exe"


def artifact(group, name, version):
    return next((CACHE / group / name / version).glob("*/*.jar"))


with (ROOT / "gradle/libs.versions.toml").open("rb") as catalog:
    versions = tomllib.load(catalog)["versions"]

compiler = [artifact("org.jetbrains.kotlin", name, versions["kotlin"]) for name in (
    "kotlin-compiler-embeddable", "kotlin-stdlib", "kotlin-reflect", "kotlin-script-runtime")]
compiler += [artifact("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", versions["coroutines"]),
             artifact("org.jetbrains", "annotations", "13.0")]
fixture = """
import java.io.File
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.util.zip.*
fun main(args: Array<String>) {
    val type = Class.forName("app.universal.patch.manager.patcher.split.SplitApkPreparer")
    val validate = type.getDeclaredMethod("validatePreparedApk", File::class.java).apply { isAccessible = true }
    val instance = type.getField("INSTANCE").get(null)
    val corrupt = File(args[0], "truncated.apk").apply { writeText("PK truncated archive") }
    try {
        validate.invoke(instance, corrupt)
        error("An unreadable ZIP was treated as a readable APK with absent entries")
    } catch (error: InvocationTargetException) {
        val cause = error.targetException
        check(cause is IOException && cause.cause is ZipException)
        check(cause.message!!.contains("Could not read merged APK"))
        check(cause.message!!.contains("MB free"))
    }
    val valid = File(args[0], "valid.apk")
    ZipOutputStream(valid.outputStream()).use { zip ->
        for (name in listOf("AndroidManifest.xml", "resources.arsc")) {
            zip.putNextEntry(ZipEntry(name)); zip.write(byteArrayOf(1)); zip.closeEntry()
        }
    }
    val result = validate.invoke(instance, valid)
    val usable = result.javaClass.getDeclaredMethod("isUsable").apply { isAccessible = true }
    check(usable.invoke(result) == true)
    val workspace = File(args[0], "allocation-test")
    val attempts = (1..32).toList().parallelStream().map {
        app.universal.patch.manager.patcher.split.SplitApkFiles.createMergeWorkspace(workspace)
    }.toList()
    check(attempts.distinct().size == attempts.size && attempts.all { it.isDirectory && it.parentFile == workspace })
    attempts.first().deleteRecursively()
    check(attempts.drop(1).all { it.isDirectory })
    // The manager passes pooled APKS files to the tools host for manual split selection.
    val base = "splits/base-master.apk"
    val feature = "splits/feature_chat.apk"
    fun selected(name: String, vararg entries: String): Set<String> {
        val file = File(args[0], name)
        ZipOutputStream(file.outputStream()).use { zip ->
            for (entry in entries) {
                zip.putNextEntry(ZipEntry(entry)); zip.closeEntry()
            }
        }
        return app.universal.patch.manager.patcher.split.SplitApkPreparer.splitApkEntryNames(file)
    }
    val generic = selected("feature-modules.zip", "base.apk", "split_config.en.apk", "feature_chat.apk", "assets/extra.apk")
    check(generic == setOf("base.apk", "split_config.en.apk", "feature_chat.apk")) {
        "Wrong generic ZIP modules: $generic"
    }
    check(selected("no-base.zip", "split_config.en.apk", "split_config.fr.apk").isEmpty()) {
        "A configuration-only ZIP cannot supply a base APK"
    }
    for (name in listOf("original.apks", "pooled.apk")) {
        check(selected(name, base, "assets/base.apk") == setOf(base)) { "Missed single module in $name" }
        check(selected(name, base, feature, "assets/base.apk") == setOf(base, feature)) { "Wrong split set for $name" }
    }
    check(selected("installed.apk", "AndroidManifest.xml", base, feature, "assets/base.apk").isEmpty())
    // A real app may ship another app's APKs as payloads, even at the ZIP root.
    fun module(pkg: String, split: String? = null, embedded: Map<String, ByteArray> = emptyMap(), withTable: Boolean = true): ByteArray {
        val manifest = com.reandroid.arsc.chunk.xml.AndroidManifestBlock().apply {
            packageName = pkg
            manifestElement.newElement("application")
            if (split != null) setSplit(split, true)
            refreshFull()
        }
        val table = com.reandroid.arsc.chunk.TableBlock().apply { newPackage(0x7f, pkg); refreshFull() }
        val bytes = java.io.ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            val files = embedded + mapOf("AndroidManifest.xml" to manifest.bytes) +
                (if (withTable) mapOf("resources.arsc" to table.bytes) else emptyMap())
            for ((name, data) in files) {
                zip.putNextEntry(ZipEntry(name)); zip.write(data); zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }
    val disguised = File(args[0], "disguised.apks")
    val realBase = module("outer.app")
    ZipOutputStream(disguised.outputStream()).use { zip ->
        for ((name, data) in mapOf("base.apk" to module("outer.app", "chat"), "main.apk" to realBase)) {
            zip.putNextEntry(ZipEntry(name)); zip.write(data); zip.closeEntry()
        }
    }
    val metadataBase = app.universal.patch.manager.patcher.split.SplitApkFiles.baseApk(disguised, File(args[0], "base-cache"))
    check(metadataBase.readBytes().contentEquals(realBase)) { "Feature misidentified as the cached base APK" }
    val oddZip = File(args[0], "split-names.zip")
    val genericNames = mapOf("split_base.apk" to realBase, "split_config.en.apk" to module("outer.app", "config.en"))
    ZipOutputStream(oddZip.outputStream()).use { zip ->
        for ((name, bytes) in genericNames) {
            zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry()
        }
    }
    val detected = app.universal.patch.manager.patcher.split.SplitApkPreparer.splitApkEntryNames(oddZip)
    val helperZip = File(args[0], "helper.apks")
    ZipOutputStream(helperZip.outputStream()).use { zip ->
        for ((name, bytes) in mapOf("base.apk" to realBase, "assets/helper.apk" to module("helper.app"))) {
            zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry()
        }
    }
    val helper = runCatching {
        app.universal.patch.manager.patcher.split.SplitApkFiles.baseApk(helperZip, File(args[0], "base-cache"))
    }
    check(detected == genericNames.keys && helper.getOrNull()?.readBytes()?.contentEquals(realBase) == true) {
        "Detected $detected, helper archive base: ${helper.exceptionOrNull()}"
    }
    // INSTALL_EXTRACTION_CHECKS
    for (onlySplits in listOf(false, true)) {
        val invalid = File(args[0], "ambiguous-$onlySplits.apks")
        ZipOutputStream(invalid.outputStream()).use { zip ->
            for (name in listOf("first", "second")) {
                zip.putNextEntry(ZipEntry("$name.apk"))
                zip.write(module("outer.app", if (onlySplits) name else null)); zip.closeEntry()
            }
        }
        val error = runCatching {
            kotlinx.coroutines.runBlocking {
                app.universal.patch.manager.patcher.split.SplitApkPreparer.prepareIfNeeded(invalid, workspace).cleanup()
            }
        }.exceptionOrNull()
        check(error is IllegalArgumentException && error.message.orEmpty().contains("exactly one base")) {
            "Merge did not reject an invalid base set (onlySplits=$onlySplits): $error"
        }
    }
    for (leaf in listOf("base.apk", "BASE.apk")) {
        val collision = File(args[0], "collision.apks")
        val config = "splits/$leaf"
        ZipOutputStream(collision.outputStream()).use { zip ->
            for ((name, data) in mapOf("base.apk" to realBase, config to module("outer.app", "config.en"))) {
                zip.putNextEntry(ZipEntry(name)); zip.write(data); zip.closeEntry()
            }
        }
        val names = app.universal.patch.manager.patcher.split.SplitApkPreparer.splitApkEntryNames(collision)
        check(names == setOf("base.apk", config)) { "Unexpected collision fixture entries: $names" }
        val inspection = runCatching {
            app.universal.patch.manager.patcher.split.SplitManifestInspector.archiveOrder(collision, names)
        }.exceptionOrNull()
        val preparation = runCatching {
            kotlinx.coroutines.runBlocking {
                app.universal.patch.manager.patcher.split.SplitApkPreparer.prepareIfNeeded(collision, workspace).cleanup()
            }
        }.exceptionOrNull()
        for (error in listOf(inspection, preparation)) {
            check(error is IllegalArgumentException && error.message.orEmpty().contains("colliding APK names")) {
                "Did not reject colliding selected entries ($config): $error"
            }
        }
    }
    val featureZip = File(args[0], "feature-payload.zip")
    val marker = "assets/chat-feature.txt"
    ZipOutputStream(featureZip.outputStream()).use { zip ->
        for ((name, bytes) in mapOf("base.apk" to module("outer.app"),
            "feature_chat.apk" to module("outer.app", "chat", mapOf(marker to "chat".toByteArray())))) {
            zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry()
        }
    }
    val featureResult = kotlinx.coroutines.runBlocking {
        app.universal.patch.manager.patcher.split.SplitApkPreparer.prepareIfNeeded(featureZip, File(args[0], "working"))
    }
    try {
        check(featureResult.merged)
        ZipFile(featureResult.file).use { zip ->
            val entry = checkNotNull(zip.getEntry(marker)) { "Merged APK lost the chat feature" }
            check(zip.getInputStream(entry).use { it.readBytes().decodeToString() } == "chat")
        }
    } finally { featureResult.cleanup() }
    // Standalones are complete alternatives to the split variant, not additional base modules.
    for (extension in listOf("apks", "apk")) {
        val splitBase = if (extension == "apks") base else "splits/release.apk"
        val mixed = File(args[0], "mixed.$extension")
        val config = "splits/base-en.apk"
        ZipOutputStream(mixed.outputStream()).use { zip ->
            for ((name, bytes) in mapOf("standalones/standalone-arm64_v8a.apk" to module("outer.app"),
                config to module("outer.app", "config.en"), splitBase to module("outer.app"))) {
                zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry()
            }
        }
        val names = app.universal.patch.manager.patcher.split.SplitApkPreparer.splitApkEntryNames(mixed)
        check(names == setOf(splitBase, config)) { "Standalone mixed into split variant: $names" }
        val order = app.universal.patch.manager.patcher.split.SplitManifestInspector.archiveOrder(mixed, names)
        check(order == listOf(splitBase.substringAfterLast('/'), "base-en.apk")) { "Wrong mixed variant: $order" }
    }
    val carrier = File(args[0], "installed-with-companion.apk").apply {
        writeBytes(module("outer.app", embedded = mapOf("base.apk" to module("inner.app"),
            "split_config.en.apk" to module("inner.app", "config.en"))))
    }
    check(!app.universal.patch.manager.patcher.split.SplitApkPreparer.isSplitArchive(carrier)) {
        "An ordinary installable APK must not be replaced by its embedded companion"
    }
    check(app.universal.patch.manager.patcher.split.SplitApkPreparer.splitApkEntryNames(carrier, flattenRetry = true) ==
        setOf("base.apk", "split_config.en.apk")) { "A rejected intermediate cannot recover its verified split set" }
    // Detection is only the first boundary: bundling the very same app must not cause
    // output validation to flatten its payload and return inner.app instead of outer.app.
    val download = File(args[0], "app_downloaded-apps/42/base.apks").also { it.parentFile.mkdirs() }
    ZipOutputStream(download.outputStream()).use { zip ->
        zip.putNextEntry(ZipEntry("base.apk")); zip.write(carrier.readBytes()); zip.closeEntry()
        zip.putNextEntry(ZipEntry("split_config.en.apk")); zip.write(module("outer.app", "config.en")); zip.closeEntry()
    }
    val originalDownload = download.readBytes()
    val prepared = kotlinx.coroutines.runBlocking {
        app.universal.patch.manager.patcher.split.SplitApkPreparer.prepareIfNeeded(download, File(args[0], "working"))
    }
    try {
        check(prepared.merged)
        ZipFile(prepared.file).use { zip ->
            val manifest = zip.getInputStream(zip.getEntry("AndroidManifest.xml")).use {
                com.reandroid.arsc.chunk.xml.AndroidManifestBlock.load(it)
            }
            check(manifest.packageName == "outer.app" && zip.getEntry("split_config.en.apk") != null) {
                "Preparing the split install replaced the carrier with "+manifest.packageName
            }
        }
    } finally { prepared.cleanup() }
    check(download.readBytes().contentEquals(originalDownload)) {
        "Split preparation overwrote the saved download with a run-specific APK"
    }
    // Even an incomplete merge must never promote the app's embedded companion to the output.
    val incomplete = File(args[0], "carrier-without-table.apks")
    ZipOutputStream(incomplete.outputStream()).use { zip ->
        zip.putNextEntry(ZipEntry("base.apk"))
        zip.write(module("outer.app", embedded = mapOf("base.apk" to module("inner.app"),
            "split_config.en.apk" to module("inner.app", "config.en")), withTable = false))
        zip.closeEntry()
    }
    val recovery = try {
        kotlinx.coroutines.runBlocking {
            app.universal.patch.manager.patcher.split.SplitApkPreparer.prepareIfNeeded(incomplete, File(args[0], "working"))
        }
    } catch (error: IOException) {
        check(error.message.orEmpty().contains("missing required root files"))
        null
    } catch (error: IllegalArgumentException) {
        // ARSCLib may reject the resource-less module before producing any intermediate.
        check(error.message == "Base manifest not initialized")
        null
    }
    if (recovery != null) try {
        ZipFile(recovery.file).use { zip ->
            val pkg = zip.getInputStream(zip.getEntry("AndroidManifest.xml")).use {
                com.reandroid.arsc.chunk.xml.AndroidManifestBlock.load(it).packageName
            }
            check(pkg == "outer.app") { "A failed carrier merge returned the embedded package: $pkg" }
        }
    } finally { recovery.cleanup() }
    val partial = File(args[0], "intermediate.apk")
    ZipOutputStream(partial.outputStream()).use { zip ->
        zip.putNextEntry(ZipEntry("base.apk")); zip.write(carrier.readBytes()); zip.closeEntry()
    }
    check(usable.invoke(validate.invoke(instance, partial)) == false) { "An incomplete container was accepted as an APK" }
    check(app.universal.patch.manager.patcher.split.SplitApkPreparer.splitApkEntryNames(partial) == setOf("base.apk"))
    check(!app.universal.patch.manager.patcher.split.SplitApkFiles.inheritsApkPayloads(partial, setOf("base.apk"), sequenceOf(carrier)))
    println("PASS: merged APK validation, pooled split detection and carrier package preservation")
}
"""
install_checks = """
    kotlinx.coroutines.runBlocking {
        val destination = File(args[0], "install").apply { mkdirs() }
        destination.resolve("stale.apk").writeBytes(realBase)
        suspend fun extract(included: Set<String>?): List<String> =
            app.universal.patch.manager.patcher.split.SplitApkPreparer
                .extractForInstall(disguised, destination, included).map(File::getName)
        val all = extract(null)
        check(all == listOf("main.apk", "base.apk")) { "Wrong install order: $all" }
        check(extract(emptySet()) == listOf("main.apk")) { "Empty selection removed the base APK" }
        check(extract(setOf("BASE")) == all) { "Optional selection removed the base APK" }
    }
"""
with tempfile.TemporaryDirectory(prefix="merged-apk-test-", dir=ROOT / "build") as temporary:
    work = Path(temporary)
    main = work / "Main.kt"
    for name, module in (("host-support", "revanced22-patcher-core"),
                         ("morphe-runtime", "upm-patcher-core"),
                         ("shared/runtime-plugin", "revanced21-patcher-core"),
                         ("revanced.v22-runtime-plugin", "revanced22-patcher-core")):
        checks = install_checks if name in ("host-support", "revanced.v22-runtime-plugin") else ""
        main.write_text(fixture.replace("    // INSTALL_EXTRACTION_CHECKS", checks))
        core = ROOT / module / "build/libs" / (module + ".jar")
        source = ROOT / name / "src/main/java/app/universal/patch/manager/patcher/split/SplitApkPreparer.kt"
        classes = work / name.replace("/", "-")
        subprocess.run([str(JAVA), "-cp", os.pathsep.join(map(str, compiler)),
            "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect",
            "-jvm-target", "17", "-Xfriend-paths=" + str(core), "-classpath", str(core),
            "-d", str(classes), *(str(ROOT / "shared/merger/src/main/java/app/universal/patch/manager/patcher/split" / f)
                for f in ("SplitApkFiles.kt", "SplitManifestInspector.kt")), str(source), str(main)], check=True, timeout=90)
        subprocess.run([str(JAVA), "-cp", os.pathsep.join(map(str, [classes, core])),
                        "MainKt", str(work)], check=True, timeout=10)
