package maryk.generator.proto3

import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.EnumDefinition
import maryk.core.query.DefinitionsConversionContext
import maryk.core.yaml.MarykYamlModelReader
import maryk.generator.kotlin.GenerationContext
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class Proto3EnumBindingTest {
    @Test
    fun externalEnumWithEqualCasesDoesNotHideAReferencedName() {
        val first = model("First", enumField(1, "state", "ExternalState"))
        val declared = (first[1u]!!.definition as EnumDefinition<*>).enum
        val second = model("Second", enumField(1, "state", "LocalState"))
        val schema = buildString { second.generateProto3Schema(GenerationContext(mutableListOf(declared)), ::append) }
        assertTrue("enum LocalState {" in schema, schema)
        assertTrue("LocalState state = 1;" in schema, schema)
    }

    @Test
    fun distinctNestedEnumsCannotDeclareTheSameScopeSymbol() {
        val second = model("Second", enumField(1, "state", "FirstState"), enumField(2, "other", "SecondState"))
        assertFailsWith<IllegalArgumentException> {
            second.generateProto3Schema(GenerationContext()) {}
        }
    }

    private fun model(name: String, vararg fields: String) =
        RootDataModel.Model.Serializer.readJson(
            MarykYamlModelReader("name: $name\n" + fields.joinToString("\n")),
            DefinitionsConversionContext(),
        ).toDataObject()

    private fun enumField(index: Int, field: String, name: String) = """
        ? $index: $field
        : !Enum
          enum:
            name: $name
            cases:
              1: READY
    """.trimIndent()
}
