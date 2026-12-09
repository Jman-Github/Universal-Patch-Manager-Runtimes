package app.universal.patch.manager.reseam.runtime

import app.reseam.sdk.Compatibility
import app.reseam.sdk.PatchRef
import app.reseam.sdk.PatchSpec
import org.junit.Assert.assertEquals
import org.junit.Test

class ReseamBundleSelectionTest {
    private fun patch(bundle: String, id: String = "patch", vararg deps: PatchRef, hidden: Boolean = false) =
        PatchSpec(bundle, id, id, hidden, "", true, deps.toList(), Compatibility.Universal,
            emptyList(), translations = emptyList())

    @Test fun onlySelectedCopyReachesSdkEvenWithUnrelatedEnabledSources() {
        val official = patch("official")
        val catalogs = listOf(listOf(official), listOf(official), listOf(patch("unrelated")))
        for (source in 0..1) {
            assertEquals(listOf(source), ReseamBundleSelection.select(catalogs, mapOf(source to listOf(official))))
        }
    }

    @Test fun followsOnlySelectedPatchesThroughHiddenDependencies() {
        val chosen = patch("official", "chosen", PatchRef("official", "hidden"))
        val hidden = patch("official", "hidden", PatchRef("library", "shared"), hidden = true)
        val other = patch("official", "unused", PatchRef("unrelated", "patch"))
        val shared = patch("library", "shared", PatchRef("base", "patch"), hidden = true)
        val catalogs = listOf(listOf(shared), listOf(patch("unrelated")), listOf(chosen, hidden, other), listOf(patch("base")))
        assertEquals(listOf(0, 2, 3), ReseamBundleSelection.select(catalogs, mapOf(2 to listOf(chosen))))
    }

    @Test fun explicitSourcesWinForSharedDependenciesRegardlessOfSelectionOrder() {
        val root = patch("root", "chosen", PatchRef("lib", "patch"))
        val lib = patch("lib")
        val catalogs = listOf(listOf(lib), listOf(root), listOf(lib))
        assertEquals(listOf(1, 2), ReseamBundleSelection.select(catalogs, mapOf(1 to listOf(root), 2 to listOf(lib))))
    }

    @Test(expected = IllegalArgumentException::class)
    fun selectedCopiesCannotMixDifferentPatchesFromTheSameBundle() {
        val a = patch("official", "first")
        val b = patch("official", "second")
        ReseamBundleSelection.select(listOf(listOf(a), listOf(b)), mapOf(0 to listOf(a), 1 to listOf(b)))
    }

    @Test(expected = IllegalArgumentException::class)
    fun ambiguousRequiredDependencyRequiresExplicitSourceChoice() {
        val root = patch("root", "chosen", PatchRef("library", "patch"))
        val lib = listOf(patch("library"))
        ReseamBundleSelection.select(listOf(listOf(root), lib, lib), mapOf(0 to listOf(root)))
    }

    @Test fun irrelevantDuplicateSourcesDoNotBlockTheRun() {
        val root = patch("root")
        val lib = listOf(patch("library"))
        assertEquals(listOf(0), ReseamBundleSelection.select(listOf(listOf(root), lib, lib), mapOf(0 to listOf(root))))
    }

    @Test fun archiveWithTheRightBundleNameButNoRequestedPatchStaysOut() {
        val root = patch("root", "chosen", PatchRef("lib", "missing"))
        assertEquals(listOf(0), ReseamBundleSelection.select(
            listOf(listOf(root), listOf(patch("lib", "unrelated"))), mapOf(0 to listOf(root))
        ))
    }

    @Test fun onlyCopyDeclaringAllRequiredPatchesIsLoadedRegardlessOfDependencyOrder() {
        val shared = patch("lib", "shared")
        val current = patch("lib", "current")
        val refs = listOf(PatchRef("lib", "shared"), PatchRef("lib", "current"))
        for (order in listOf(refs, refs.reversed())) {
            val root = patch("root", "chosen", *order.toTypedArray())
            assertEquals(listOf(0, 2), ReseamBundleSelection.select(
                listOf(listOf(root), listOf(shared), listOf(shared, current)), mapOf(0 to listOf(root))
            ))
        }
    }

    @Test fun transitiveRequirementCanDisambiguateCopiesOfAnotherBundle() {
        val root = patch("root", "chosen", PatchRef("lib", "shared"), PatchRef("helper", "entry"))
        val helper = patch("helper", "entry", PatchRef("lib", "current"))
        val shared = patch("lib", "shared")
        val current = patch("lib", "current")
        assertEquals(listOf(0, 2, 3), ReseamBundleSelection.select(
            listOf(listOf(root), listOf(shared), listOf(helper), listOf(shared, current)), mapOf(0 to listOf(root))
        ))
    }

    @Test fun explicitlySelectedCopyIsNeverSupplementedWithAnotherCopy() {
        val root = patch("root", "chosen", PatchRef("lib", "missingFromSelected"))
        val chosen = patch("lib", "chosen")
        assertEquals(listOf(0, 1), ReseamBundleSelection.select(
            listOf(listOf(root), listOf(chosen), listOf(patch("lib", "missingFromSelected"))),
            mapOf(0 to listOf(root), 1 to listOf(chosen))
        ))
    }

    @Test(expected = IllegalArgumentException::class)
    fun disjointCopiesCannotBeCombinedToSatisfyOneDependencyBundle() {
        val root = patch("root", "chosen", PatchRef("lib", "one"), PatchRef("lib", "two"))
        ReseamBundleSelection.select(
            listOf(listOf(root), listOf(patch("lib", "one")), listOf(patch("lib", "two"))),
            mapOf(0 to listOf(root))
        )
    }

    @Test fun cyclesAndMissingDependenciesAreLeftToTheSdk() {
        val root = patch("root", "chosen", PatchRef("lib", "dep"), PatchRef("absent", "dep"))
        val lib = patch("lib", "dep", PatchRef("root", "chosen"))
        assertEquals(listOf(0, 1), ReseamBundleSelection.select(listOf(listOf(root), listOf(lib)), mapOf(0 to listOf(root))))
    }
}
