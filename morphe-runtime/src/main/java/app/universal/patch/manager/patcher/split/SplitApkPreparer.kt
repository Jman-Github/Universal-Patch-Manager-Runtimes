package app.universal.patch.manager.patcher.split

import app.universal.patch.manager.patcher.runtime.RuntimeDevice
import app.universal.patch.manager.patcher.logger.LogLevel
import app.universal.patch.manager.patcher.logger.Logger
import app.universal.patch.manager.patcher.util.NativeLibStripper
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Locale
import java.util.zip.ZipFile
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

object SplitApkPreparer {
    private val SUPPORTED_EXTENSIONS = setOf("apks", "apkm", "xapk")
    private const val SKIPPED_STEP_PREFIX = "[skipped]"
    private const val MAX_FLATTEN_RETRIES = 2
    private val KNOWN_ABIS = setOf("armeabi", "armeabi-v7a", "arm64-v8a", "x86", "x86_64")
    private val DENSITY_DPI_VALUES = linkedMapOf(
        "ldpi" to 120,
        "mdpi" to 160,
        "tvdpi" to 213,
        "hdpi" to 240,
        "xhdpi" to 320,
        "xxhdpi" to 480,
        "xxxhdpi" to 640
    )
    private val DENSITY_QUALIFIERS = DENSITY_DPI_VALUES.keys

    /**
     * The OBB files of [archive] extracted to [directory], or none when they cannot be extracted.
     * Few patches read them, and runs went without them before they were passed, so a full cache
     * or an archive the merger cannot read costs those patches the files rather than the whole run.
     */
    fun extractObbFiles(archive: File, directory: File, logger: Logger): Map<String, File> = try {
        app.morphe.patcher.apk.ApkMerger().extractObbFiles(archive, directory)
    } catch (error: Exception) {
        if (error is kotlin.coroutines.cancellation.CancellationException) throw error
        logger.warn("Patching without the OBB files of ${archive.name}: ${error.message ?: error.javaClass.simpleName}")
        directory.deleteRecursively()
        emptyMap()
    }

    fun isSplitArchive(file: File?): Boolean {
        if (file == null || !file.exists()) return false
        val extension = file.extension.lowercase(Locale.ROOT)
        if (extension !in SUPPORTED_EXTENSIONS && extension != "zip" && extension != "apk") return false
        return splitApkEntryNames(file).isNotEmpty()
    }

    internal fun splitApkEntryNames(file: File, flattenRetry: Boolean = false): Set<String> {
        if (!file.exists()) return emptySet()
        val extension = file.extension.lowercase(Locale.ROOT)
        if (extension !in SUPPORTED_EXTENSIONS && extension != "zip" && extension != "apk") {
            return emptySet()
        }
        return runCatching {
            ZipFile(file).use { zip ->
                if (flattenRetry && extension == "apk" && zip.getEntry("AndroidManifest.xml") != null) {
                    // Only a rejected output from our own merger may be unwrapped. Verify the
                    // embedded manifests identify one base and accompanying splits before retrying.
                    val names = resolveSplitApkEntryNames(zip, "zip")
                    if (names.size < 2) return@use emptySet()
                    SplitManifestInspector.archiveOrder(file, names)
                    names
                } else resolveSplitApkEntryNames(zip, extension)
            }
        }.getOrDefault(emptySet())
    }

