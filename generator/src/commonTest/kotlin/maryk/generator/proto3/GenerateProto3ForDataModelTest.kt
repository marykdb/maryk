package maryk.generator.proto3

import maryk.generator.kotlin.GenerationContext
import maryk.generator.DecimalGeneratorModel
import maryk.core.models.RootDataModel
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.embed
import maryk.core.properties.definitions.IsUsableInMultiType
import maryk.core.properties.definitions.multiType
import maryk.core.properties.definitions.string
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.enum.IndexedEnumImpl
import maryk.core.properties.enum.MultiTypeEnum
import maryk.core.properties.enum.MultiTypeEnumDefinition
import maryk.core.query.DefinitionsConversionContext
import maryk.core.yaml.MarykYamlModelReader
import maryk.test.models.CompleteMarykModel
import maryk.test.models.EmbeddedMarykModel
import maryk.test.models.MarykTypeEnum
import maryk.test.models.NumericMarykModel
import maryk.test.models.SimpleMarykModel
import maryk.test.models.TestMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

val generatedProto3ForSimpleMarykModel = """
message SimpleMarykModel {
  optional string value = 1;
}
""".trimIndent()

val generatedProto3ForEmbeddedMarykModel = """
message EmbeddedMarykModel {
  reserved 999;
  reserved "reserved";
  optional string value = 1;
  EmbeddedMarykModel model = 2;
  TestMarykModel marykModel = 3;
}
""".trimIndent()

val generatedProto3ForNumericMarykModel = """
message NumericMarykModel {
  optional sint32 sInt8 = 1;
  optional sint32 sInt16 = 2;
  optional sint32 sInt32 = 3;
  optional sint64 sInt64 = 4;
  optional uint64 uInt8 = 5;
  optional uint64 uInt16 = 6;
  optional uint64 uInt32 = 7;
  optional uint64 uInt64 = 8;
  optional float float32 = 9;
  optional double float64 = 10;
}
""".trimIndent()

val generatedProto3ForTestMarykModel = """
message TestMarykModel {
  reserved 99;
  reserved "reserved";
  enum Option {
    UNKNOWN_OPTION = 0;
    V1 = 1;
    V2 = 2;
    V3 = 3;
  }
  message MultiType {
    oneof multi {
      string s1 = 1;
      sint32 s2 = 2;
      EmbeddedMarykModel s3 = 3;
    }
  }
  optional string string = 1;
  optional sint32 int = 2;
  optional uint64 uint = 3;
  optional double double = 4;
  optional int64 dateTime = 5;
  optional bool bool = 6;
  optional Option enum = 7;
  repeated sint32 list = 8;
  optional bytes maryk_empty_32776 = 32776;
  repeated sint32 set = 9;
  optional bytes maryk_empty_32777 = 32777;
  map<uint32, string> map = 10;
  optional bytes maryk_empty_32778 = 32778;
  optional bytes valueObject = 11;
  EmbeddedMarykModel embeddedValues = 12;
  MultiType multi = 13;
  optional bytes reference = 14;
  repeated string listOfString = 15;
  optional bytes maryk_empty_32783 = 32783;
  optional bytes selfReference = 16;
  repeated string setOfString = 17;
  optional bytes maryk_empty_32785 = 32785;
  map<uint64, string> incMap = 18;
  optional bytes maryk_empty_32786 = 32786;
}
""".trimIndent()

