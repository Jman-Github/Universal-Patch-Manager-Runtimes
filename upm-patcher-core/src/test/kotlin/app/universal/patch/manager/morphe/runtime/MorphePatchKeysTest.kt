package app.universal.patch.manager.morphe.runtime

import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.FormFactor
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.option
import app.morphe.patcher.patch.intOption
import app.morphe.patcher.patch.stringOption
import org.junit.Assert.*
import org.junit.Test

class MorphePatchKeysTest {
    private val pkg = "test.app"
    private fun MorphePatchKeys.selected(keys: List<String>, pkg: String, factor: FormFactor?) =
        forInput(pkg, factor).selected(keys)
    private fun variant(factor: FormFactor, description: String) = patch(name = "Ads", description = description) {
        compatibleWith(Compatibility(packageName = pkg, name = pkg, formFactor = factor))
        stringOption("color", null)
        intOption("size", 1)
    }

    @Test fun metadataAndReorderedExecutionIdentifyExactlyTheSameBuild() {
        val phone = variant(FormFactor.MOBILE, "phone")
        val tv = variant(FormFactor.TV, "tv")
        val metadata = MorpheRuntimeEntry.metadataFor(listOf(phone, tv))
        val ids = metadata.associate { it["description"] to it["selectionId"] as String }
        assertNotEquals(ids["phone"], ids["tv"])
        val index = MorphePatchKeys(listOf(tv, phone))
        val tvId = ids.getValue("tv")
        assertSame(tv, index.selected(listOf(tvId), pkg, null)[tvId])
        assertSame(tv, index.selected(listOf(tvId), pkg, FormFactor.TV)[tvId])
        assertThrows(IllegalArgumentException::class.java) { index.selected(listOf(tvId), pkg, FormFactor.MOBILE) }
        assertThrows(IllegalArgumentException::class.java) { index.selected(listOf(tvId, "missing"), pkg, FormFactor.TV) }
        assertSame(tv, index.selected(listOf("Ads"), pkg, FormFactor.TV)["Ads"])
        val surviving = MorphePatchKeys(listOf(tv))
        assertSame(tv, surviving.selected(listOf(tvId), pkg, FormFactor.TV)[tvId])
        assertThrows(IllegalArgumentException::class.java) { surviving.selected(listOf(ids.getValue("phone")), pkg, FormFactor.TV) }
        assertThrows(IllegalArgumentException::class.java) { index.selected(listOf("Ads"), pkg, null) }
    }

    private fun buildPatch(name: String, factor: FormFactor, target: String = pkg) = patch(name = name) {
        compatibleWith(Compatibility(packageName = target, name = target, formFactor = factor))
        intOption("size", 1)
    }

    @Test fun legacyDownloaderDefaultsKeepOnlyTheDetectedBuildAndItsOptions() {
        val phone = buildPatch("Phone", FormFactor.MOBILE)
        val tv = buildPatch("TV", FormFactor.TV)
        val common = patch(name = "Common") {}
        val keys = MorphePatchKeys(listOf(phone, common, tv))
        val submitted = listOf("TV", "Phone", "Common")
        val options = mapOf("Phone" to mapOf("size" to 5), "TV" to mapOf("size" to 70))
        assertEquals(submitted, keys.forInput(pkg, null).selected(submitted).keys.toList())
        for ((factor, live) in listOf(FormFactor.MOBILE to phone, FormFactor.TV to tv)) {
            val input = keys.forInput(pkg, factor)
            val selected = input.selected(submitted)
            assertEquals(listOf(live.name, "Common"), selected.keys.toList())
            val steps = submitted.associateWith(selected::get).entries.inManagerStepOrder()
            val liveIndex = if (factor == FormFactor.TV) 2 else 1
            assertEquals(mapOf(common to 0, live to liveIndex), steps.mapValues { it.value.index })
            assertEquals(mapOf(live to options.getValue(requireNotNull(live.name))), input.optionsFor(selected.values, options))
        }
    }

    @Test fun legacyDownloaderNarrowingDoesNotMaskInvalidSelections() {
        val phone = buildPatch("Phone", FormFactor.MOBILE)
        val tv = buildPatch("TV", FormFactor.TV)
        val foreign = buildPatch("Foreign", FormFactor.MOBILE, "other.app")
        val first = variant(FormFactor.MOBILE, "first")
        val second = variant(FormFactor.MOBILE, "second")
        val keys = MorphePatchKeys(listOf(phone, tv, foreign, first, second))
        val input = keys.forInput(pkg, FormFactor.TV)
        val scoped = keys.byId.entries.single { it.value === first }.key
        val former = keys.formerIds.getValue(phone).first()
        for (badKey in listOf("missing", "Foreign", "Ads", scoped, former, "Phone", "TV")) {
            assertThrows(badKey, IllegalArgumentException::class.java) {
                input.selected(listOf("Phone", "TV", badKey))
            }
        }
        assertTrue(input.selected(listOf("Phone")).isEmpty())
        assertThrows(IllegalArgumentException::class.java) { input.selected(listOf("Phone", "Phone")) }
        val tvId = keys.formerIds.getValue(tv).first()
        assertThrows(IllegalArgumentException::class.java) { input.selected(listOf("Phone", tvId)) }
        val singleBuild = MorphePatchKeys(listOf(phone, patch(name = "Common") {}))
        assertThrows(IllegalArgumentException::class.java) {
            singleBuild.forInput(pkg, FormFactor.TV).selected(listOf("Phone", "Common"))
        }
    }