    suspend fun prepareIfNeeded(
        source: File,
        workspace: File,
        logger: Logger = defaultLogger,
        stripNativeLibs: Boolean = false,
        skipUnneededSplits: Boolean = false,
        onProgress: ((String) -> Unit)? = null,
        onSubSteps: ((List<String>) -> Unit)? = null,
        sortMergedApkEntries: Boolean = false,
        onStripProgress: ((Int) -> Unit)? = null
    ): PreparationResult {
        if (!isSplitArchive(source)) {
            return PreparationResult(source, merged = false)
        }

        val workingDir = SplitApkFiles.createMergeWorkspace(workspace)

        return try {
            var preparationSource = source
            var mergedApk: File? = null
            var mergeEntries = 0
            var flattenPass = 0
            while (true) {
                coroutineContext.ensureActive()
                val passDir = workingDir.resolve("pass-$flattenPass")
                val modulesDir = passDir.resolve("modules").also { it.mkdirs() }
                val passOutput = workingDir.resolve(
                    "${source.nameWithoutExtension}-merged-${flattenPass + 1}.apk"
                )
                val sourceSize = preparationSource.length()
                logger.info(
                    "Preparing split APK bundle from ${preparationSource.name} " +
                        "(size=${sourceSize} bytes, pass=${flattenPass + 1})"
                )
                val entries = extractSplitEntries(preparationSource, modulesDir, onProgress, flattenRetry = flattenPass > 0)
                coroutineContext.ensureActive()
                logger.info("Found ${entries.size} split modules: ${entries.joinToString { it.name }}")
                logger.info("Module sizes: ${entries.joinToString { "${it.name}=${it.file.length()} bytes" }}")
                val operationContext = coroutineContext
                val mergeOrder = runInterruptible(Dispatchers.IO) {
                    SplitManifestInspector.directoryOrder(modulesDir, operationContext::ensureActive)
                }
                coroutineContext.ensureActive()
                val optionalModules = mergeOrder.drop(1)
                val skippedModules = buildSet {
                    if (stripNativeLibs) {
                        addAll(unusedAbiModules(optionalModules))
                    }
                    if (skipUnneededSplits) {
                        val localeTokens = deviceLocaleTokens()
                        val densityQualifier = deviceDensityQualifier()
                        addAll(unneededSplitModules(optionalModules, localeTokens, densityQualifier))
                    }
                }
                if (flattenPass == 0) {
                    logger.info(
                        "Included splits: ${mergeOrder.filterNot(skippedModules::contains).toLogList()}"
                    )
                    logger.info(
                        "Excluded splits: ${mergeOrder.filter(skippedModules::contains).toLogList()}"
                    )
                    onSubSteps?.invoke(buildSplitSubSteps(mergeOrder, skippedModules, stripNativeLibs))
                }
                coroutineContext.ensureActive()

                Merger.merge(
                    apkDir = modulesDir.toPath(),
                    outputApk = passOutput,
                    skipModules = skippedModules,
                    onProgress = onProgress,
                    sortApkEntries = sortMergedApkEntries
                )
                coroutineContext.ensureActive()

                val validation = validatePreparedApk(passOutput)
                val carriesAppPayloads = SplitApkFiles.inheritsApkPayloads(passOutput, validation.embeddedSplitEntries,
                    entries.asSequence().filterNot { it.name in skippedModules }.map { it.file })
                if (validation.isUsable || (carriesAppPayloads && validation.hasRootManifest && validation.hasRootResources)) {
                    mergedApk = passOutput
                    mergeEntries = entries.size
                    break
                }
                // A bad merge may fail validation, but an app-owned payload is never its replacement.
                if (carriesAppPayloads || flattenPass >= MAX_FLATTEN_RETRIES || validation.embeddedSplitEntries.isEmpty()) {
                    throw IOException(
                        "Merged APK is missing required root files: ${validation.describe()}"
                    )
                }
                logger.warn(
                    "Merged APK still looks like a split container " +
                        "(${validation.describe()}); retrying flatten pass ${flattenPass + 2}."
                )
                preparationSource = passOutput
                flattenPass += 1
            }

            if (stripNativeLibs) {
                val finalApk = requireNotNull(mergedApk)
                onProgress?.invoke("Stripping native libraries")
                NativeLibStripper.strip(finalApk, onProgress = { onStripProgress?.invoke(it) })
                coroutineContext.ensureActive()
            }

            onProgress?.invoke("Finalizing merged APK")
            coroutineContext.ensureActive()
            val finalApk = requireNotNull(mergedApk)
            val obbFiles = extractObbFiles(source, workingDir.resolve("obb"), logger)

            logger.info(
                "Split APK merged to ${finalApk.absolutePath} " +
                        "(modules=${mergeEntries}, mergedSize=${finalApk.length()} bytes)"
            )
            PreparationResult(
                file = finalApk,
                merged = true,
                obbFiles = obbFiles
            ) {
                workingDir.deleteRecursively()
            }
        } catch (error: Throwable) {
            workingDir.deleteRecursively()
            throw error
        }
    }

    private fun Collection<String>.toLogList(): String =
        if (isEmpty()) "None" else joinToString(", ")

