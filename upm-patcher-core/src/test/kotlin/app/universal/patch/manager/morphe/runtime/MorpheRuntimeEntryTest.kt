package app.universal.patch.manager.morphe.runtime

import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.FormFactor
import app.morphe.patcher.patch.Patch
import app.morphe.patcher.patch.patch
import app.universal.patch.manager.patcher.split.SplitApkPreparer
import com.reandroid.app.AndroidManifest
import com.reandroid.arsc.chunk.TableBlock
import com.reandroid.arsc.chunk.xml.AndroidManifestBlock
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.logging.Logger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

// The JVM bundle loader discovers static fields. Body markers verify starts occur before execution.
internal object ProgressTestPatches {
    private fun mark(name: String) = Logger.getLogger("").info("body $name")

    @JvmField val tv = patch(name = "Ads") {
        compatibleWith(Compatibility(packageName = "test.app", name = "TV", formFactor = FormFactor.TV))
        execute { mark("TV") }
    }
    @JvmField val phone = patch(name = "Ads") {
        compatibleWith(Compatibility(packageName = "test.app", name = "Phone", formFactor = FormFactor.MOBILE))
        execute { mark("phone"); error("phone failure") }
    }
    @JvmField val wildcardPhone = patch(name = "A mobile") {
        compatibleWith(Compatibility(appIconColor = "#123456", formFactor = FormFactor.MOBILE,
            targets = listOf(AppTarget(version = null))))
        execute { mark("wildcard phone") }
    }
    @JvmField val other = patch(name = "Ads A") {
        execute { mark("other"); error("other failure") }
    }
    @JvmField val blocked = patch(name = "A blocked") {
        dependsOn(patch {
            execute {
                mark("framework")
                throw IllegalStateException("framework decode failure").apply {
                    stackTrace = arrayOf(StackTraceElement("brut.androlib.res.Framework", "decode", "Framework.java", 1))
                }
            }
        })
        execute { mark("blocked") }
    }
    @JvmField val deferred = patch(name = "Ads B") {
        dependsOn(patch { execute { mark("dependency") } })
        execute { mark("deferred") }
        finalize { mark("finalizer") }
    }
}

internal object DownloadTestPatches {
    @JvmField val phone = patch(name = "Ads") {
        compatibleWith(Compatibility(packageName = "test.app", name = "Phone", formFactor = FormFactor.MOBILE))
        execute { error("Phone default ran on TV") }
    }
    @JvmField val tv = patch(name = "TV") {
        compatibleWith(Compatibility(packageName = "test.app", name = "TV", formFactor = FormFactor.TV))
        execute { error("Unselected TV patch ran") }
    }
}

class MorpheRuntimeEntryTest {
    @get:Rule val temp = TemporaryFolder()

