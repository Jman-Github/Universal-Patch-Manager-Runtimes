package app.universal.patch.manager.reseam.runtime

import app.reseam.sdk.PatchRef
import app.reseam.sdk.PatchSpec

/** The SDK loads every extension DEX in every input archive, not just those of enabled patches. */
internal object ReseamBundleSelection {
    fun select(catalogs: List<List<PatchSpec>>, selected: Map<Int, List<PatchSpec>>): List<Int> {
        // The SDK validates that every patch in an archive belongs to its manifest's bundle.
        val providers = catalogs.indices.groupBy { catalogs[it].firstOrNull()?.bundle }
        val byId = catalogs.map { patches -> patches.associateBy { it.id } }
        val pinned = mutableMapOf<String, Int>()
        for ((source, patches) in selected) {
            for (patch in patches) {
                require(pinned.getOrPut(patch.bundle) { source } == source) {
                    "Select patches from only one source for each Reseam bundle: " + patch.bundle
                }
            }
        }

        // A dependency-only source must declare the requested IDs, not just share their bundle name.
        val candidates = mutableMapOf<String, Set<Int>>()
        val seen = mutableSetOf<PatchRef>()
        val pending = mutableSetOf<PatchRef>()
        fun requirePatch(ref: PatchRef) {
            if (!seen.add(ref)) return
            if (ref.bundle !in pinned) {
                val matches = providers[ref.bundle].orEmpty().filter { ref.id in byId[it] }.toSet()
                if (matches.isEmpty()) return // Let the SDK handle missing dependencies.
                val remaining = candidates[ref.bundle]?.intersect(matches) ?: matches
                require(remaining.isNotEmpty()) {
                    "No single enabled copy of ${ref.bundle} provides all required patches."
                }
                candidates[ref.bundle] = remaining
            }
            pending += ref
        }
        for (patches in selected.values) {
            for (patch in patches) patch.dependencies.forEach(::requirePatch)
        }
        while (pending.isNotEmpty()) {
            // Expand unambiguous sources first: their transitive requirements can settle a tie.
            val ready = pending.mapNotNull { ref ->
                (pinned[ref.bundle] ?: candidates[ref.bundle]?.singleOrNull())?.let { ref to it }
            }
            require(ready.isNotEmpty()) {
                "Multiple enabled copies provide the required patches for: " +
                    pending.map { it.bundle }.distinct().joinToString() + ". Disable duplicate sources."
            }
            for ((ref, source) in ready) {
                pending.remove(ref)
                byId[source][ref.id]?.dependencies?.forEach(::requirePatch)
            }
        }
        return (pinned.values + candidates.values.map { it.single() }).sorted()
    }
}
