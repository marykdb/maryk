package maryk.generator.kotlin

import kotlinx.datetime.LocalDateTime
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.EnumDefinition
import maryk.core.properties.definitions.ListDefinition
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.definitions.SetDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.geoPoint
import maryk.core.properties.definitions.index.GeoHash
import maryk.core.properties.definitions.index.LegacyNormalize
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.map
import maryk.core.properties.definitions.incrementingMap
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.enum
import maryk.core.properties.definitions.reference
import maryk.core.properties.definitions.set
import maryk.core.properties.definitions.string
import maryk.core.properties.enum.IndexedEnumDefinition
import maryk.core.properties.enum.IndexedEnumImpl
import maryk.core.properties.types.numeric.Float32
import maryk.core.properties.types.numeric.Float64
import maryk.core.properties.types.numeric.SInt32
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.DefinitionsConversionContext
import maryk.core.yaml.MarykYamlModelReader
import maryk.generator.DecimalGeneratorModel
import maryk.test.models.CompleteMarykModel
import maryk.test.models.CaseInsensitivePerson
import maryk.test.models.MarykTypeEnum
import maryk.test.models.Measurement
import maryk.test.models.Option
import maryk.test.models.Person
import maryk.test.models.SimpleMarykModel
import maryk.test.models.SimpleMarykTypeEnum
import maryk.test.models.TestMarykModel
import maryk.test.models.ValueMarykObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private object NestedCollectionDefaults : RootDataModel<NestedCollectionDefaults>() {
    val optionList by list(
        index = 1u,
        valueDefinition = EnumDefinition(enum = Option),
        default = listOf(Option.V1)
    )
    val optionSet by set(
        index = 2u,
        valueDefinition = EnumDefinition(enum = Option),
        default = setOf(Option.V1)
    )
    val mapWithOptionList by map(
        index = 3u,
        keyDefinition = StringDefinition(),
        valueDefinition = ListDefinition(
            valueDefinition = EnumDefinition(enum = Option)
        ),
        default = mapOf(
            "filled" to listOf(Option.V1),
            "empty" to emptyList()
        )
    )
    val mapWithOptionSet by map(
        index = 4u,
        keyDefinition = StringDefinition(),
        valueDefinition = SetDefinition(
            valueDefinition = EnumDefinition(enum = Option)
        ),
        default = mapOf(
            "filled" to setOf(Option.V1),
            "empty" to emptySet()
        )
    )
}

private object `bad-model` : RootDataModel<`bad-model`>() {
    val `when` by string(index = 1u)
}

internal object `catch` : RootDataModel<`catch`>() {
    val `finally` by string(index = 1u)
    val `import` by string(index = 2u)
    val `by` by string(index = 3u)
    val `when` by string(index = 4u)
}

private object KeywordReference : RootDataModel<KeywordReference>() {
    val target by reference(index = 1u, dataModel = { `catch` })
}

internal sealed class `when`(index: UInt) : IndexedEnumImpl<`when`>(index) {
    object `finally` : `when`(1u)

    companion object : IndexedEnumDefinition<`when`>(
        `when`::class,
        values = { listOf(`finally`) },
    )
}

private object KeywordEnumModel : RootDataModel<KeywordEnumModel>() {
    val kind by enum(index = 1u, enum = `when`, default = `when`.`finally`)
}

private object IncMapOnly : RootDataModel<IncMapOnly>() {
    val values by incrementingMap(
        index = 1u,
        keyNumberDescriptor = UInt32,
        valueDefinition = StringDefinition()
    )
}

private object LegacyNormalizedModel : RootDataModel<LegacyNormalizedModel>(
    indexes = { listOf(LegacyNormalize(LegacyNormalizedModel.value.ref())) },
) {
    val value by string(index = 1u)
}

private object GeoHashIndexedModel : RootDataModel<GeoHashIndexedModel>(
    indexes = { listOf(GeoHash(GeoHashIndexedModel.location.ref(), 32u)) },
) {
    val location by geoPoint(index = 1u)
}