val generatedProto3ForCompleteMarykModel = """
message CompleteMarykModel {
  reserved 99;
  reserved "reserved";
  enum Option {
    UNKNOWN_OPTION = 0;
    V1 = 1;
    V2 = 2;
    V3 = 3;
  }
  message T7Type {
    oneof T7 {
      string s1 = 1;
      sint32 s2 = 2;
      EmbeddedMarykModel s3 = 3;
    }
  }
  // Only one of the properties can be set. Is not a `oneof` because of a repeated type or map
  message MultiType {
    optional string t1 = 1;
    optional sint32 t2 = 2;
    EmbeddedMarykModel t3 = 3;
    repeated string t4 = 4;
    optional bytes maryk_empty_65540 = 65540;
    repeated string t5 = 5;
    optional bytes maryk_empty_65541 = 65541;
    map<uint64, string> t6 = 6;
    optional bytes maryk_empty_65542 = 65542;
    T7Type t7 = 7;
  }
  message MultiForKeyType {
    oneof multiForKey {
      string s1 = 1;
      sint32 s2 = 2;
      EmbeddedMarykModel s3 = 3;
    }
  }
  enum MarykEnumEmbedded {
    UNKNOWN_MARYKENUMEMBEDDED = 0;
    E1 = 1;
    E2 = 2;
    E3 = 3;
  }
  message MapWithEnumEntry {
    optional MarykEnumEmbedded key = 1;
    optional string value = 2;
  }
  message MapWithListEntry {
    optional string key = 1;
    repeated string value = 2;
    optional bytes maryk_empty_32770 = 32770;
  }
  message MapWithSetEntry {
    optional string key = 1;
    repeated string value = 2;
    optional bytes maryk_empty_32770 = 32770;
  }
  message MapWithMapEntry {
    optional string key = 1;
    map<string, string> value = 2;
    optional bytes maryk_empty_32770 = 32770;
  }
  optional string string = 1;
  optional uint64 number = 2;
  optional bool boolean = 3;
  optional Option enum = 4;
  optional sint32 date = 5;
  optional int64 dateTime = 6;
  optional uint32 time = 7;
  optional bytes fixedBytes = 8;
  optional bytes flexBytes = 9;
  optional bytes reference = 10;
  SimpleMarykModel subModel = 11;
  optional bytes valueModel = 12;
  repeated string list = 13;
  optional bytes maryk_empty_32781 = 32781;
  repeated sint32 set = 14;
  optional bytes maryk_empty_32782 = 32782;
  map<sint32, sint32> map = 15;
  optional bytes maryk_empty_32783 = 32783;
  MultiType multi = 16;
  optional bool booleanForKey = 17;
  optional sint32 dateForKey = 18;
  MultiForKeyType multiForKey = 19;
  optional MarykEnumEmbedded enumEmbedded = 20;
  repeated MapWithEnumEntry mapWithEnum = 21;
  optional bytes maryk_empty_32789 = 32789;
  repeated MapWithListEntry mapWithList = 22;
  optional bytes maryk_empty_32790 = 32790;
  repeated MapWithSetEntry mapWithSet = 23;
  optional bytes maryk_empty_32791 = 32791;
  repeated MapWithMapEntry mapWithMap = 24;
  optional bytes maryk_empty_32792 = 32792;
  map<uint64, EmbeddedMarykModel> incMap = 25;
  optional bytes maryk_empty_32793 = 32793;
  optional fixed64 location = 26;
}
""".trimIndent()

class GenerateProto3ForDataModelTest {
    @Test
    fun timePrecisionUsesACompatibleProtoIntegerWidth() {
        for ((precision, type) in listOf("SECONDS" to "uint32", "MILLIS" to "uint32", "NANOS" to "uint64")) {
            val model = RootDataModel.Model.Serializer.readJson(
                MarykYamlModelReader("name: TimeModel\n? 1: time\n: !Time\n  precision: $precision"),
                DefinitionsConversionContext(),
            ).toDataObject()
            val schema = buildString { model.generateProto3Schema(GenerationContext(), ::append) }
            assertEquals("message TimeModel {\n  optional $type time = 1;\n}", schema)
        }
    }

    @Test
    fun rejectsModelNamesThatAreInvalidProtoIdentifiers() {
        val exception = assertFailsWith<IllegalArgumentException> {
            buildString {
                `invalid-model`.generateProto3Schema(GenerationContext(), ::append)
            }
        }

        assertEquals("Proto3 identifier is invalid: invalid-model", exception.message)
    }

    @Test
    fun rejectsInvalidEmbeddedModelTypeNames() {
        val exception = assertFailsWith<IllegalArgumentException> {
            buildString {
                ModelWithInvalidEmbeddedType.generateProto3Schema(GenerationContext(), ::append)
            }
        }

        assertEquals("Proto3 identifier is invalid: invalid-embedded", exception.message)
    }

    @Test
    fun rejectsMultiTypeCaseIndexesOutsideTheProtoFieldNumberRange() {
        val exception = assertFailsWith<IllegalArgumentException> {
            buildString {
                ModelWithOutOfRangeMultiType.generateProto3Schema(GenerationContext(), ::append)
            }
        }

        assertEquals("Proto3 field number is invalid: 536870912", exception.message)
    }