    // Code adapted from Morphe, see third-party/NOTICE for more information
    // https://github.com/MorpheApp/morphe-manager/commit/0b4d6ee006e098cbaed7b01ec529e5a585e1e8ec
    // APK resources under res/ or assets/ are not split modules. APKS also supports
    // the direct splits/ and standalones/ entries used by bundletool archives.
    internal fun resolveSplitApkEntryNames(
        zip: ZipFile,
        extension: String
    ): Set<String> {
        // Downloaders also store APKS containers as .apk. A real APK has a root manifest;
        // otherwise inspect exactly the same module paths as the original APKS, even for a single base.
        val layout = if (extension == "apk") {
            if (zip.getEntry("AndroidManifest.xml") != null) return emptySet()
            "apks"
        } else extension
        val candidates = zip.entries().asSequence()
            .filterNot { it.isDirectory }
            .filter { SplitApkFiles.isSplitModuleEntry(it.name, layout) }
            .toList()
        return when (layout) {
            "apks" -> SplitApkFiles.apksModuleNames(candidates)
            in SUPPORTED_EXTENSIONS -> candidates.mapTo(LinkedHashSet()) { it.name }
            "zip" -> resolveZipApkEntryNames(zip, candidates)
            else -> emptySet()
        }
    }

    private fun hasRootManifest(zip: ZipFile): Boolean =
        zip.entries().asSequence().any { entry ->
            !entry.isDirectory && entry.name == "AndroidManifest.xml"
        }

    private fun hasRootResourcesTable(zip: ZipFile): Boolean =
        zip.entries().asSequence().any { entry ->
            !entry.isDirectory && entry.name == "resources.arsc"
        }

    private fun resolveZipApkEntryNames(
        zip: ZipFile,
        candidates: List<java.util.zip.ZipEntry>,
        checkCancelled: () -> Unit = {}
    ): Set<String> {
        if (candidates.size == 1) {
            return linkedSetOf(candidates.single().name)
        }

        val splitLike = candidates.filter { isLikelySplitApkEntryName(it.name) }
        if (splitLike.isEmpty()) return emptySet()

        // Filenames identify a split ZIP, but feature modules need not use a split prefix.
        val names = candidates.mapTo(LinkedHashSet()) { it.name }
        if (selectProbableZipBaseEntry(candidates, splitLike) == null) {
            // Some exporters prefix every module with split_, including the base.
            SplitManifestInspector.archiveOrder(zip, names, checkCancelled)
        }
        return names
    }

    private fun selectProbableZipBaseEntry(
        candidates: List<java.util.zip.ZipEntry>,
        splitLike: List<java.util.zip.ZipEntry>
    ): java.util.zip.ZipEntry? {
        candidates.firstOrNull { isExplicitBaseApkEntryName(it.name) }?.let { return it }
        val splitLikeNames = splitLike.mapTo(HashSet()) { it.name }
        return candidates
            .asSequence()
            .filterNot { it.name in splitLikeNames }
            .maxByOrNull { entry -> if (entry.size >= 0L) entry.size else Long.MIN_VALUE }
    }

    private fun isExplicitBaseApkEntryName(entryName: String): Boolean {
        val normalized = entryName.replace('\\', '/')
        val fileName = normalized.substringAfterLast('/').lowercase(Locale.ROOT)
        if (!fileName.endsWith(".apk")) return false
        val stem = fileName.removeSuffix(".apk")
        return fileName == "base.apk" ||
            stem == "base" ||
            stem == "main" ||
            stem == "master" ||
            stem.startsWith("base-") ||
            stem.endsWith("-main") ||
            stem.endsWith("-master")
    }

    internal fun isLikelySplitApkEntryName(entryName: String): Boolean {
        val normalized = entryName.replace('\\', '/')
        val fileName = normalized.substringAfterLast('/')
        if (!fileName.endsWith(".apk", ignoreCase = true)) return false
        val lowerName = fileName.lowercase(Locale.ROOT)
        val stem = lowerName.removeSuffix(".apk")

        if (lowerName == "base.apk") return true
        if (lowerName.startsWith("split_config.") || lowerName.startsWith("config.")) return true
        if (stem.startsWith("split_")) return true
        if (stem == "main" || stem == "master") return true
        if (stem.startsWith("base-") || stem.endsWith("-main") || stem.endsWith("-master")) return true
        return false
    }

