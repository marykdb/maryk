package io.maryk.app.data

import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.string
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails

class RecordYamlBoundaryTest {
    @Test
    fun recordEditsRequireOneCompleteDocumentWithKnownFields() {
        val model = EditableYamlRecord
        val accepted = parseValuesFromYaml(model, "--- # edit\nlabel: new\n...\n# end\n")
        assertEquals("new", accepted[model.label.ref()])
        for (yaml in listOf(
            "{label: new, typo: text}",
            "{label: new, oldLabel: other}",
            "{label: new}\n--- {label: ignored}",
            "{label: new}\n...\n{label: ignored}",
            "{label: new}\n... trailing values",
            "{label: new}\n--- # empty second document",
        )) {
            assertFails(yaml) { parseValuesFromYaml(model, yaml) }
        }
    }
}

private object EditableYamlRecord : RootDataModel<EditableYamlRecord>() {
    val label by string(1u, alternativeNames = setOf("oldLabel"))
}
