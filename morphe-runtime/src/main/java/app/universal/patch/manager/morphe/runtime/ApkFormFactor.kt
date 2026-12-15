/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patcher
 */

package app.universal.patch.manager.morphe.runtime

import app.morphe.patcher.patch.FormFactor
import app.universal.patch.manager.patcher.split.SplitApkPreparer
import app.universal.patch.manager.patcher.split.SplitManifestInspector
import com.reandroid.app.AndroidManifest
import com.reandroid.arsc.chunk.xml.AndroidManifestBlock
import com.reandroid.arsc.chunk.xml.ResXmlElement
import com.reandroid.arsc.value.DataType
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.zip.ZipFile

/**
 * Reads which [FormFactor] an original app is built for, so that the patches offered for it can
 * follow the APK rather than the device it is patched on.
 *
 * Only the manifest is read, which keeps it cheap even for the largest apps.
 */
object ApkFormFactor {
    private const val MANIFEST = "AndroidManifest.xml"
    private val containerExtensions = setOf("apks", "apkm", "xapk", "zip")

    // android:required, absent from the public constants of ARSCLib.
    private const val ID_REQUIRED = 0x0101028e

    private const val FEATURE_WATCH = "android.hardware.type.watch"
    private const val FEATURE_AUTOMOTIVE = "android.hardware.type.automotive"
    private val TV_FEATURES = setOf(
        "android.software.leanback",
        "android.software.leanback_only",
        "android.hardware.type.television",
    )

    private const val ACTION_MAIN = "android.intent.action.MAIN"
    private const val CATEGORY_LAUNCHER = "android.intent.category.LAUNCHER"
    private const val CATEGORY_LEANBACK_LAUNCHER = "android.intent.category.LEANBACK_LAUNCHER"

    /**
     * The form factor of the app in [file], an APK or a split archive such as `.apkm`, `.apks`
     * or `.xapk`, read from its base module.
     *
     * An app is [FormFactor.WEARABLE], [FormFactor.AUTOMOTIVE] or [FormFactor.TV] when its manifest
     * requires the feature of that device. A TV build that leaves leanback optional is still
     * [FormFactor.TV] when it can only be opened from the TV launcher. Anything else is
     * [FormFactor.MOBILE].
     *
     * @throws FileNotFoundException If [file] does not exist or is not a file.
     * @throws IOException If [file] cannot be read, or holds no manifest of a base module.
     */
    @JvmStatic
    @Throws(IOException::class)
    fun of(file: File): FormFactor {
        if (!file.isFile) throw FileNotFoundException("APK not found: $file")

        try {
            return ZipFile(file).use { zip ->
                val root = zip.getEntry(MANIFEST)?.takeUnless { it.isDirectory }
                val ext = file.extension.lowercase()
                // A real APK owns its root manifest, including when staged without an extension.
                // For declared containers use the same component set and unique base as the merger.
                val entries = if (root != null && ext !in containerExtensions) emptySet() else
                    SplitApkPreparer.resolveSplitApkEntryNames(zip, ext.takeIf { it in containerExtensions } ?: "apks")
                val manifest = if (entries.isNotEmpty()) SplitManifestInspector.archiveBaseManifest(zip, entries)
                    else root?.let { zip.getInputStream(it).use { input -> SplitManifestInspector.readManifest(input) } }
                        ?: throw IOException("No base APK manifest found in: $file")
                of(manifest)
            }
        } catch (error: IllegalArgumentException) {
            throw IOException("Invalid APK manifest or split set in: $file", error)
        }
    }

    internal fun of(manifest: AndroidManifestBlock): FormFactor {
        val root = manifest.manifestElement ?: return FormFactor.MOBILE
        val features = root.getElements(AndroidManifest.TAG_uses_feature).asSequence()
            .filter { it.isRequired() }
            .mapNotNull { it.androidName() }
            .toSet()

        return when {
            FEATURE_WATCH in features -> FormFactor.WEARABLE
            FEATURE_AUTOMOTIVE in features -> FormFactor.AUTOMOTIVE
            features.any { it in TV_FEATURES } -> FormFactor.TV
            manifest.isTvLauncherOnly() -> FormFactor.TV
            else -> FormFactor.MOBILE
        }
    }

    /**
     * Whether the app can be opened from the TV launcher and not from the phone one. Apps built for
     * both declare the two categories, and an app without a launcher entry says nothing either way.
     */
    private fun AndroidManifestBlock.isTvLauncherOnly(): Boolean {
        val application = applicationElement ?: return false
        val categories = sequenceOf(AndroidManifest.TAG_activity, AndroidManifest.TAG_activity_alias)
            .flatMap { application.getElements(it).asSequence() }
            .flatMap { it.getElements(AndroidManifest.TAG_intent_filter).asSequence() }
            .filter { filter ->
                filter.getElements("action").asSequence().any { it.androidName() == ACTION_MAIN }
            }
            .flatMap { it.getElements(AndroidManifest.TAG_category).asSequence() }
            .mapNotNull { it.androidName() }
            .toSet()

        return CATEGORY_LEANBACK_LAUNCHER in categories && CATEGORY_LAUNCHER !in categories
    }

    // A feature is required unless it says otherwise, as on the device.
    private fun ResXmlElement.isRequired(): Boolean {
        val required = searchAttributeByResourceId(ID_REQUIRED) ?: return true
        return required.dataType != DataType.BOOLEAN || required.data != 0
    }

    private fun ResXmlElement.androidName(): String? =
        searchAttributeByResourceId(AndroidManifest.ID_name)?.dataAsString
}
