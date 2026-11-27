package maryk.core.properties.definitions

import maryk.checkJsonConversion
import maryk.checkProtoBufConversion
import maryk.checkYamlConversion
import maryk.core.properties.exceptions.InvalidValueException
import maryk.core.properties.exceptions.NotEnoughItemsException
import maryk.core.properties.exceptions.OutOfRangeException
import maryk.core.properties.exceptions.TooManyItemsException
import maryk.core.properties.exceptions.ValidationUmbrellaException
import maryk.core.properties.types.numeric.SInt32
import maryk.core.properties.types.numeric.UInt32
import maryk.core.protobuf.ProtoBuf
import maryk.core.protobuf.WireType.LENGTH_DELIMITED
import maryk.core.protobuf.WriteCache
import maryk.core.query.DefinitionsContext
import maryk.core.query.RequestContext
import maryk.core.yaml.MarykYamlReader
import maryk.json.JsonReader
import maryk.json.JsonWriter
import maryk.lib.exceptions.ParseException
import maryk.test.ByteCollector
import maryk.yaml.YamlWriter
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.expect

internal class MapDefinitionTest {
    private val intDef = NumberDefinition(
        type = SInt32,
        maxValue = 1000
    )

    private val stringDef = StringDefinition(
        regEx = "#.*"
    )

    private val def = MapDefinition(
        minSize = 2u,
        maxSize = 4u,
        keyDefinition = intDef,
        valueDefinition = stringDef
    )

    private val defMaxDefined = MapDefinition(
        final = true,
        required = false,
        minSize = 2u,
        maxSize = 4u,
        keyDefinition = intDef,
        valueDefinition = stringDef,
        default = mapOf(
            4 to "four",
            5 to "five"
        )
    )

    private val value = mapOf(
        12 to "#twelve",
        30 to "#thirty",
        100 to "#hundred",
        1000 to "#thousand"
    )

    @Test
    fun validateMapSize() {
        def.validateWithRef(
            newValue = mapOf(
                12 to "#twelve",
                30 to "#thirty"
            )
        )
        def.validateWithRef(
            newValue = mapOf(
                12 to "#twelve",
                30 to "#thirty",
                100 to "#hundred",
                1000 to "#thousand"
            )
        )

        assertFailsWith<NotEnoughItemsException> {
            def.validateWithRef(
                newValue = mapOf(
                    1 to "#one"
                )
            )
        }

        assertFailsWith<TooManyItemsException> {
            def.validateWithRef(
                newValue = mapOf(
                    12 to "#twelve",
                    30 to "#thirty",
                    100 to "#hundred",
                    1000 to "#thousand",
                    0 to "#zero"
                )
            )
        }
    }

    @Test
    fun validateMapContent() {
        val e = assertFailsWith<ValidationUmbrellaException> {
            def.validateWithRef(
                newValue = mapOf(
                    12 to "#twelve",
                    30 to "WRONG",
                    1001 to "#thousandone",
                    3000 to "#threethousand"
                )
            )
        }
        expect(3) { e.exceptions.size }

        assertIs<InvalidValueException>(e.exceptions[0]).apply {
            expect("@30") { this.reference!!.completeName }
        }

        assertIs<OutOfRangeException>(e.exceptions[1]).apply {
            expect("#1001") { this.reference!!.completeName }
        }

        assertIs<OutOfRangeException>(e.exceptions[2]).apply {
            expect("#3000") { this.reference!!.completeName }
        }
    }

    @Test
    fun convertValuesToTransportBytesAndBack() {
        val bc = ByteCollector()
        val cache = WriteCache()

        bc.reserve(
            def.calculateTransportByteLengthWithKey(4, value, cache)
        )
        def.writeTransportBytesWithKey(4, value, cache, bc::write)

        expect("220b08181207237477656c7665220b083c120723746869727479220d08c80112082368756e64726564220e08d00f12092374686f7573616e64") { bc.bytes!!.toHexString() }

        fun readKey() {
            val key = ProtoBuf.readKey(bc::read)
            expect(LENGTH_DELIMITED) { key.wireType }
            expect(4u) { key.tag }
        }

        fun readValue(map: Map<Int, String>) {
            val length = ProtoBuf.getLength(LENGTH_DELIMITED, bc::read)
            def.readTransportBytes(length, bc::read, null, map)
        }

        val mutableMap = mutableMapOf<Int, String>()

        for (it in this.value) {
            readKey()
            readValue(mutableMap)
            expect(it.value) { mutableMap[it.key] }
        }
    }

    @Test
    fun strictDecodersRejectDuplicateMapKeys() {
        val context = RequestContext(DefinitionsContext()).also {
            it.requireKnownJsonFields = true
            it.rejectUnknownProtoBufFields = true
        }
        val json = JsonReader("{\"12\":\"#first\",\"12\":\"#second\"}")
        json.nextToken()
        assertFailsWith<ParseException> { def.readJson(json, context) }

        val existing = mutableMapOf(12 to "#first")
        val entry = byteArrayOf(0x08, 0x18, 0x12, 0x01, '#'.code.toByte())
        var offset = 0
        assertFailsWith<ParseException> { def.readTransportBytes(entry.size, { entry[offset++] }, context, existing) }
        assertEquals(mapOf(12 to "#first"), existing)
    }