private object NonFiniteFloatingPointValues : RootDataModel<NonFiniteFloatingPointValues>() {
    val floatNaN by number(index = 1u, type = Float32, default = Float.NaN)
    val floatPositiveInfinity by number(index = 2u, type = Float32, minValue = Float.POSITIVE_INFINITY)
    val floatNegativeInfinity by number(index = 3u, type = Float32, maxValue = Float.NEGATIVE_INFINITY)
    val doubleNaN by number(index = 4u, type = Float64, default = Double.NaN)
    val doublePositiveInfinity by number(index = 5u, type = Float64, minValue = Double.POSITIVE_INFINITY)
    val doubleNegativeInfinity by number(index = 6u, type = Float64, maxValue = Double.NEGATIVE_INFINITY)
    val floatPayload by number(index = 7u, type = Float32, default = Float.fromBits(0x7fc00019))
    val doublePayload by number(index = 8u, type = Float64, default = Double.fromBits(0x7ff8000000000019L))
}

private object SharedInlineEnum : RootDataModel<SharedInlineEnum>() {
    val first by enum(index = 1u, enum = Option)
    val second by enum(index = 2u, enum = Option)
}

private val generatedKotlinForNestedCollectionDefaults = """
package maryk.test.models

import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.EnumDefinition
import maryk.core.properties.definitions.ListDefinition
import maryk.core.properties.definitions.SetDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.map
import maryk.core.properties.definitions.set
import maryk.core.properties.enum.IndexedEnumDefinition
import maryk.core.properties.enum.IndexedEnumImpl

sealed class Option(
    index: UInt,
    alternativeNames: Set<String>? = null
) : IndexedEnumImpl<Option>(index, alternativeNames) {
    object V1: Option(1u)
    object V2: Option(2u, setOf("VERSION2"))
    object V3: Option(3u, setOf("VERSION3"))

    class UnknownOption(index: UInt, override val name: String): Option(index)

    companion object : IndexedEnumDefinition<Option>(
        Option::class,
        values = { listOf(V1, V2, V3) },
        reservedIndices = listOf(4u),
        reservedNames = listOf("V4"),
        unknownCreator = ::UnknownOption
    )
}

object NestedCollectionDefaults : RootDataModel<NestedCollectionDefaults>() {
    val optionList by list(
        index = 1u,
        valueDefinition = EnumDefinition(
            enum = Option
        ),
        default = listOf(Option.V1)
    )
    val optionSet by set(
        index = 2u,
        valueDefinition = EnumDefinition(
            enum = Option
        ),
        default = setOf(Option.V1)
    )
    val mapWithOptionList by map(
        index = 3u,
        keyDefinition = StringDefinition(),
        valueDefinition = ListDefinition(
            valueDefinition = EnumDefinition(
                enum = Option
            )
        ),
        default = mapOf("filled" to listOf(Option.V1), "empty" to listOf())
    )
    val mapWithOptionSet by map(
        index = 4u,
        keyDefinition = StringDefinition(),
        valueDefinition = SetDefinition(
            valueDefinition = EnumDefinition(
                enum = Option
            )
        ),
        default = mapOf("filled" to setOf(Option.V1), "empty" to setOf())
    )
}
""".trimIndent()

val generatedKotlinForSimpleDataModel = """
package maryk.test.models

import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.string

object SimpleMarykModel : RootDataModel<SimpleMarykModel>() {
    val value by string(
        index = 1u,
        default = "haha",
        regEx = "ha.*"
    )
}
""".trimIndent()

