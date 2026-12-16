package app.universal.patch.manager.morphe.runtime

import app.morphe.patcher.patch.FormFactor
import app.universal.patch.manager.patcher.split.SplitApkPreparer
import com.reandroid.arsc.chunk.TableBlock
import com.reandroid.app.AndroidManifest
import com.reandroid.arsc.chunk.xml.AndroidManifestBlock
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApkFormFactorTest {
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

    private fun apk(tv: Boolean): ByteArray {
        val manifest = AndroidManifestBlock().apply {
            packageName = "test.app"
            val root = requireNotNull(manifestElement)
            root.newElement("application")
            if (tv) root.newElement("uses-feature")
                .getOrCreateAndroidAttribute("name", AndroidManifest.ID_name)
                .setDataAsString("android.software.leanback")
            refreshFull()
        }
        val table = TableBlock().apply {
            newPackage(0x7f, "test.app")
            refreshFull()
        }
        return zip("AndroidManifest.xml" to manifest.bytes, "resources.arsc" to table.bytes)
    }

    @Test fun conflictingBasesCannotSilentlyChooseTheFirstBuild() {
        val input = temp.newFile("ambiguous.apks").apply {
            writeBytes(zip("splits/phone.apk" to apk(false), "splits/tv.apk" to apk(true)))
        }
        org.junit.Assert.assertThrows(java.io.IOException::class.java) { ApkFormFactor.of(input) }
    }

    @Test fun aSplitContainersOuterManifestDoesNotOverrideItsBaseBuild() {
        val wrapper = AndroidManifestBlock().apply { packageName = "wrapper"; refreshFull() }
        val input = temp.newFile("wrapped.apks").apply {
            writeBytes(zip("AndroidManifest.xml" to wrapper.bytes, "splits/release.apk" to apk(true)))
        }
        assertEquals(FormFactor.TV, ApkFormFactor.of(input))
    }

    @Test fun launcherCategoriesMustShareTheirFilterWithTheMainAction() {
        val main = "android.intent.action.MAIN"
        val view = "android.intent.action.VIEW"
        val phone = "android.intent.category.LAUNCHER"
        val tv = "android.intent.category.LEANBACK_LAUNCHER"
        fun classify(vararg filters: Pair<String, String?>): FormFactor {
            val manifest = AndroidManifestBlock().apply {
                packageName = "test.app"
                val app = requireNotNull(manifestElement).newElement("application")
                val activity = app.newElement("activity-alias")
                for ((action, category) in filters) {
                    val filter = activity.newElement("intent-filter")
                    filter.newElement("action").getOrCreateAndroidAttribute("name", AndroidManifest.ID_name).setDataAsString(action)
                    if (category != null) filter.newElement("category")
                        .getOrCreateAndroidAttribute("name", AndroidManifest.ID_name).setDataAsString(category)
                }
                refreshFull()
            }
            return ApkFormFactor.of(temp.newFile().apply { writeBytes(zip("AndroidManifest.xml" to manifest.bytes)) })
        }
        assertEquals(FormFactor.TV, classify(main to tv, view to phone))
        assertEquals(FormFactor.MOBILE, classify(main to null, view to tv))
        assertEquals(FormFactor.MOBILE, classify(main to tv, main to phone))
    }

    @Test fun nestedAssetsAreNotBaseModulesEvenWhenTheyAreCalledBaseApk() = runBlocking {
        val bytes = zip("assets/base.apk" to apk(tv = false), "splits/base-master.apk" to apk(tv = true))
        for (name in listOf("original.apks", "pooled.apk")) {
            val archive = temp.newFile(name).apply { writeBytes(bytes) }
            assertEquals(FormFactor.TV, ApkFormFactor.of(archive))
            val prepared = SplitApkPreparer.prepareIfNeeded(archive, temp.newFolder())
            try {
                assertTrue("Expected split preparation for $name", prepared.merged)
                assertEquals(FormFactor.TV, ApkFormFactor.of(prepared.file))
            } finally {
                prepared.cleanup()
            }
        }
    }
}
