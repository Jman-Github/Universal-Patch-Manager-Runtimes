package app.universal.patch.manager.morphe.runtime

import app.morphe.patcher.patch.FormFactor
import app.morphe.patcher.patch.Option
import app.morphe.patcher.patch.Patch
import app.universal.patch.manager.patcher.StepId
import java.security.MessageDigest

private const val DUPLICATE_SELECTION = "Multiple selections identify the same patch. Re-open patch selection."

internal typealias MorphePatchSteps = Map<Patch, StepId.ExecutePatch>

/** Manager sorts every submitted key, including defaults removed after download. */
internal fun Iterable<Map.Entry<String, Patch?>>.inManagerStepOrder(): MorphePatchSteps = buildMap {
    // Stable sorting preserves bundle order for equal keys, even if one is filtered out.
    this@inManagerStepOrder.sortedBy { it.key }.forEachIndexed { index, (_, patch) ->
        if (patch == null) return@forEachIndexed
        require(put(patch, StepId.ExecutePatch(index)) == null) { DUPLICATE_SELECTION }
    }
}

// Older managers encoded Double options as Float. Leave other types to the SDK validator.
private fun Option<*>.restoreLegacyDouble(value: Any?): Any? = when {
    value is Float && type.classifier == Double::class -> value.toDouble()
    value is List<*> && type.classifier == List::class &&
        type.arguments.singleOrNull()?.type?.classifier == Double::class && value.any { it is Float } ->
        value.map { if (it is Float) it.toDouble() else it }
    else -> value
}

/** Keys are assigned to the complete bundle, never to a filtered, reordered app list. */
internal class MorphePatchKeys(patches: Collection<Patch>) {
    val byId: Map<String, Patch> = buildMap {
        val groups = patches.filter { it.name != null }.groupBy { requireNotNull(it.name) }
        for ((name, group) in groups) {
            if (group.size == 1) {
                put(name, group.single()) // Keep existing saved selections and options verbatim.
                continue
            }
            for ((scope, variants) in group.groupBy { it.scopeKey() }) {
                for (patch in variants) {
                    // Package + build is normally enough. Do not churn those IDs on a version bump.
                    val identity = if (variants.size == 1) listOf(scope) else listOf(scope, patch.variantKey())
                    val id = idFor(name, identity)
                    require(id !in groups && put(id, patch) == null) {
                        "Cannot distinguish same-name Morphe patches '$name' from their metadata."
                    }
                }
            }
        }
    }

    // A bundle update can add/remove a sibling. Recognize the previous shape only if it
    // still resolves to exactly one row; the manager reads these same aliases from metadata.
    val formerIds: Map<Patch, List<String>> by lazy {
        byId.entries.associate { (id, patch) ->
            val name = requireNotNull(patch.name)
            val scope = patch.scopeKey()
            patch to listOf(idFor(name, listOf(scope)), idFor(name, listOf(scope, patch.variantKey())))
                .filter { it != id && it !in byId }
        }
    }

    fun hasMultipleBuilds(packageName: String) = byId.values.asSequence()
        .flatMap { it.compatibility.orEmpty() }.filter { it.packageName == null || it.packageName == packageName }
        .mapNotNull { it.formFactor }.distinct().take(2).count() == 2

    /** Also accepts an old plain name, but only if exactly one candidate fits the actual input. */
    fun forInput(packageName: String, factor: FormFactor?): InputKeys {
        fun matches(patch: Patch, build: FormFactor?) = patch.compatibility?.any { target ->
            (target.packageName == null || target.packageName == packageName) &&
                (build == null || target.formFactor == null || target.formFactor == build)
        } ?: true
        val applicable = byId.filterValues { matches(it, factor) }
        // Protocol 1 managers could select both builds before download. Only bundle-unique
        // names are plain IDs, and only the detected build may exclude them.
        val otherBuild = if (factor == null || !hasMultipleBuilds(packageName)) emptyMap() else
            byId.filter { (id, patch) -> id == patch.name && id !in applicable && matches(patch, null) }
        val aliases = mutableMapOf<String, Patch?>()
        applicable.values.forEach { patch ->
            (formerIds.getValue(patch) + requireNotNull(patch.name)).forEach { alias ->
                aliases[alias] = if (alias in aliases) null else patch
            }
        }
        val index = buildMap {
            aliases.forEach { (alias, patch) -> if (patch != null) put(alias, patch) }
            putAll(applicable)
        }
        return InputKeys(packageName, applicable, index, otherBuild)
    }