val generatedKotlinForCompleteDataModel = """
package maryk.test.models

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.DateDefinition
import maryk.core.properties.definitions.EmbeddedValuesDefinition
import maryk.core.properties.definitions.EnumDefinition
import maryk.core.properties.definitions.ListDefinition
import maryk.core.properties.definitions.MapDefinition
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.definitions.SetDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.boolean
import maryk.core.properties.definitions.date
import maryk.core.properties.definitions.dateTime
import maryk.core.properties.definitions.embed
import maryk.core.properties.definitions.enum
import maryk.core.properties.definitions.fixedBytes
import maryk.core.properties.definitions.flexBytes
import maryk.core.properties.definitions.geoPoint
import maryk.core.properties.definitions.incrementingMap
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.definitions.index.Reversed
import maryk.core.properties.definitions.index.UUIDv4Key
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.map
import maryk.core.properties.definitions.multiType
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.reference
import maryk.core.properties.definitions.set
import maryk.core.properties.definitions.string
import maryk.core.properties.definitions.time
import maryk.core.properties.definitions.valueObject
import maryk.core.properties.enum.IndexedEnumDefinition
import maryk.core.properties.enum.IndexedEnumImpl
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.GeoPoint
import maryk.core.properties.types.Key
import maryk.core.properties.types.TimePrecision
import maryk.core.properties.types.TypedValue
import maryk.core.properties.types.Version
import maryk.core.properties.types.invoke
import maryk.core.properties.types.numeric.SInt32
import maryk.core.properties.types.numeric.UInt32
import maryk.core.values.Values

sealed class MarykEnumEmbedded(
    index: UInt,
    alternativeNames: Set<String>? = null
) : IndexedEnumImpl<MarykEnumEmbedded>(index, alternativeNames) {
    object E1: MarykEnumEmbedded(1u)
    object E2: MarykEnumEmbedded(2u)
    object E3: MarykEnumEmbedded(3u)

    class UnknownMarykEnumEmbedded(index: UInt, override val name: String): MarykEnumEmbedded(index)

    companion object : IndexedEnumDefinition<MarykEnumEmbedded>(
        MarykEnumEmbedded::class,
        values = { listOf(E1, E2, E3) },
        unknownCreator = ::UnknownMarykEnumEmbedded
    )
}

object CompleteMarykModel : RootDataModel<CompleteMarykModel>(
    version = Version(2, 1),
    keyDefinition = {
        CompleteMarykModel.run {
            Multiple(
                UUIDv4Key,
                multiForKey.typeRef(),
                booleanForKey.ref(),
                Reversed(dateForKey.ref())
            )
        }
    },
    indexes = {
        CompleteMarykModel.run {
            listOf(
                number.ref(),
                Reversed(dateTime.ref()),
                Multiple(
                    booleanForKey.ref(),
                    multiForKey.typeRef()
                ),
                SimpleMarykModel.value.ref(subModel.ref())
            )
        }
    },
    reservedIndices = listOf(99u),
    reservedNames = listOf("reserved")
) {
    val string by string(
        index = 1u,
        alternativeNames = setOf("str", "stringValue"),
        required = false,
        unique = true,
        minValue = "a",
        maxValue = "zzzz",
        default = "haha",
        minSize = 1u,
        maxSize = 10u,
        regEx = "ha.*"
    )
    val number by number(
        index = 2u,
        unique = true,
        type = UInt32,
        minValue = 12u,
        maxValue = 34u,
        default = 33u
    )
    val boolean by boolean(
        index = 3u,
        required = false,
        final = true,
        default = true
    )
    val enum by enum(
        index = 4u,
        required = false,
        final = true,
        unique = true,
        enum = Option,
        minValue = Option.UnknownOption(0u, "V0"),
        maxValue = Option.V3,
        default = Option.V1
    )
    val date by date(
        index = 5u,
        required = false,
        final = true,
        unique = true,
        minValue = LocalDate(1981, 12, 5),
        maxValue = LocalDate(2200, 12, 31),
        default = LocalDate(2018, 5, 2)
    )
    val dateTime by dateTime(
        index = 6u,
        required = false,
        final = true,
        unique = true,
        precision = TimePrecision.MILLIS,
        minValue = LocalDateTime(1981, 12, 5, 11, 0),
        maxValue = LocalDateTime(2200, 12, 31, 23, 59, 59),
        default = LocalDateTime(2018, 5, 2, 10, 11, 12)
    )
    val time by time(
        index = 7u,
        required = false,
        final = true,
        unique = true,
        precision = TimePrecision.MILLIS,
        minValue = LocalTime(0, 0),
        maxValue = LocalTime(23, 59, 59),
        default = LocalTime(10, 11, 12)
    )
    val fixedBytes by fixedBytes(
        index = 8u,
        required = false,
        final = true,
        unique = true,
        minValue = Bytes("AAAAAAA"),
        maxValue = Bytes("f39_f38"),
        default = Bytes("AAECAwQ"),
        byteSize = 5
    )
    val flexBytes by flexBytes(
        index = 9u,
        required = false,
        final = true,
        unique = true,
        minValue = Bytes("AA"),
        maxValue = Bytes("f39_f39_fw"),
        default = Bytes("AAECAw"),
        minSize = 1u,
        maxSize = 7u
    )
    val reference by reference(
        index = 10u,
        required = false,
        final = true,
        unique = true,
        minValue = Key("AA"),
        maxValue = Key("f39_f39_fw"),
        default = Key("AAECAQAAECAQAAECAQAAEA"),
        dataModel = { SimpleMarykModel }
    )
    val subModel by embed(
        index = 11u,
        required = false,
        final = true,
        dataModel = { SimpleMarykModel },
        default = SimpleMarykModel.create(setDefaults = false) {
            value with "haha"
        }
    )
    val valueModel by valueObject(
        index = 12u,
        required = false,
        final = true,
        dataModel = ValueMarykObject,
        minValue = ValueMarykObject(
            int = 0,
            date = LocalDate(100, 1, 1)
        ),
        maxValue = ValueMarykObject(
            int = 999,
            date = LocalDate(9999, 12, 31)
        ),
        default = ValueMarykObject(
            int = 10,
            date = LocalDate(2010, 10, 10)
        )
    )
    val list by list(
        index = 13u,
        required = false,
        final = true,
        minSize = 1u,
        maxSize = 5u,
        valueDefinition = StringDefinition(
            regEx = "ha.*"
        ),
        default = listOf("ha1", "ha2", "ha3")
    )
    val set by set(
        index = 14u,
        required = false,
        final = true,
        minSize = 1u,
        maxSize = 5u,
        valueDefinition = NumberDefinition(
            type = SInt32
        ),
        default = setOf(1, 2, 3)
    )
    val map by map(
        index = 15u,
        required = false,
        final = true,
        minSize = 1u,
        maxSize = 5u,
        keyDefinition = DateDefinition(),
        valueDefinition = NumberDefinition(
            type = SInt32
        ),
        default = mapOf(LocalDate(2010, 11, 12) to 1, LocalDate(2011, 12, 13) to 1)
    )
    val multi by multiType(
        index = 16u,
        required = false,
        final = true,
        typeEnum = MarykTypeEnum,
        default = MarykTypeEnum.T1("a value")
    )
    val booleanForKey by boolean(
        index = 17u,
        final = true
    )
    val dateForKey by date(
        index = 18u,
        final = true
    )
    val multiForKey by multiType(
        index = 19u,
        final = true,
        typeEnum = SimpleMarykTypeEnum
    )
    val enumEmbedded by enum(
        index = 20u,
        enum = MarykEnumEmbedded,
        minValue = MarykEnumEmbedded.E1
    )
    val mapWithEnum by map(
        index = 21u,
        required = false,
        final = true,
        minSize = 1u,
        maxSize = 5u,
        keyDefinition = EnumDefinition(
            enum = MarykEnumEmbedded
        ),
        valueDefinition = StringDefinition(),
        default = mapOf<MarykEnumEmbedded, String>(MarykEnumEmbedded.E1 to "value")
    )
    val mapWithList by map(
        index = 22u,
        required = false,
        keyDefinition = StringDefinition(),
        valueDefinition = ListDefinition(
            valueDefinition = StringDefinition()
        ),
        default = mapOf("a" to listOf("b", "c"))
    )
    val mapWithSet by map(
        index = 23u,
        required = false,
        keyDefinition = StringDefinition(),
        valueDefinition = SetDefinition(
            valueDefinition = StringDefinition()
        ),
        default = mapOf("a" to setOf("b", "c"))
    )
    val mapWithMap by map(
        index = 24u,
        required = false,
        keyDefinition = StringDefinition(),
        valueDefinition = MapDefinition(
            keyDefinition = StringDefinition(),
            valueDefinition = StringDefinition()
        ),
        default = mapOf("a" to mapOf("b" to "c"))
    )
    val incMap by incrementingMap(
        index = 25u,
        required = false,
        keyNumberDescriptor = UInt32,
        valueDefinition = EmbeddedValuesDefinition(
            dataModel = { EmbeddedMarykModel }
        )
    )
    val location by geoPoint(
        index = 26u,
        required = false,
        final = true,
        default = GeoPoint(52.0906448, 5.1212607)
    )
}
""".trimIndent()