    private fun validatePreparedApk(file: File): PreparedApkValidation =
        try {
            ZipFile(file).use { zip ->
                val embeddedSplitEntries = zip.entries().asSequence()
                    .filterNot { it.isDirectory }
                    .map { it.name }
                    .filter { SplitApkFiles.isSplitModuleEntry(it, "apk") }
                    .filter { isExplicitBaseApkEntryName(it) || isLikelySplitApkEntryName(it) }
                    .toCollection(LinkedHashSet())
                PreparedApkValidation(
                    hasRootManifest = hasRootManifest(zip),
                    hasRootResources = hasRootResourcesTable(zip),
                    embeddedSplitEntries = embeddedSplitEntries
                )
            }
        } catch (error: IOException) {
            throw IOException(
                "Could not read merged APK ${file.name} (${file.length()} bytes, " +
                    "${file.parentFile?.usableSpace?.div(1024 * 1024)}MB free): " +
                    "${error.message ?: error.javaClass.simpleName}",
                error
            )
        }

    private data class ExtractedModule(val name: String, val file: File)

    private data class PreparedApkValidation(
        val hasRootManifest: Boolean,
        val hasRootResources: Boolean,
        val embeddedSplitEntries: Set<String>
    ) {
        val isUsable: Boolean
            get() = hasRootManifest && hasRootResources && embeddedSplitEntries.isEmpty()

        fun describe(): String {
            val embedded = if (embeddedSplitEntries.isEmpty()) {
                "none"
            } else {
                embeddedSplitEntries.joinToString(",")
            }
            return "manifest=$hasRootManifest, resources=$hasRootResources, embeddedSplits=$embedded"
        }
    }

    private fun buildSplitSubSteps(
        moduleNames: List<String>,
        skippedModules: Set<String>,
        stripNativeLibs: Boolean
    ): List<String> {
        val steps = mutableListOf<String>()
        steps.add("Extracting split APKs")
        val skippedLookup = skippedModules
            .map { it.lowercase(Locale.ROOT) }
            .toSet()
        moduleNames.forEach { name ->
            val label = "Merging $name"
            val entry = if (skippedLookup.contains(name.lowercase(Locale.ROOT))) {
                "$SKIPPED_STEP_PREFIX$label"
            } else {
                label
            }
            steps.add(entry)
        }
        steps.add("Writing merged APK")
        if (stripNativeLibs) {
            steps.add("Stripping native libraries")
        }
        steps.add("Finalizing merged APK")
        return steps
    }

    private fun supportedAbiTokens(abiModules: List<String>): Set<String> =
        selectPrimaryAbi(RuntimeDevice.supportedAbis.toList(), abiModules)
            ?.let { primary ->
                buildAbiTokens(primary)
                    .map { it.lowercase(Locale.ROOT) }
                    .toSet()
            }
            ?: emptySet()

    private fun buildAbiTokens(abi: String): Set<String> {
        val normalized = abi.lowercase(Locale.ROOT)
        return setOf(
            normalized,
            normalized.replace('-', '_'),
            normalized.replace('_', '-')
        )
    }

    private fun selectPrimaryAbi(
        supportedAbis: List<String>,
        abiModules: List<String>
    ): String? =
        supportedAbis.firstOrNull { abi ->
            abi.isNotBlank() && abiModules.any {
                matchesAbiTokens(it, buildAbiTokens(abi))
            }
        }

    private fun unusedAbiModules(moduleNames: List<String>): Set<String> {
        val abiModules = moduleNames.filter(::hasAbiQualifier)
        if (abiModules.size <= 1) return emptySet()
        val supportedTokens = supportedAbiTokens(abiModules)
        if (supportedTokens.isEmpty()) return emptySet()
        if (abiModules.none { matchesAbiTokens(it, supportedTokens) }) return emptySet()
        return abiModules.filter { shouldSkipModule(it, supportedTokens) }.toSet()
    }

    private fun hasAbiQualifier(moduleName: String): Boolean =
        matchesAbiTokens(
            moduleName = moduleName,
            abiTokens = KNOWN_ABIS.flatMap { buildAbiTokens(it) }.toSet()
        )

    private fun matchesAbiTokens(
        moduleName: String,
        abiTokens: Set<String>
    ): Boolean {
        val lower = moduleName.lowercase(Locale.ROOT)
        return abiTokens.any { token -> lower.contains(token.lowercase(Locale.ROOT)) }
    }