    @Test fun doubleOptionMetadataRoundTripsWithoutNarrowingTheSdkValue() {
        val precise = 1.0000000000000002
        val patch = patch(name = "Scale") {
            option<Double>("scale", precise, mapOf("precise" to precise))
            option<List<Double>>("scales", listOf(precise))
        }
        val metadata = MorpheRuntimeEntry.metadataFor(listOf(patch)).single()
        val rows = (metadata["options"] as List<*>).map { it as Map<*, *> }.associateBy { it["key"] }
        assertEquals(precise, rows.getValue("scale")["default"])
        assertEquals(mapOf("precise" to precise), rows.getValue("scale")["presets"])
        assertEquals(listOf(precise), rows.getValue("scales")["default"])
        val input = MorphePatchKeys(listOf(patch)).forInput(pkg, null)
        val options = mapOf("Scale" to rows.mapValues { it.value["default"] })
        val values = input.optionsFor(input.selected(listOf("Scale")).values, options).getValue(patch)
        for ((key, value) in values) patch.options[key] = value
        assertEquals(precise, patch.options.getValue("scale").value)
        assertEquals(listOf(precise), patch.options.getValue("scales").value)

        // Older managers encoded Double options as Float. Restore the declared SDK types.
        val legacy = mapOf("Scale" to mapOf("scale" to 1.25f, "scales" to listOf(2.5f)))
        assertEquals(mapOf("scale" to 1.25, "scales" to listOf(2.5)),
            input.optionsFor(listOf(patch), legacy)[patch])
    }

    @Test fun anyPackageTargetsParticipateInBuildDetection() {
        val anyTv = patch(name = "TV") { compatibleWith(Compatibility(appIconColor = "#123456", targets = listOf(AppTarget(version = null)), formFactor = FormFactor.TV)) }
        val phone = variant(FormFactor.MOBILE, "phone")
        val named = MorphePatchKeys(listOf(anyTv, phone))
        assertTrue(named.hasMultipleBuilds(pkg))
        assertFalse(named.hasMultipleBuilds("other.app"))
        val anyPhone = patch(name = "Phone") { compatibleWith(Compatibility(appIconColor = "#123456", targets = listOf(AppTarget(version = null)), formFactor = FormFactor.MOBILE)) }
        val generic = MorphePatchKeys(listOf(anyTv, anyPhone))
        assertTrue(generic.hasMultipleBuilds("other.app"))
        val tv = generic.forInput("other.app", FormFactor.TV)
        assertSame(anyTv, tv.selected(listOf("TV"))["TV"])
        assertTrue(tv.selected(listOf("Phone")).isEmpty())
    }

    @Test fun sdkRejectsVersionRestrictionsOnAnyPackageTargets() {
        // The manager can represent these rows by form factor alone.
        assertThrows(IllegalArgumentException::class.java) {
            Compatibility(appIconColor = "#123456", formFactor = FormFactor.TV,
                targets = listOf(AppTarget(version = "2")))
        }
    }

    @Test fun certificatePinsStayWithTheirPackageInBridgeMetadata() {
        val digest = "ab".repeat(32)
        val model = patch(name = "Signed") {
            compatibleWith(Compatibility(packageName = pkg, name = pkg, signatures = setOf(digest)))
        }
        val rows = MorpheRuntimeEntry.metadataFor(listOf(model)).single()["compatiblePackages"] as List<*>
        val target = rows.single() as Map<*, *>
        assertEquals(pkg, target["packageName"])
        assertEquals(listOf(digest), target["signatures"])
    }

    @Test fun anAnyVersionFallbackStillAllowsUnlistedVersions() {
        val compatibility = Compatibility(packageName = pkg, name = pkg,
            targets = listOf(AppTarget(version = "2"), AppTarget(version = null)))
        val model = patch(name = "Versions") { compatibleWith(compatibility) }
        val rows = MorpheRuntimeEntry.metadataFor(listOf(model)).single()["compatiblePackages"] as List<*>
        val versions = rows.map { (it as Map<*, *>)["versions"] as? List<*> }
        assertTrue(compatibility.supports("1"))
        assertTrue("Bridge metadata lost the SDK's any-version fallback", versions.any { it.isNullOrEmpty() })
        assertTrue("Explicit recommendations must be preserved", versions.any { it?.contains("2") == true })
    }