class GenerateKotlinForRootDataModelTest {
    @Test
    fun escapesTheKotlinTypeofKeyword() {
        assertEquals("`typeof`", "typeof".kotlinIdentifier())
    }

    @Test
    fun rejectsAnEmptyKotlinIdentifier() {
        assertFailsWith<IllegalArgumentException> {
            "".kotlinIdentifier()
        }
    }

    @Test
    fun rejectsCharactersForbiddenInEscapedJvmKotlinIdentifiers() {
        for (forbiddenCharacter in listOf('.', ';', '[', ']', '/', '<', '>', ':', '\\')) {
            assertFailsWith<IllegalArgumentException> {
                "invalid${forbiddenCharacter}name".kotlinIdentifier()
            }
        }
    }

    @Test
    fun rendersEveryReservedIndexAsUInt() {
        val model = parsedRootModel(
            """
            name: MultipleReservations
            reservedIndices: [2, 3]
            ? 1: value
            : !String
            """.trimIndent(),
        )

        val output = buildString { model.generateKotlin("maryk.test.models", writer = ::append) }

        assertTrue(output.contains("reservedIndices = listOf(2u, 3u)"))
    }

    @Test
    fun rejectsPropertiesCollidingWithKotlinFrameworkMembers() {
        for ((property, member) in listOf("meta" to "Meta", "serializer" to "Serializer")) {
            val model = parsedRootModel(
                """
                name: FrameworkCollision
                ? 1: $property
                : !String
                """.trimIndent(),
            )

            val exception = assertFailsWith<IllegalArgumentException> {
                model.generateKotlin("maryk.test.models") {}
            }

            assertEquals(
                "Kotlin property $property in model FrameworkCollision generates JVM getter get$member " +
                    "which collides with framework member $member",
                exception.message,
            )
        }
    }