    @Test
    fun escapesReservedNamesAsProtoStringLiterals() {
        val output = buildString {
            ReservedNamesEscapingModel.generateProto3Schema(GenerationContext(), ::append)
        }

        assertEquals(
            """
            message ReservedNamesEscapingModel {
              reserved "quote\" and newline\n";
              optional string value = 1;
            }
            """.trimIndent(),
            output,
        )
    }

    @Test
    fun rejectsInvalidOrdinaryPropertyFieldNumbers() {
        val exception = assertFailsWith<IllegalArgumentException> {
            536_870_912u.requireProto3FieldNumber()
        }

        assertEquals("Proto3 field number is invalid: 536870912", exception.message)
    }

    @Test
    fun rejectsReservedFieldNumbersOutsideTheProtoRange() {
        for ((indices, expected) in listOf(
            "[0]" to "Proto3 field number is invalid: 0",
            "[19000]" to "Proto3 field number is invalid: 19000",
            "[2, 2]" to "Proto3 model InvalidReservation contains duplicate reserved field number 2",
        )) {
            val model = rootModel(
                """
                name: InvalidReservation
                reservedIndices: $indices
                ? 1: value
                : !String
                """.trimIndent(),
            )

            val exception = assertFailsWith<IllegalArgumentException> {
                model.generateProto3Schema(GenerationContext()) {}
            }

            assertEquals(expected, exception.message)
        }
    }

    @Test
    fun rejectsDuplicateReservedFieldNames() {
        val model = rootModel(
            """
            name: DuplicateReservedName
            reservedNames: [removed, removed]
            ? 1: value
            : !String
            """.trimIndent(),
        )

        val exception = assertFailsWith<IllegalArgumentException> {
            model.generateProto3Schema(GenerationContext()) {}
        }

        assertEquals(
            "Proto3 model DuplicateReservedName contains duplicate reserved field name removed",
            exception.message,
        )
    }

    @Test
    fun escapesNulInReservedProtoNames() {
        val output = buildString {
            NulReservation.generateProto3Schema(GenerationContext(), ::append)
        }

        assertTrue(output.contains("reserved \"nul\\x00name\";"))
    }

    @Test
    fun rejectsPropertiesUsingReservedProtoNamesOrNumbers() {
        for ((reservation, expected) in listOf(
            "reservedIndices: [1]" to "Proto3 field value uses reserved number 1 in model ReservedField",
            "reservedNames: [value]" to "Proto3 field value uses reserved name value in model ReservedField",
        )) {
            val model = rootModel(
                """
                name: ReservedField
                $reservation
                ? 1: value
                : !String
                """.trimIndent(),
            )

            val exception = assertFailsWith<IllegalArgumentException> {
                model.generateProto3Schema(GenerationContext()) {}
            }

            assertEquals(expected, exception.message)
        }
    }

    @Test
    fun rejectsMultiTypeCasesCollidingAfterProtoFieldTransformation() {
        val model = rootModel(
            """
            name: TransformedFields
            ? 1: choice
            : !MultiType
              typeEnum:
                name: Choice
                cases:
                  ? 1: URL
                  : !String
                  ? 2: uRL
                  : !String
            """.trimIndent(),
        )

        val exception = assertFailsWith<IllegalArgumentException> {
            model.generateProto3Schema(GenerationContext()) {}
        }

        assertEquals(
            "Proto3 multi type Choice cases URL and uRL both generate field uRL",
            exception.message,
        )
    }

    @Test
    fun rejectsNestedHelpersCollidingAfterProtoNameTransformation() {
        val model = rootModel(
            """
            name: HelperCollision
            ? 1: status
            : !Enum
              enum:
                name: ChoiceType
                cases:
                  1: Active
            ? 2: choice
            : !MultiType
              typeEnum:
                name: Choice
                cases:
                  ? 1: text
                  : !String
            """.trimIndent(),
        )

        val exception = assertFailsWith<IllegalArgumentException> {
            model.generateProto3Schema(GenerationContext()) {}
        }

        assertEquals(
            "Proto3 properties status and choice both generate nested symbol ChoiceType in model HelperCollision",
            exception.message,
        )
    }