    @Test
    fun strictMapDecoderRejectsARepeatedScalarValueBeforePublishingTheEntry() {
        val context = RequestContext(DefinitionsContext()).also { it.rejectUnknownProtoBufFields = true }
        val entry = byteArrayOf(0x08, 0x18, 0x12, 0x01, 0x61, 0x12, 0x01, 0x62)
        val existing = mutableMapOf(1 to "#first")
        var offset = 0
        assertFailsWith<ParseException> {
            def.readTransportBytes(entry.size, { entry[offset++] }, context, existing)
        }
        assertEquals(mapOf(1 to "#first"), existing)
        offset = 0
        assertEquals(mapOf(12 to "b"), def.readTransportBytes(entry.size, { entry[offset++] }, null, null))
    }

    @Test
    fun strictProtoBufRejectsDuplicateScalarRecordFields() {
        val model = SimpleMarykModel
        val strict = RequestContext(DefinitionsContext(), model).also { it.rejectUnknownProtoBufFields = true }
        val bytes = byteArrayOf(0x0a, 0x02, 0x68, 0x61, 0x0a, 0x02, 0x68, 0x62)
        var offset = 0
        assertFailsWith<ParseException> { model.Serializer.readProtoBuf(bytes.size, { bytes[offset++] }, strict) }
        offset = 0
        val permissive = model.Serializer.readProtoBuf(bytes.size, { bytes[offset++] }, null)
        assertEquals("hb", permissive { value })
    }

    @Test
    fun rejectsMalformedTransportLength() {
        assertFailsWith<ParseException> {
            def.readTransportBytes(0, { 0 }, null, null)
        }

        val bytes = byteArrayOf(
            0x08, 0x18, // key = 12
            0x12, 0x07  // value length claims 7 bytes, but entry ends
        )
        var index = 0

        assertFailsWith<ParseException> {
            def.readTransportBytes(bytes.size, { bytes[index++] }, null, null)
        }
    }

    @Test
    fun skipsUnknownFieldsInProtoBufMapEntries() {
        val bytes = byteArrayOf(
            0x18, 0x64, // unknown tag 3, varInt 100
            0x08, 0x18, // key tag 1 = 12
            0x12, 0x07, '#'.code.toByte(), 't'.code.toByte(), 'w'.code.toByte(), 'e'.code.toByte(), 'l'.code.toByte(), 'v'.code.toByte(), 'e'.code.toByte()
        )
        var index = 0

        assertEquals(
            mapOf(12 to "#twelve"),
            def.readTransportBytes(bytes.size, { bytes[index++] }, null, null)
        )
    }

    @Test
    fun rejectsMapKeyWithWrongProtoBufWireType() {
        val bytes = byteArrayOf(
            0x0a, 0x01, 0x18, // key tag 1 with length-delimited instead of varInt
            0x12, 0x07, '#'.code.toByte(), 't'.code.toByte(), 'w'.code.toByte(), 'e'.code.toByte(), 'l'.code.toByte(), 'v'.code.toByte(), 'e'.code.toByte()
        )
        var index = 0

        assertFailsWith<ParseException> {
            def.readTransportBytes(bytes.size, { bytes[index++] }, null, null)
        }
    }

    @Test
    fun rejectsMapValueWithWrongProtoBufWireType() {
        val bytes = byteArrayOf(
            0x08, 0x18, // key tag 1 = 12
            0x10, 0x18 // value tag 2 with varInt instead of length-delimited
        )
        var index = 0

        assertFailsWith<ParseException> {
            def.readTransportBytes(bytes.size, { bytes[index++] }, null, null)
        }
    }

    @Test
    fun skipsUnknownFixedAndLengthDelimitedFieldsInProtoBufMapEntries() {
        val bytes = byteArrayOf(
            0x25, 1, 2, 3, 4, // unknown tag 4, fixed 32-bit
            0x2a, 2, 5, 6, // unknown tag 5, length-delimited
            0x08, 0x18, // key tag 1 = 12
            0x12, 0x07, '#'.code.toByte(), 't'.code.toByte(), 'w'.code.toByte(), 'e'.code.toByte(), 'l'.code.toByte(), 'v'.code.toByte(), 'e'.code.toByte()
        )
        var index = 0

        assertEquals(
            mapOf(12 to "#twelve"),
            def.readTransportBytes(bytes.size, { bytes[index++] }, null, null)
        )
    }