    @Test
    fun rejectsModelNamesShadowingTheGeneratedFrameworkBase() {
        val model = parsedRootModel(
            """
            name: RootDataModel
            ? 1: value
            : !String
            """.trimIndent(),
        )

        val exception = assertFailsWith<IllegalArgumentException> {
            model.generateKotlin("maryk.test.models") {}
        }

        assertEquals(
            "Kotlin model name RootDataModel shadows generated framework type RootDataModel",
            exception.message,
        )
    }

    @Test
    fun rendersContextualKeywordsAndHyphenatedNamesInDeclarationsAndReferences() {
        val output = buildString {
            `catch`.generateKotlin("maryk.test.models") { append(it) }
        }

        assertEquals("`catch`", "catch".kotlinIdentifier())
        assertEquals("`finally`", "finally".kotlinIdentifier())
        assertEquals("`import`", "import".kotlinIdentifier())
        assertEquals("`by`", "by".kotlinIdentifier())
        assertEquals("`when`", "when".kotlinIdentifier())
        assertEquals("`bad-model`", "bad-model".kotlinIdentifier())
        assertTrue(output.contains("object `catch` : RootDataModel<`catch`>"))
        assertTrue(output.contains("val `finally` by string("))
        assertTrue(output.contains("val `import` by string("))
        assertTrue(output.contains("val `by` by string("))

        val referenceOutput = buildString {
            KeywordReference.generateKotlin("maryk.test.models") { append(it) }
        }
        assertTrue(referenceOutput.contains("dataModel = { `catch` }"))

        val enumOutput = buildString {
            KeywordEnumModel.generateKotlin("maryk.test.models") { append(it) }
        }
        assertTrue(enumOutput.contains("enum = `when`"))
        assertTrue(enumOutput.contains("default = `when`.`finally`"))
    }

    @Test
    fun escapesInvalidModelAndPropertyIdentifiers() {
        val output = buildString {
            `bad-model`.generateKotlin("maryk.test.models") { append(it) }
        }

        assertTrue(output.contains("object `bad-model` : RootDataModel<`bad-model`>"))
        assertTrue(output.contains("val `when` by string("))
    }

