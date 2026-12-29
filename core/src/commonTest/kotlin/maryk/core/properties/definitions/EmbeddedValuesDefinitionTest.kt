package maryk.core.properties.definitions

import maryk.checkJsonConversion
import maryk.checkProtoBufConversion
import maryk.checkYamlConversion
import maryk.core.models.DataModel
import maryk.core.properties.exceptions.NotEnoughItemsException
import maryk.core.properties.exceptions.TooManyItemsException
import maryk.core.properties.exceptions.ValidationUmbrellaException
import maryk.core.protobuf.ProtoBuf
import maryk.core.protobuf.WireType.LENGTH_DELIMITED
import maryk.core.protobuf.WriteCache
import maryk.core.query.DefinitionsContext
import maryk.json.JsonReader
import maryk.json.JsonWriter
import maryk.test.ByteCollector
import maryk.yaml.YamlReader
import maryk.yaml.YamlWriter
import maryk.test.models.TestMarykModel
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.expect

internal class EmbeddedValuesDefinitionTest {
    object MarykModel : DataModel<MarykModel>() {
        val string by string(
            index = 1u,
            regEx = "jur",
            default = "jur",
        )
    }

    private val def = EmbeddedValuesDefinition(
        dataModel = { MarykModel }
    )
    private val defMaxDefined = EmbeddedValuesDefinition(
        required = false,
        final = true,
        dataModel = { MarykModel },
        default = MarykModel.create {
            string with "default"
        }
    )

    @Test
    fun embeddedListRetainsNativeValidationAndResolvesTheChildLazily() {
        var resolved = false
        val list = embeddedListDefinition(
            dataModel = {
                resolved = true
                MarykModel
            },
            required = false,
            minSize = 1u,
            maxSize = 1u
        )
        assertFalse(resolved)
        assertTrue(list.valueDefinition.required)
        list.validateWithRef(newValue = null)
        val valid = MarykModel.create { string with "jur" }
        list.validateWithRef(newValue = listOf(valid))
        assertTrue(resolved)
        assertFailsWith<NotEnoughItemsException> { list.validateWithRef(newValue = emptyList()) }
        assertFailsWith<TooManyItemsException> { list.validateWithRef(newValue = listOf(valid, valid)) }
        assertFailsWith<ValidationUmbrellaException> {
            list.validateWithRef(newValue = listOf(MarykModel.create { string with "wrong" }))
        }
    }

    @Test
    fun emptyEmbeddedValueCollectionsRoundTripThroughYaml() {
        val list = embeddedListDefinition(dataModel = { MarykModel })
        val output = buildString {
            list.writeJsonValue(emptyList(), YamlWriter(::append))
        }
        expect("[]") { output }
        var offset = 0
        val reader = YamlReader { output.getOrNull(offset++) }
        reader.nextToken()
        expect(emptyList()) { list.readJson(reader) }
    }

    @Test
    fun hasValues() {
        expect(MarykModel) { def.dataModel }
    }

    @Test
    fun validate() {
        def.validateWithRef(newValue = MarykModel.create{})
        assertFailsWith<ValidationUmbrellaException> {
            def.validateWithRef(newValue = MarykModel.create { string with "wrong" })
        }
    }

    @Test
    fun convertObjectToJSONAndBack() {
        val value = MarykModel.create{}

        val output = buildString {
            val writer = JsonWriter(pretty = true) {
                append(it)
            }
            def.writeJsonValue(value, writer)
        }

        var index = 0
        val reader = JsonReader {
            output.getOrNull(index++)
        }

        expect(value) { def.readJson(reader) }
    }

    @Test
    fun fromStringRejectsTrailingContent() {
        assertFailsWith<Throwable> {
            def.fromString("""{"string":"jur"}{}""")
        }
        assertFailsWith<Throwable> {
            def.fromString("""{"string":"jur"} trailing""")
        }
    }

    @Test
    fun fromStringAllowsTrailingWhitespace() {
        expect(MarykModel.create {}) {
            def.fromString("{\"string\":\"jur\"} \n")
        }
    }

    @Test
    fun convertToProtoBufAndBack() {
        val bc = ByteCollector()
        val cache = WriteCache()

        val value = MarykModel.create{}

        bc.reserve(
            def.calculateTransportByteLengthWithKey(5, value, cache)
        )
        expect(7) { bc.bytes!!.size }
        def.writeTransportBytesWithKey(5, value, cache, bc::write, null)

        expect("2a050a036a7572") { bc.bytes!!.toHexString() }

        val key = ProtoBuf.readKey(bc::read)
        expect(LENGTH_DELIMITED) { key.wireType }
        expect(5u) { key.tag }

        expect(value) {
            def.readTransportBytes(
                ProtoBuf.getLength(LENGTH_DELIMITED, bc::read),
                bc::read
            )
        }
    }

    @Test
    fun convertDefinitionToProtoBufAndBack() {
        checkProtoBufConversion(this.def, EmbeddedValuesDefinition.Model, { DefinitionsContext() })
        checkProtoBufConversion(this.defMaxDefined, EmbeddedValuesDefinition.Model, { DefinitionsContext() })
    }

    @Test
    fun convertDefinitionToJSONAndBack() {
        checkJsonConversion(this.def, EmbeddedValuesDefinition.Model, { DefinitionsContext() })
        checkJsonConversion(this.defMaxDefined, EmbeddedValuesDefinition.Model, { DefinitionsContext() })
    }

    @Test
    fun convertDefinitionToYAMLAndBack() {
        checkYamlConversion(this.def, EmbeddedValuesDefinition.Model, { DefinitionsContext() })

        expect(
            """
            required: false
            final: true
            dataModel: MarykModel
            default:
              string: default

            """.trimIndent()
        ) {
            checkYamlConversion(this.defMaxDefined, EmbeddedValuesDefinition.Model, { DefinitionsContext() })
        }
    }

    @Test
    fun isCompatible() {
        assertTrue {
            EmbeddedValuesDefinition(
                dataModel = { MarykModel }
            ).compatibleWith(def)
        }

        assertFalse {
            EmbeddedValuesDefinition(
                dataModel = { TestMarykModel }
            ).compatibleWith(def)
        }
    }
}