    @Test fun optionsResolveIndependentlyOfWhichSelectionKeyWasSaved() {
        val phone = variant(FormFactor.MOBILE, "phone")
        val tv = variant(FormFactor.TV, "tv")
        val keys = MorphePatchKeys(listOf(phone, tv))
        val tvId = keys.byId.entries.single { it.value === tv }.key
        val scoped = keys.forInput(pkg, FormFactor.TV)
        val raw = mapOf(tvId to mapOf("color" to null), "Ads" to mapOf("color" to "old", "size" to 3))
        for (saved in listOf("Ads", tvId)) {
            assertEquals(mapOf(tv to mapOf("color" to null, "size" to 3)), scoped.optionsFor(scoped.selected(listOf(saved)).values, raw))
        }
        assertThrows(IllegalArgumentException::class.java) { scoped.selected(listOf("Ads", tvId)) }
        val unknown = keys.forInput(pkg, null)
        // Selecting one variant is not evidence that an old ambiguous option belongs to it.
        assertEquals(mapOf(tv to mapOf("color" to null)), unknown.optionsFor(listOf(tv), raw))
        assertTrue(keys.forInput(pkg, FormFactor.MOBILE).optionsFor(listOf(phone), mapOf(tvId to mapOf("color" to 1))).isEmpty())
    }

    @Test fun obsoleteSavedOptionsDoNotPreventApplyingCurrentOptions() {
        val tv = variant(FormFactor.TV, "tv")
        val keys = MorphePatchKeys(listOf(tv, variant(FormFactor.MOBILE, "mobile"))).forInput(pkg, FormFactor.TV)
        val selected = keys.selected(listOf("Ads")).values
        val old = mapOf("Ads" to mapOf("removed" to 42, "size" to 3))
        val resolved = keys.optionsFor(selected, old)
        resolved.forEach { (patch, options) -> options.forEach { (key, value) -> patch.options[key] = value } }
        assertEquals(mapOf(tv to mapOf("size" to 3)), resolved)
    }

    @Test fun progressIndexesFollowTheSubmittedKeyAcrossBundlesNotTheSharedDisplayName() {
        val phone = variant(FormFactor.MOBILE, "phone")
        val tv = variant(FormFactor.TV, "tv")
        val variants = MorphePatchKeys(listOf(phone, tv))
        val phoneId = variants.byId.entries.single { it.value === phone }.key
        // By display name Ads sorts first, but by submitted key Ads A sorts before Ads [morphe:...].
        val other = patch(name = "Ads A") {}
        val otherRows = MorphePatchKeys(listOf(other)).forInput(pkg, null).selected(listOf("Ads A"))
        val keys = variants.forInput(pkg, FormFactor.MOBILE)
        val canonical = (keys.selected(listOf(phoneId)).entries + otherRows.entries).inManagerStepOrder()
        assertEquals(mapOf(other to 0, phone to 1), canonical.mapValues { it.value.index })
        // Older managers may still send a plain key; their original step order remains valid.
        val legacy = (otherRows.entries + keys.selected(listOf("Ads")).entries).inManagerStepOrder()
        assertEquals(mapOf(phone to 0, other to 1), legacy.mapValues { it.value.index })
    }

    @Test fun repeatedPatchInstancesCannotCreateExtraProgressSteps() {
        val tv = variant(FormFactor.TV, "tv")
        val keys = MorphePatchKeys(listOf(tv, variant(FormFactor.MOBILE, "phone")))
        val id = keys.byId.entries.single { it.value === tv }.key
        val scoped = keys.forInput(pkg, FormFactor.TV)
        val original = scoped.selected(listOf("Ads")).entries
        for (alias in listOf("Ads", id)) {
            val second = scoped.selected(listOf(alias)).entries
            assertThrows(IllegalArgumentException::class.java) { (original.toList() + second).inManagerStepOrder() }
        }
        assertThrows(IllegalArgumentException::class.java) { scoped.selected(listOf(id, id)) }
        val other = variant(FormFactor.TV, "other bundle")
        val otherRows = MorphePatchKeys(listOf(other)).forInput(pkg, FormFactor.TV).selected(listOf("Ads"))
        val steps = (original.toList() + otherRows.entries).inManagerStepOrder()
        assertEquals(mapOf(tv to 0, other to 1), steps.mapValues { it.value.index })
    }

    @Test fun overlappingVariantsNeverFallBackToBundleOrder() {
        val first = variant(FormFactor.MOBILE, "first")
        val second = variant(FormFactor.MOBILE, "second")
        val keys = MorphePatchKeys(listOf(first, second)).byId
        assertEquals(keys, MorphePatchKeys(listOf(second, first)).byId)
        assertEquals(setOf(first, second), keys.values.toSet())
        assertThrows(IllegalArgumentException::class.java) {
            MorphePatchKeys(listOf(first, variant(FormFactor.MOBILE, "first")))
        }
        assertEquals(mapOf("Ads" to first), MorphePatchKeys(listOf(first)).byId)
    }
}