    @Test
    fun generateKotlinForDecimalProperty() {
        val output = buildString {
            DecimalGeneratorModel.generateKotlin("maryk.test.models") {
                append(it)
            }
        }

        assertTrue(output.contains("import maryk.core.properties.definitions.decimal"))
        assertTrue(output.contains("import maryk.core.properties.types.Decimal"))
        assertTrue(output.contains("val amount by decimal("))
        assertTrue(output.contains("scale = 2u"))
        assertTrue(output.contains("byteSize = 2"))
        assertTrue(output.contains("default = Decimal.parse(\"12.30\")"))
    }

    @Test
    fun generateKotlinForSimpleModel() {
        val output = buildString {
            SimpleMarykModel.generateKotlin("maryk.test.models") {
                append(it)
            }
        }

        assertEquals(generatedKotlinForSimpleDataModel, output)
    }

    @Test
    fun generateKotlinForNestedCollectionDefaults() {
        val output = buildString {
            NestedCollectionDefaults.generateKotlin("maryk.test.models") {
                append(it)
            }
        }

        assertEquals(generatedKotlinForNestedCollectionDefaults, output)
    }

    @Test
    fun generatesSharedInlineEnumOnce() {
        val output = buildString {
            SharedInlineEnum.generateKotlin("maryk.test.models") { append(it) }
        }

        assertEquals(1, Regex("sealed class Option").findAll(output).count())
    }

    @Test
    fun importsNumericDescriptorForIncrementingMap() {
        val output = buildString {
            IncMapOnly.generateKotlin("maryk.test.models") { append(it) }
        }

        assertTrue(output.contains("import maryk.core.properties.types.numeric.UInt32"))
    }

    @Test
    fun escapeGeneratedStringValues() {
        val value = "quote \" slash \\ newline \n dollar ${'$'}"

        assertEquals(
            "\"quote \\\" slash \\\\ newline \\n dollar \\$\"",
            generateKotlinValue(SimpleMarykModel.value.definition, value, {})
        )
    }

    @Test
    fun escapesAllControlCharactersInGeneratedStringValues() {
        val controls = buildString {
            for (code in 0..0x1f) append(code.toChar())
            for (code in 0x7f..0x9f) append(code.toChar())
        }

        val generated = generateKotlinValue(SimpleMarykModel.value.definition, controls, {})

        assertTrue(generated.none { it.isISOControl() })
        assertTrue(generated.contains("\\u0000"))
        assertTrue(generated.contains("\\u009f"))
        assertTrue(generated.contains("\\b"))
    }

    @Test
    fun generateDateTimeWithNanoseconds() {
        assertEquals(
            "LocalDateTime(2020, 1, 2, 3, 4, 5, 6)",
            generateKotlinValue(
                CompleteMarykModel.dateTime.definition,
                LocalDateTime(2020, 1, 2, 3, 4, 5, 6),
                {}
            )
        )
    }

    @Test
    fun generateULongDefaultsWithoutSignedConversion() {
        assertEquals(
            "18446744073709551615uL",
            generateKotlinValue(SimpleMarykModel.value.definition, ULong.MAX_VALUE, {})
        )
    }

    @Test
    fun generateFloatDefaultsWithFloatSuffix() {
        assertEquals(
            "1.5f",
            generateKotlinValue(SimpleMarykModel.value.definition, 1.5f, {})
        )
    }

    @Test
    fun generateNonFiniteFloatingPointValuesAsKotlinConstants() {
        val output = buildString {
            NonFiniteFloatingPointValues.generateKotlin("maryk.test.models") { append(it) }
        }

        assertTrue(output.contains("Float.NaN"))
        assertTrue(output.contains("Float.POSITIVE_INFINITY"))
        assertTrue(output.contains("Float.NEGATIVE_INFINITY"))
        assertTrue(output.contains("Double.NaN"))
        assertTrue(output.contains("Double.POSITIVE_INFINITY"))
        assertTrue(output.contains("Double.NEGATIVE_INFINITY"))
        // JS engines can canonicalize a NaN before it reaches the generator.
        // Check the bits that the model actually supplies to code generation.
        val floatBits = assertNotNull(NonFiniteFloatingPointValues.floatPayload.definition.default).toRawBits()
        val doubleBits = assertNotNull(NonFiniteFloatingPointValues.doublePayload.definition.default).toRawBits()
        val floatLiteral = if (floatBits == Float.NaN.toRawBits()) "Float.NaN" else "Float.fromBits($floatBits)"
        val doubleLiteral = if (doubleBits == Double.NaN.toRawBits()) "Double.NaN" else "Double.fromBits(${doubleBits}L)"
        fun defaultFor(property: String) = output
            .substringAfter("val $property by number(", missingDelimiterValue = "")
            .substringBefore("\n    )")
            .lineSequence()
            .map(String::trim)
            .first { it.startsWith("default = ") }
            .removePrefix("default = ")
            .removeSuffix(",")
        assertEquals(floatLiteral, defaultFor("floatPayload"))
        assertEquals(doubleLiteral, defaultFor("doublePayload"))
    }