    private fun shouldSkipModule(
        moduleName: String,
        supportedTokens: Set<String>
    ): Boolean {
        if (!hasAbiQualifier(moduleName)) return false
        return !matchesAbiTokens(moduleName, supportedTokens)
    }

    private fun unneededSplitModules(
        moduleNames: List<String>,
        localeTokens: Set<String>,
        densityQualifier: String?
    ): Set<String> {
        val allowedDensityQualifiers = supportedDensityQualifiers(moduleNames, densityQualifier)
        val languageModules = moduleNames.filter(::hasLanguageQualifier)
        val canTrimLanguageModules = languageModules.size > 1
        return moduleNames.filterTo(linkedSetOf()) { moduleName ->
            (canTrimLanguageModules && shouldSkipLanguageModule(moduleName, localeTokens)) ||
                shouldSkipDensityModule(moduleName, allowedDensityQualifiers)
        }
    }

    private fun hasLanguageQualifier(moduleName: String): Boolean =
        splitConfigQualifiers(moduleName).any { qualifier ->
            parseLocaleQualifier(qualifier) != null
        }

    private fun shouldSkipLanguageModule(
        moduleName: String,
        localeTokens: Set<String>
    ): Boolean {
        val qualifiers = splitConfigQualifiers(moduleName)
        if (qualifiers.isEmpty()) return false
        if (isAbiSplit(moduleName)) return false

        return qualifiers.any { qualifier ->
            parseLocaleQualifier(qualifier)?.let { localeQualifier ->
                !matchesLocaleQualifier(localeQualifier, localeTokens)
            } ?: false
        }
    }

    private fun shouldSkipDensityModule(
        moduleName: String,
        allowedDensityQualifiers: Set<String>
    ): Boolean {
        val qualifiers = splitConfigQualifiers(moduleName)
        if (qualifiers.isEmpty() || isAbiSplit(moduleName)) return false
        if (allowedDensityQualifiers.isEmpty()) return false
        return qualifiers.any { qualifier ->
            isDensityQualifier(qualifier) && qualifier !in allowedDensityQualifiers
        }
    }

    private fun supportedDensityQualifiers(
        moduleNames: List<String>,
        densityQualifier: String?
    ): Set<String> {
        if (densityQualifier == null) return emptySet()
        val availableQualifiers = moduleNames
            .flatMap(::splitConfigQualifiers)
            .filter(::isDensityQualifier)
            .toSet()
        if (availableQualifiers.isEmpty()) return emptySet()
        if (availableQualifiers.size == 1) return emptySet()
        if (densityQualifier in availableQualifiers) return setOf(densityQualifier)

        val targetDensity = DENSITY_DPI_VALUES[densityQualifier] ?: return availableQualifiers
        val availableDensityValues = availableQualifiers.mapNotNull { qualifier ->
            DENSITY_DPI_VALUES[qualifier]?.let { densityValue ->
                qualifier to densityValue
            }
        }
        if (availableDensityValues.isEmpty()) return availableQualifiers

        val closestDistance = availableDensityValues.minOf { (_, densityValue) ->
            kotlin.math.abs(densityValue - targetDensity)
        }
        return availableDensityValues
            .filter { (_, densityValue) ->
                kotlin.math.abs(densityValue - targetDensity) == closestDistance
            }
            .mapTo(linkedSetOf()) { (qualifier, _) -> qualifier }
    }

    private fun isAbiSplit(moduleName: String): Boolean {
        val lower = moduleName.lowercase(Locale.ROOT)
        val knownTokens = KNOWN_ABIS.flatMap { buildAbiTokens(it) }.toSet()
        return knownTokens.any { lower.contains(it) }
    }

    private fun splitConfigQualifiers(moduleName: String): List<String> {
        val normalized = moduleName.lowercase(Locale.ROOT).removeSuffix(".apk")
        val splitIndex = normalized.indexOf("split_config.")
        val configIndex = normalized.indexOf("config.")
        val startIndex = when {
            splitIndex != -1 -> splitIndex + "split_config.".length
            configIndex != -1 -> configIndex + "config.".length
            else -> return emptyList()
        }
        val tail = normalized.substring(startIndex)
        return tail.split('.').filter { it.isNotBlank() }
    }

    private fun isDensityQualifier(token: String): Boolean = token in DENSITY_QUALIFIERS

