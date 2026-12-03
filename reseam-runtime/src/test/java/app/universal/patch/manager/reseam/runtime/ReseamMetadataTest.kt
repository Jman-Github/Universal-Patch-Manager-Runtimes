package app.universal.patch.manager.reseam.runtime

import app.reseam.sdk.*
import org.junit.Assert.*
import org.junit.Test

class ReseamMetadataTest {
    private fun option(type: OptionType, default: OptionValue? = null) =
        OptionDeclaration("key", "Title", "Description", type, default, null, false, presets = emptyList())

    @Test fun optionNumbersKeepSdkPrecision() {
        val integer = Long.MAX_VALUE
        val decimal = 1.23456789012345
        assertEquals(integer, ReseamMetadata.value(OptionValue.Int(integer)))
        assertEquals(decimal, ReseamMetadata.value(OptionValue.Float(decimal)))
        assertEquals(OptionValue.Int(integer), ReseamMetadata.optionValue(option(OptionType.INT), integer))
        assertEquals(OptionValue.Float(decimal), ReseamMetadata.optionValue(option(OptionType.FLOAT), decimal))
    }

    @Test fun listsAndPathsKeepTheirTypes() {
        val list = listOf("one", "two")
        assertEquals(OptionValue.TextList(list), ReseamMetadata.optionValue(option(OptionType.STRING_LIST), list))
        assertEquals(OptionValue.Path("/cache/file"), ReseamMetadata.optionValue(option(OptionType.PATH), "/cache/file"))
    }

    @Test fun namedThemePresetsKeepTheirLabelsAndValues() {
        val declaration = option(OptionType.STRING).copy(
            validValues = listOf("#000000", "#ffffff"),
            presets = listOf(
                OptionPreset("OLED", OptionValue.Text("#000000")),
                OptionPreset("Light", OptionValue.Text("#ffffff"))
            ),
            allowsCustom = false
        )

        val metadata = optionMetadata(declaration)

        assertEquals(listOf("OLED", "Light"), (metadata["presets"] as Map<*, *>).keys.toList())
        assertEquals(mapOf("OLED" to "#000000", "Light" to "#ffffff"), metadata["presets"])
        assertEquals(false, metadata["allowsCustom"])
        assertEquals(OptionValue.Text("#000000"), ReseamMetadata.optionValue(declaration, "#000000"))
    }

    @Test fun presetsWithTheSameLabelKeepTheirDistinctValues() {
        val declaration = option(OptionType.STRING).copy(
            presets = listOf(
                OptionPreset("Dark", OptionValue.Text("#000000")),
                OptionPreset("Dark", OptionValue.Text("#111111")),
                OptionPreset("Dark (2)", OptionValue.Text("#222222")),
                OptionPreset("Light", OptionValue.Text("#ffffff"))
            ),
            allowsCustom = false
        )

        val presets = optionMetadata(declaration)["presets"] as Map<*, *>

        assertEquals(
            listOf("Dark" to "#000000", "Dark (3)" to "#111111", "Dark (2)" to "#222222", "Light" to "#ffffff"),
            presets.toList()
        )
    }

    @Test fun listPresetsKeepAllItemsAndOlderChoicesStillWork() {
        val declaration = option(OptionType.STRING_LIST).copy(
            presets = listOf(OptionPreset("Languages", OptionValue.TextList(listOf("en", "es"))))
        )
        assertEquals(mapOf("Languages" to listOf("en", "es")), optionMetadata(declaration)["presets"])
        assertEquals(
            mapOf("en" to listOf("en")),
            optionMetadata(declaration.copy(presets = emptyList(), validValues = listOf("en")))["presets"]
        )
    }

    private fun optionMetadata(declaration: OptionDeclaration): Map<*, *> {
        val spec = PatchSpec("b", "a", "Name", false, "", true, emptyList(),
            Compatibility.Universal, listOf(declaration), translations = emptyList())
        return (ReseamMetadata.toMap(spec)["options"] as List<*>).single() as Map<*, *>
    }

    @Test fun duplicateDisplayNamesHaveDistinctSelections() {
        val first = PatchSpec(
            "b", "a", "Same", false, "", true, emptyList(),
            Compatibility.Universal, emptyList(), translations = emptyList()
        )
        val second = first.copy(id = "z")
        assertNotEquals(ReseamMetadata.label(first), ReseamMetadata.label(second))
        assertEquals(ReseamMetadata.label(first), ReseamMetadata.toMap(first)["name"])
        assertEquals("Same", ReseamMetadata.toMap(first)["displayName"])
        assertEquals("Same", ReseamMetadata.toMap(second)["displayName"])
        assertNull(ReseamMetadata.toMap(first)["compatiblePackages"])
    }

    @Test fun unrestrictedPackageAndPathMetadataMatchHostContract() {
        val spec = PatchSpec("b", "a", "Name", false, "", true, emptyList(),
            Compatibility.Packages(listOf(CompatiblePackage("app.example", emptyList(), intArrayOf()))),
            listOf(option(OptionType.PATH)), translations = emptyList())
        val map = ReseamMetadata.toMap(spec)
        val compatible = (map["compatiblePackages"] as List<*>).single() as Map<*, *>
        assertNull(compatible["versions"])
        val path = (map["options"] as List<*>).single() as Map<*, *>
        assertEquals("FilePath", path["explicitKind"])
    }
}