    @Test
    fun rejectsFieldsCollidingWithNestedEnumValues() {
        val model = rootModel(
            """
            name: EnumValueCollision
            ? 1: kind
            : !Enum
              enum:
                name: Kind
                cases:
                  1: status
            ? 2: status
            : !String
            """.trimIndent(),
        )

        val exception = assertFailsWith<IllegalArgumentException> {
            model.generateProto3Schema(GenerationContext()) {}
        }

        assertEquals(
            "Proto3 field status collides with nested symbol status generated for property kind in model EnumValueCollision",
            exception.message,
        )
    }

    @Test
    fun decimalUsesExactStringType() {
        val output = buildString {
            DecimalGeneratorModel.generateProto3Schema(GenerationContext()) {
                append(it)
            }
        }

        assertEquals(
            """
            message DecimalGeneratorModel {
              optional string amount = 1;
            }
            """.trimIndent(),
            output,
        )
    }

    @Test
    fun testDataModelConversion() {
        val output = buildString {
            CompleteMarykModel.generateProto3Schema(
                GenerationContext(
                    enums = mutableListOf(MarykTypeEnum)
                )
            ) {
                append(it)
            }
        }

        assertEquals(generatedProto3ForCompleteMarykModel, output)
    }

    @Test
    fun testNumericModelConversion() {
        val output = buildString {
            NumericMarykModel.generateProto3Schema(
                GenerationContext()
            ) {
                append(it)
            }
        }

        assertEquals(generatedProto3ForNumericMarykModel, output)
    }

    @Test
    fun testSimpleDataModelConversion() {
        val output = buildString {
            SimpleMarykModel.generateProto3Schema(
                GenerationContext(
                    enums = mutableListOf(MarykTypeEnum)
                )
            ) {
                append(it)
            }
        }

        assertEquals(generatedProto3ForSimpleMarykModel, output)
    }

    @Test
    fun testEmbeddedMarykModelConversion() {
        val output = buildString {
            EmbeddedMarykModel.generateProto3Schema(
                GenerationContext(
                    enums = mutableListOf(MarykTypeEnum)
                )
            ) {
                append(it)
            }
        }

        assertEquals(generatedProto3ForEmbeddedMarykModel, output)
    }

    @Test
    fun testTestMarykModelConversion() {
        val output = buildString {
            TestMarykModel.generateProto3Schema(
                GenerationContext(
                    enums = mutableListOf(MarykTypeEnum)
                )
            ) {
                append(it)
            }
        }

        assertEquals(generatedProto3ForTestMarykModel, output)
    }
}

private fun rootModel(yaml: String): RootDataModel<*> =
    RootDataModel.Model.Serializer.readJson(
        MarykYamlModelReader(yaml),
        DefinitionsConversionContext(),
    ).toDataObject()

private object `invalid-model` : RootDataModel<`invalid-model`>() {
    val value by string(index = 1u)
}

private object NulReservation : RootDataModel<NulReservation>(
    reservedNames = listOf("nul\u0000name"),
) {
    val value by string(index = 1u)
}

private object `invalid-embedded` : RootDataModel<`invalid-embedded`>() {
    val value by string(index = 1u)
}

private object ModelWithInvalidEmbeddedType : RootDataModel<ModelWithInvalidEmbeddedType>() {
    val embedded by embed(index = 1u, dataModel = { `invalid-embedded` })
}

private sealed class OutOfRangeMultiType<T : Any>(
    index: UInt,
    override val definition: IsUsableInMultiType<T, IsPropertyContext>?
) : IndexedEnumImpl<OutOfRangeMultiType<Any>>(index), MultiTypeEnum<T> {
    object Value : OutOfRangeMultiType<String>(536_870_912u, StringDefinition())

    companion object : MultiTypeEnumDefinition<OutOfRangeMultiType<out Any>>(
        OutOfRangeMultiType::class,
        values = { listOf(Value) },
    )
}

private object ModelWithOutOfRangeMultiType : RootDataModel<ModelWithOutOfRangeMultiType>() {
    val value by multiType(index = 1u, typeEnum = OutOfRangeMultiType)
}

private object ReservedNamesEscapingModel : RootDataModel<ReservedNamesEscapingModel>(
    reservedNames = listOf("quote\" and newline\n"),
) {
    val value by string(index = 1u)
}