    @Test
    fun generateNumberDefaultsFromTheirDescriptors() {
        assertEquals(
            "5",
            generateKotlinNumberValue(NumberDefinition(type = SInt32), 5)
        )
        assertEquals(
            "1.5f",
            generateKotlinNumberValue(NumberDefinition(type = Float32), 1.5f)
        )
        assertEquals(
            "5u",
            generateKotlinNumberValue(NumberDefinition(type = UInt32), 5u)
        )
        assertEquals(
            "5",
            generateKotlinNumberValue(ValueMarykObject.int.definition, 5)
        )
    }

    @Test
    fun generateKotlinForCompleteModel() {
        val generationContext = GenerationContext(
            enums = mutableListOf(MarykTypeEnum, Option, SimpleMarykTypeEnum)
        )
        val output = buildString {
            CompleteMarykModel.generateKotlin("maryk.test.models", generationContext) {
                append(it)
            }
        }

        assertEquals(generatedKotlinForCompleteDataModel, output)
    }

    @Test
    fun generateKotlinForSingleIndexMetadataUsesDeferredLambda() {
        val output = buildString {
            Person.generateKotlin("maryk.test.models") {
                append(it)
            }
        }

        assertTrue(
            output.contains(
                """object Person : RootDataModel<Person>(
    indexes = {
        Person.run {
            listOf("""
            )
        )
        assertTrue(!output.contains(",,"))
    }

    @Test
    fun generateKotlinForSimpleTypedValueReferenceIndex() {
        val output = buildString {
            Measurement.generateKotlin("maryk.test.models") {
                append(it)
            }
        }

        assertTrue(output.contains("Measurement.ref { measurement simpleAtType MeasurementType.Number }"))
        assertTrue(output.contains("keyDefinition = {\n        Measurement.run {"))
        assertTrue(output.contains("indexes = {\n        Measurement.run {"))
        assertTrue(!output.contains(",,"))
    }

    @Test
    fun generatesSupportedComplexIndexParts() {
        val output = buildString {
            CaseInsensitivePerson.generateKotlin("maryk.test.models") { append(it) }
        }

        assertTrue(output.contains("Normalize(surname.ref())"))
        assertTrue(output.contains("AnyOf(\n"))
        assertTrue(output.contains("Split("))
        assertTrue(output.contains("SplitOn.WordBoundary"))
    }

    @Test
    fun preservesMinimumKeyScanByteRange() {
        val output = buildString {
            TestMarykModel.generateKotlin("maryk.test.models") { append(it) }
        }

        assertTrue(output.contains("minimumKeyScanByteRange = 0u"))
    }

    @Test
    fun generatesLegacyNormalizeIndexPart() {
        val output = buildString {
            LegacyNormalizedModel.generateKotlin("maryk.test.models") { append(it) }
        }

        assertTrue(output.contains("LegacyNormalize(value.ref())"))
    }

    @Test
    fun generatesGeoHashIndexPart() {
        val output = buildString {
            GeoHashIndexedModel.generateKotlin("maryk.test.models") { append(it) }
        }

        assertTrue(output.contains("GeoHash(location.ref(), 32u)"))
    }
}

private fun parsedRootModel(yaml: String): RootDataModel<*> =
    RootDataModel.Model.Serializer.readJson(
        MarykYamlModelReader(yaml),
        DefinitionsConversionContext(),
    ).toDataObject()