    private fun zip(vararg entries: Pair<String, ByteArray>) = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { output ->
            for ((name, data) in entries) {
                output.putNextEntry(ZipEntry(name))
                output.write(data)
                output.closeEntry()
            }
        }
    }.toByteArray()

    private fun apk(tv: Boolean, feature: Boolean = false): ByteArray {
        val manifest = AndroidManifestBlock().apply {
            packageName = "test.app"
            setVersionCode(1)
            setVersionName("1.0")
            if (feature) setSplit("phone", true)
            val activity = requireNotNull(manifestElement).newElement("application").newElement("activity")
            activity.getOrCreateAndroidAttribute("name", AndroidManifest.ID_name)
                .setDataAsString(if (tv) "test.app.Tv" else "test.app.Phone")
            val filter = activity.newElement("intent-filter")
            filter.newElement("action").getOrCreateAndroidAttribute("name", AndroidManifest.ID_name)
                .setDataAsString("android.intent.action.MAIN")
            filter.newElement("category").getOrCreateAndroidAttribute("name", AndroidManifest.ID_name)
                .setDataAsString("android.intent.category." + if (tv) "LEANBACK_LAUNCHER" else "LAUNCHER")
            refreshFull()
        }
        val table = TableBlock().apply { newPackage(0x7f, "test.app"); refreshFull() }
        return zip("AndroidManifest.xml" to manifest.bytes, "resources.arsc" to table.bytes)
    }

    private val bundle by lazy { makeBundle(ProgressTestPatches::class.java) }
    private val defaults by lazy { makeBundle(DownloadTestPatches::class.java) }

    private fun makeBundle(type: Class<*>): File {
        val path = type.name.replace('.', '/') + ".class"
        val bytes = requireNotNull(type.getResourceAsStream("/$path")).use { it.readBytes() }
        return temp.newFile("${type.simpleName}.mpp").apply { writeBytes(zip(path to bytes)) }
    }

    private fun File.selection(vararg keys: String) = mapOf("bundlePath" to path, "patches" to keys.toList())

    private data class Execution(val trace: List<String>, val error: String?)

    private fun runPatches(
        input: File, variant: Patch, original: File? = null, other: String = "Ads A", continueOnError: Boolean = false
    ): Execution {
        val keys = MorphePatchKeys(listOf(ProgressTestPatches.tv, ProgressTestPatches.phone))
        val scopedId = keys.byId.entries.single { it.value === variant }.key
        return runPatches(input, listOf(bundle.selection(scopedId, other)), original, continueOnError)
    }

    private fun runPatches(
        input: File, configurations: List<Map<String, Any>>, original: File? = null, continueOnError: Boolean = false
    ): Execution {
        val params = mapOf(
            "inputFile" to input.path, "originalSplitArchive" to original?.path,
            "packageName" to "test.app", "outputFile" to temp.newFile().path,
            "aaptPath" to temp.root.resolve("unused-aapt").path, "cacheDir" to temp.newFolder().path,
            "frameworkDir" to temp.newFolder().path, "configurations" to configurations,
            "continueOnPatchError" to continueOnError
        )
        val trace = mutableListOf<String>()
        val callback = object : MorpheRuntimeCallback {
            override fun isCancelled() = false
            override fun event(event: Map<String, Any?>) {
                val step = event["stepId"] as? Map<*, *> ?: return
                if (step["kind"] == "ExecutePatch") trace += "${event["type"]} ${step["index"]}"
            }
            override fun log(level: String, message: String) {
                if (message.startsWith("body ") || message.endsWith(" succeeded") || " failed:\n" in message) {
                    trace += "$level ${message.lineSequence().first()}"
                }
            }
        }
        // Keep the session from closing the test runner's log handlers.
        val root = Logger.getLogger("")
        val handlers = root.handlers
        handlers.forEach(root::removeHandler)
        val error = try {
            MorpheRuntimeEntry.runPatcher(params, callback)
        } finally {
            root.handlers.forEach(root::removeHandler)
            handlers.forEach(root::addHandler)
        }
        return Execution(trace, error)
    }

    @Test fun legacyDownloadMayDropAnEntireBundleWithoutMovingTheNextEqualKey() {
        val input = temp.newFile("tv.apk").apply { writeBytes(apk(tv = true)) }
        val run = runPatches(input, listOf(defaults.selection("Ads"), bundle.selection("Ads")))
        assertNull(run.error)
        assertEquals(listOf("Started 1", "INFO body TV", "Completed 1", "INFO Ads succeeded"), run.trace)
    }

    @Test fun legacyDownloadRejectsAnEmptyCombinedSelection() {
        val input = temp.newFile("tv.apk").apply { writeBytes(apk(tv = true)) }
        val run = runPatches(input, listOf(defaults.selection("Ads"), bundle.selection("A mobile")))
        assertTrue(run.error, run.error?.contains("Selected patches are unavailable.") == true)
        assertTrue(run.trace.isEmpty())
    }

    @Test fun wildcardPhoneDefaultDoesNotRenumberFailureOrDeferredCompletion() {
        val input = temp.newFile("tv.apk").apply { writeBytes(apk(tv = true)) }
        val run = runPatches(input, listOf(bundle.selection("Ads B", "A mobile", "Ads A")), continueOnError = true)
        assertNull(run.error)
        assertEquals(listOf(
            "Started 1", "INFO body other", "Failed 1", "ERROR Ads A failed:",
            "INFO body dependency", "Started 2", "INFO body deferred", "INFO body finalizer",
            "Completed 2", "INFO Ads B succeeded"
        ), run.trace)
    }

    @Test fun originalTvBaseWinsBeforeAndAfterMergingAndFailureKeepsItsManagerIndex() = runBlocking {
        val archive = temp.newFile("test.apks").apply {
            writeBytes(zip("base.apk" to apk(tv = true), "phone.apk" to apk(tv = false, feature = true)))
        }
        val prepared = SplitApkPreparer.prepareIfNeeded(archive, temp.newFolder())
        try {
            assertEquals(FormFactor.TV, ApkFormFactor.of(archive))
            assertEquals(FormFactor.MOBILE, ApkFormFactor.of(prepared.file))
            for ((input, original) in listOf(archive to null, prepared.file to archive)) {
                val run = runPatches(input, ProgressTestPatches.tv, original)
                assertTrue(run.error, run.error?.contains("other failure") == true)
                // Ads executes first, but its scoped key sorts after Ads A in Manager.
                assertEquals(listOf(
                    "Started 1", "INFO body TV", "Completed 1", "INFO Ads succeeded",
                    "Started 0", "INFO body other", "Failed 0", "ERROR Ads A failed:"
                ), run.trace)
            }
        } finally {
            prepared.cleanup()
        }
    }

    @Test fun anEarlyFailureNeverStartsOrCompletesTheSkippedManagerRow() {
        val input = temp.newFile("phone.apk").apply { writeBytes(apk(tv = false)) }
        val run = runPatches(input, ProgressTestPatches.phone)
        assertTrue(run.error, run.error?.contains("phone failure") == true)
        assertEquals(listOf("Started 1", "INFO body phone", "Failed 1", "ERROR Ads failed:"), run.trace)
    }

    @Test fun continuingPastEveryFailureStillReportsTheFirstFailure() {
        val input = temp.newFile("phone.apk").apply { writeBytes(apk(tv = false)) }
        val run = runPatches(input, ProgressTestPatches.phone, continueOnError = true)
        assertTrue(run.error, run.error?.contains("phone failure") == true)
        assertEquals(listOf(
            "Started 1", "INFO body phone", "Failed 1", "ERROR Ads failed:",
            "Started 0", "INFO body other", "Failed 0", "ERROR Ads A failed:"
        ), run.trace)
    }

    @Test fun frameworkFailureRetriesOnceWithoutStartingTheBlockedPatch() {
        val input = temp.newFile("phone.apk").apply { writeBytes(apk(tv = false)) }
        val run = runPatches(input, ProgressTestPatches.phone, other = "A blocked", continueOnError = true)
        assertTrue(run.error, run.error?.contains("framework decode failure") == true)
        val attempt = listOf("INFO body framework", "Failed 0", "ERROR A blocked failed:")
        assertEquals(attempt + attempt, run.trace)
    }

    @Test fun continuedExecutionReportsOnlySelectedPatchesAndWaitsForTheFinalizer() {
        val input = temp.newFile("phone.apk").apply { writeBytes(apk(tv = false)) }
        val run = runPatches(input, ProgressTestPatches.phone, other = "Ads B", continueOnError = true)
        assertNull(run.error)
        assertEquals(listOf(
            "Started 1", "INFO body phone", "Failed 1", "ERROR Ads failed:",
            "INFO body dependency", "Started 0", "INFO body deferred", "INFO body finalizer",
            "Completed 0", "INFO Ads B succeeded"
        ), run.trace)
    }
}