    private data class LocaleQualifier(val language: String, val region: String?)

    private fun parseLocaleQualifier(rawToken: String): LocaleQualifier? {
        val token = rawToken.replace('-', '_')
        val parts = token.split('_').filter { it.isNotBlank() }
        if (parts.isEmpty()) return null
        val language = parts[0]
        if (language.length !in 2..3 || !language.all { it.isLetter() }) return null
        val region = parts.getOrNull(1)
            ?.removePrefix("r")
            ?.takeIf { it.length in 2..3 && it.all { ch -> ch.isLetterOrDigit() } }
        return LocaleQualifier(language.lowercase(Locale.ROOT), region?.lowercase(Locale.ROOT))
    }

    private fun matchesLocaleQualifier(
        qualifier: LocaleQualifier,
        localeTokens: Set<String>
    ): Boolean {
        val language = qualifier.language
        val region = qualifier.region
        return if (region == null) {
            localeTokens.contains(language)
        } else {
            localeTokens.contains("${language}_r$region") ||
                localeTokens.contains("${language}_$region") ||
                localeTokens.contains("${language}-$region")
        }
    }

    private fun deviceLocaleTokens(): Set<String> {
        val locales = RuntimeDevice.locales

        return locales.flatMap { locale ->
            buildLocaleTokens(locale)
        }.map { it.lowercase(Locale.ROOT) }.toSet()
    }

    private fun buildLocaleTokens(locale: Locale): Set<String> {
        val tokens = LinkedHashSet<String>()
        val language = locale.language.lowercase(Locale.ROOT)
        if (language.isBlank()) return tokens
        tokens.add(language)
        val region = locale.country.lowercase(Locale.ROOT)
        if (region.isNotBlank()) {
            tokens.add("${language}_r$region")
            tokens.add("${language}_$region")
            tokens.add("${language}-$region")
        }
        val script = locale.script.lowercase(Locale.ROOT)
        if (script.isNotBlank()) {
            tokens.add("${language}_$script")
            tokens.add("${language}-$script")
        }
        return tokens
    }

    private fun deviceDensityQualifier(): String? {
        val density = RuntimeDevice.densityDpi
        return when {
            density <= 120 -> "ldpi"
            density <= 160 -> "mdpi"
            density <= 213 -> "tvdpi"
            density <= 240 -> "hdpi"
            density <= 320 -> "xhdpi"
            density <= 480 -> "xxhdpi"
            else -> "xxxhdpi"
        }
    }

    private suspend fun extractSplitEntries(
        source: File,
        targetDir: File,
        onProgress: ((String) -> Unit)?,
        flattenRetry: Boolean
    ): List<ExtractedModule> =
        withContext(Dispatchers.IO) {
            val extracted = mutableListOf<ExtractedModule>()
            val usedLeafNames = HashSet<String>()
            coroutineContext.ensureActive()
            val splitEntryNames = splitApkEntryNames(source, flattenRetry)
            ZipFile(source).use { zip ->
                val apkEntries = zip.entries().asSequence()
                    .filterNot { it.isDirectory }
                    .filter { it.name in splitEntryNames }
                    .toList()

                if (apkEntries.isEmpty()) {
                    throw IOException("Split archive does not contain any APK entries.")
                }

                onProgress?.invoke("Extracting split APKs")
                apkEntries.forEach { entry ->
                    coroutineContext.ensureActive()
                    val entryName = entry.name.substringAfterLast('/')
                    require(usedLeafNames.add(entryName.uppercase(Locale.ROOT))) {
                        "Split archive contains colliding APK names: $entryName"
                    }
                    val destination = targetDir.resolve(entryName)
                    destination.parentFile?.mkdirs()
                    zip.getInputStream(entry).use { input ->
                        Files.newOutputStream(destination.toPath()).use { output ->
                            input.copyTo(output)
                        }
                    }
                    extracted += ExtractedModule(destination.name, destination)
                    coroutineContext.ensureActive()
                }
            }
            extracted
        }

    data class PreparationResult(
        val file: File,
        val merged: Boolean,
        val obbFiles: Map<String, File> = emptyMap(),
        val cleanup: () -> Unit = {}
    )

    private object defaultLogger : Logger() {
        override fun log(level: LogLevel, message: String) = Unit
    }
}