    class InputKeys(
        private val packageName: String,
        private val canonical: Map<String, Patch>,
        private val index: Map<String, Patch>,
        private val otherBuild: Map<String, Patch>
    ) {
        fun selected(keys: List<String>): Map<String, Patch> {
            val requested = keys.associateWith { key -> index[key] ?: otherBuild[key] ?: unavailable(key) }
            require(requested.values.toSet().size == keys.size) { DUPLICATE_SELECTION }
            val omitted = requested.keys.firstOrNull { it !in index } ?: return requested
            val selected = requested.filterKeys { it in index }
            // A scoped ID identifies a newer request, not a legacy list of defaults.
            if (selected.any { (key, patch) -> key != patch.name }) unavailable(omitted)
            // A legacy download may leave this bundle empty. The run checks all bundles together.
            return selected
        }

        private fun unavailable(key: String): Nothing = throw IllegalArgumentException(
            "Patch '$key' is unavailable or ambiguous for $packageName. Re-open patch selection."
        )

        fun optionsFor(selected: Collection<Patch>, options: Map<*, *>): Map<Patch, Map<String, Any?>> {
            val allowed = selected.toSet()
            val result = mutableMapOf<Patch, MutableMap<String, Any?>>()
            // Selections and options can be migrated independently. Merge by actual patch and
            // option key, giving canonical values (including explicit nulls) the final say.
            options.keys.filterIsInstance<String>().sortedWith(compareBy({ it in canonical }, { it })).forEach { key ->
                val patch = index[key]?.takeIf { it in allowed } ?: return@forEach
                val values = options[key] as? Map<*, *> ?: return@forEach
                // Old settings may outlive an option. Let the SDK validate values of live options only.
                for ((name, value) in values) {
                    if (name !is String || name !in patch.options.keys) continue
                    val option = patch.options[name]
                    result.getOrPut(patch, ::mutableMapOf)[name] = option.restoreLegacyDouble(value)
                }
            }
            return result
        }
    }

    private fun Patch.scopeKey() = compatibility.orEmpty().map {
        pack(listOf(it.packageName.orEmpty(), it.formFactor?.name.orEmpty()))
    }.distinct().sorted().let(::pack)

    private fun Patch.variantKey() = pack(listOf(
        description.orEmpty(), category.orEmpty(),
        pack(options.keys.sorted()), // Reflection type strings differ between ART and the slim JVM host.
        pack(compatibility.orEmpty().map { target ->
            pack(listOf(target.packageName.orEmpty(), target.formFactor?.name.orEmpty(),
                pack(target.targets.map { version ->
                    pack(listOf(version.version.orEmpty(), version.minSdk?.toString().orEmpty(),
                        pack(version.versionCodes.orEmpty().map { (abi, code) -> pack(listOf(abi.name, code.toString())) }.sorted())))
                }.sorted())))
        }.sorted())
    ))

    private fun pack(parts: List<String>) = parts.joinToString("") { "${it.length}:$it" }
    private fun idFor(name: String, parts: List<String>): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(pack(parts).toByteArray(Charsets.UTF_8))
        val hex = "0123456789abcdef"
        return buildString {
            append(name).append(" [morphe:")
            repeat(16) { index ->
                val value = bytes[index].toInt() and 255
                append(hex[value ushr 4]).append(hex[value and 15])
            }
            append(']')
        }
    }
}