    @Test
    fun rejectsUnknownProtoBufGroupWithMismatchedEndTag() {
        val bytes = byteArrayOf(
            0x1b, // unknown tag 3, start group
            0x08, 0x01, // nested tag 1, varInt 1
            0x24, // tag 4, mismatched end group
            0x08, 0x18, // key tag 1 = 12
            0x12, 0x07, '#'.code.toByte(), 't'.code.toByte(), 'w'.code.toByte(), 'e'.code.toByte(), 'l'.code.toByte(), 'v'.code.toByte(), 'e'.code.toByte()
        )
        var index = 0

        assertFailsWith<ParseException> {
            def.readTransportBytes(bytes.size, { bytes[index++] }, null, null)
        }
    }

    @Test
    fun rejectsUnknownProtoBufEndGroup() {
        val bytes = byteArrayOf(
            0x1c, // unknown tag 3, end group
            0x08, 0x18, // key tag 1 = 12
            0x12, 0x07, '#'.code.toByte(), 't'.code.toByte(), 'w'.code.toByte(), 'e'.code.toByte(), 'l'.code.toByte(), 'v'.code.toByte(), 'e'.code.toByte()
        )
        var index = 0

        assertFailsWith<ParseException> {
            def.readTransportBytes(bytes.size, { bytes[index++] }, null, null)
        }
    }

    @Test
    fun yamlRetainsStringKeyTypesWithoutQuotingNumericMapKeys() {
        val strings = MapDefinition(keyDefinition = StringDefinition(), valueDefinition = StringDefinition())
        val keys = listOf("true", "TRUE", "yes", "null", "~", "1", "01", "0o7", "12:55", "2012-12-12")
        val entries = keys.associateWith { "value" }
        val yaml = buildString { strings.writeJsonValue(entries, YamlWriter(::append)) }
        for (key in keys) assertTrue("'$key': value" in yaml, yaml)
        val reader = MarykYamlReader(yaml)
        reader.nextToken()
        assertEquals(entries, strings.readJson(reader))

        val numericYaml = buildString { def.writeJsonValue(mapOf(12 to "value"), YamlWriter(::append)) }
        assertEquals("12: value\n", numericYaml)
    }

    @Test
    fun convertValuesToJSONStringAndBack() {
        var totalString = ""
        def.writeJsonValue(value, JsonWriter { totalString += it })

        assertEquals(
            """{"12":"#twelve","30":"#thirty","100":"#hundred","1000":"#thousand"}""",
            totalString
        )

        var index = 0
        val reader = JsonReader { totalString.getOrNull(index++) }
        reader.nextToken()
        val converted = def.readJson(reader)

        assertEquals(this.value, converted)
    }

    @Test
    fun convertDefinitionToProtoBufAndBack() {
        checkProtoBufConversion(this.def, MapDefinition.Model)
        checkProtoBufConversion(this.defMaxDefined, MapDefinition.Model)
    }

    @Test
    fun convertDefinitionToJSONAndBack() {
        checkJsonConversion(this.def, MapDefinition.Model)
        checkJsonConversion(this.defMaxDefined, MapDefinition.Model)
    }

    @Test
    fun convertDefinitionToYAMLAndBack() {
        checkYamlConversion(this.def, MapDefinition.Model)

        expect(
            """
            required: false
            final: true
            minSize: 2
            maxSize: 4
            keyDefinition: !Number
              required: true
              final: false
              unique: false
              type: SInt32
              maxValue: 1000
            valueDefinition: !String
              required: true
              final: false
              unique: false
              regEx: '#.*'
            default:
              4: four
              5: five

            """.trimIndent()
        ) {
            checkYamlConversion(this.defMaxDefined, MapDefinition.Model)
        }
    }

    @Test
    fun isCompatible() {
        assertTrue {
            MapDefinition(
                keyDefinition = StringDefinition(),
                valueDefinition = StringDefinition()
            ).compatibleWith(
                MapDefinition(
                    keyDefinition = StringDefinition(),
                    valueDefinition = StringDefinition(regEx = "[av]*")
                )
            )
        }

        assertFalse {
            MapDefinition(
                keyDefinition = NumberDefinition(type = UInt32),
                valueDefinition = StringDefinition()
            ).compatibleWith(
                MapDefinition(
                    keyDefinition = StringDefinition(),
                    valueDefinition = StringDefinition(regEx = "[av]*")
                )
            )
        }

        assertFalse {
            MapDefinition(
                keyDefinition = StringDefinition(),
                valueDefinition = NumberDefinition(type = UInt32)
            ).compatibleWith(
                MapDefinition(
                    keyDefinition = StringDefinition(),
                    valueDefinition = StringDefinition(regEx = "[av]*")
                )
            )
        }

        assertFalse {
            MapDefinition(
                keyDefinition = StringDefinition(),
                valueDefinition = StringDefinition(),
                maxSize = 4u
            ).compatibleWith(
                MapDefinition(
                    keyDefinition = StringDefinition(),
                    valueDefinition = StringDefinition(),
                    maxSize = 5u
                )
            )
        }
    }
}
