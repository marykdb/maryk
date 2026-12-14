package maryk.generator.kotlin

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.URLClassLoader
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.datetime.LocalDate
import maryk.core.models.DataModel
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.EmbeddedValuesDefinition
import maryk.core.properties.definitions.IsUsableInMultiType
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.date
import maryk.core.properties.definitions.multiType
import maryk.core.properties.definitions.embed
import maryk.core.properties.definitions.enum
import maryk.core.properties.definitions.reference
import maryk.core.properties.definitions.set
import maryk.core.properties.definitions.string
import maryk.core.properties.enum.IndexedEnumDefinition
import maryk.core.properties.enum.IndexedEnum
import maryk.core.properties.enum.MultiTypeEnum
import maryk.core.properties.enum.MultiTypeEnumDefinition
import maryk.core.properties.enum.IndexedEnumImpl
import maryk.core.properties.types.TypedValue
import maryk.core.properties.types.invoke
import maryk.core.properties.types.numeric.SInt64
import maryk.core.query.DefinitionsConversionContext
import maryk.core.values.Values
import maryk.core.yaml.MarykYamlModelReader
import maryk.generator.build.SchemaBuildEngine
import maryk.test.models.AnyValueIncMapIndexModel
import maryk.test.models.AnyValueMapIndexModel
import maryk.test.models.AnyValueSetIndexModel
import maryk.test.models.ValueMarykObject
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler

private object `nested-model` : DataModel<`nested-model`>() {
    val `finally` by string(index = 1u)
}

private object `typeof` : RootDataModel<`typeof`>(
    indexes = {
        `typeof`.run {
            listOf(`by`.ref(), `nested-model`.`finally`.ref(nested.ref()))
        }
    }
) {
    val `by` by string(index = 1u)
    val `finally` by enum(index = 2u, enum = `when`, default = `when`.`finally`)
    val nested by embed(index = 3u, dataModel = { `nested-model` })
    val `import` by reference(index = 4u, dataModel = { `catch` })
}

private sealed class SharedKotlinEnum(index: UInt) : IndexedEnumImpl<SharedKotlinEnum>(index) {
    object A : SharedKotlinEnum(1u)

    class UnknownSharedKotlinEnum(index: UInt, override val name: String) : SharedKotlinEnum(index)

    companion object : IndexedEnumDefinition<SharedKotlinEnum>(
        SharedKotlinEnum::class,
        values = { listOf(A) },
        unknownCreator = ::UnknownSharedKotlinEnum,
    )
}

private object FirstSharedEnumModel : RootDataModel<FirstSharedEnumModel>() {
    val kind by enum(index = 1u, enum = SharedKotlinEnum)
}

private object SecondSharedEnumModel : RootDataModel<SecondSharedEnumModel>() {
    val kind by enum(index = 1u, enum = SharedKotlinEnum)
}

private sealed class SimpleIndexType<T : Any>(
    index: UInt,
    override val definition: IsUsableInMultiType<T, *>?,
) : IndexedEnumImpl<SimpleIndexType<Any>>(index), MultiTypeEnum<T> {
    object Text : SimpleIndexType<String>(1u, StringDefinition())

    companion object : MultiTypeEnumDefinition<SimpleIndexType<out Any>>(
        SimpleIndexType::class,
        values = { listOf(Text) },
    )
}

private object NestedTypedIndex : DataModel<NestedTypedIndex>() {
    val value by multiType(index = 1u, typeEnum = SimpleIndexType)
    val `when` by set(index = 2u, valueDefinition = StringDefinition(maxSize = 20u))
}

private object SimpleTypedIndexes : RootDataModel<SimpleTypedIndexes>(
    indexes = {
        listOf(
            SimpleTypedIndexes.ref { value simpleAtType SimpleIndexType.Text },
            SimpleTypedIndexes.ref { nested { value simpleAtType SimpleIndexType.Text } },
            SimpleTypedIndexes.ref { nested { `when`.any() } },
        )
    },
) {
    val value by multiType(index = 1u, typeEnum = SimpleIndexType)
    val nested by embed(index = 2u, dataModel = { NestedTypedIndex })
}

private object DefaultDetail : DataModel<DefaultDetail>() {
    val `when` by string(index = 1u)
    val day by date(index = 2u, required = false)
    val optional by string(index = 3u, required = false, default = "fallback")
}

private sealed class DefaultVariant<T : Any>(
    index: UInt,
    override val definition: IsUsableInMultiType<T, *>?,
) : IndexedEnumImpl<DefaultVariant<Any>>(index), MultiTypeEnum<T> {
    object Count : DefaultVariant<Long>(1u, NumberDefinition(type = SInt64))
    object Detail : DefaultVariant<Values<DefaultDetail>>(2u, EmbeddedValuesDefinition(dataModel = { DefaultDetail }))

    companion object : MultiTypeEnumDefinition<DefaultVariant<out Any>>(
        DefaultVariant::class, values = { listOf(Count, Detail) },
    )
}

private object NestedDefaults : RootDataModel<NestedDefaults>() {
    val nested by embed(index = 1u, dataModel = { DefaultDetail }, default = DefaultDetail.create(setDefaults = false) {
        `when` with "One"
        day with LocalDate(2026, 12, 12)
    })
    val quantity by multiType(index = 2u, typeEnum = DefaultVariant, default = DefaultVariant.Count(23L))
    val alternative by multiType(index = 3u, typeEnum = DefaultVariant, default = DefaultVariant.Detail(
        DefaultDetail.create(setDefaults = false) { `when` with "Two" }
    ))
    val kind by enum(
        index = 4u, enum = SharedKotlinEnum,
        minValue = SharedKotlinEnum.UnknownSharedKotlinEnum(0u, "Below"),
        default = SharedKotlinEnum.UnknownSharedKotlinEnum(9u, "future \"case\""),
    )
}

class GeneratedKotlinCompilationTest {
    @Test
    fun preservesEmbeddedAndTypedDefaultsInConsumerCode() {
        val source = createTempDirectory()
        val output = createTempDirectory()
        val detail = source.resolve("DefaultDetail.kt")
        val root = source.resolve("NestedDefaults.kt")
        DefaultDetail.generateKotlin("example.generated") { detail.writeText(it) }
        NestedDefaults.generateKotlin("example.generated") { root.writeText(it) }
        val messages = ByteArrayOutputStream()
        val result = K2JVMCompiler().exec(
            PrintStream(messages),
            "-classpath", System.getProperty("java.class.path"),
            "-no-stdlib", "-no-reflect", "-jvm-target", "17",
            "-d", output.toString(), detail.toString(), root.toString(),
        )
        assertEquals(ExitCode.OK, result, messages.toString())
        URLClassLoader(arrayOf(output.toUri().toURL()), javaClass.classLoader).use { loader ->
            val generated = loader.loadClass("example.generated.NestedDefaults").getField("INSTANCE").get(null) as RootDataModel<*>
            val row = generated.create {}
            val nested = row.original(1u) as Values<*>
            assertEquals("One", nested.original(1u))
            assertEquals(LocalDate(2026, 12, 12), nested.original(2u))
            assertNull(nested.original(3u))
            val quantity = row.original(2u) as TypedValue<*, *>
            assertEquals("Count", quantity.type.name)
            assertEquals(23L, quantity.value)
            val alternative = row.original(3u) as TypedValue<*, *>
            assertEquals("Detail", alternative.type.name)
            val embedded = alternative.value as Values<*>
            assertEquals("Two", embedded.original(1u))
            assertNull(embedded.original(3u))
            val kind = row.original(4u) as IndexedEnum
            assertEquals(9u, kind.index)
            assertEquals("future \"case\"", kind.name)
        }
    }

    @Test
    fun compilesSchemaBuildWithSharedAndNestedEnums() {
        val schemaDirectory = createTempDirectory()
        val schemas = listOf("FirstEnumModel", "SecondEnumModel").map { name ->
            schemaDirectory.resolve("$name.yaml").also {
                it.writeText(
                    """
                    name: $name
                    ? 1: kind
                    : !Enum
                      enum:
                        name: SharedKind
                        cases:
                          1: A
                    ? 2: kinds
                    : !List
                      valueDefinition: !Enum
                        enum:
                          name: SharedKind
                          cases:
                            1: A
                    ? 3: flags
                    : !Set
                      valueDefinition: !Enum
                        enum:
                          name: FlagKind
                          cases:
                            1: Enabled
                    ? 4: mapping
                    : !Map
                      keyDefinition: !Enum
                        enum:
                          name: KeyKind
                          cases:
                            1: Key
                      valueDefinition: !List
                        valueDefinition: !Enum
                          enum:
                            name: ValueKind
                            cases:
                              1: Value
                    """.trimIndent(),
                )
            }
        }
        val generated = SchemaBuildEngine.generate(
            schemas, "example.generated", createTempDirectory().resolve("generated"),
        )
        val sources = generated.files.joinToString("\n") { it.readText() }
        for (name in listOf("SharedKind", "FlagKind", "KeyKind", "ValueKind")) {
            assertEquals(1, Regex("sealed class $name").findAll(sources).count(), name)
        }
        val compilerOutput = ByteArrayOutputStream()
        val result = K2JVMCompiler().exec(
            PrintStream(compilerOutput),
            "-classpath", System.getProperty("java.class.path"),
            "-no-stdlib", "-no-reflect",
            "-d", createTempDirectory().toString(),
            "-jvm-target", "17",
            *generated.files.map { it.toString() }.toTypedArray(),
        )
        assertEquals(ExitCode.OK, result, compilerOutput.toString())
    }

    @Test
    fun compilesGeneratedLongMinimumValues() {
        val model = RootDataModel.Model.Serializer.readJson(
            MarykYamlModelReader(
                """
                name: LongMinimumValues
                ? 1: number
                : !Number
                  type: SInt64
                  minValue: -9223372036854775808
                  maxValue: -9223372036854775808
                  default: -9223372036854775808
                ? 2: numbers
                : !List
                  valueDefinition: !Number { type: SInt64 }
                  default: [-9223372036854775808]
                """.trimIndent(),
            ),
            DefinitionsConversionContext(),
        ).toDataObject()
        assertEquals(
            "Long.MIN_VALUE",
            generateKotlinValue(model["number"]!!.definition, Long.MIN_VALUE, {}),
        )
        val source = buildString {
            model.generateKotlin("example.generated") { append(it) }
        }
        val sourceDirectory = createTempDirectory()
        val outputDirectory = createTempDirectory()
        val sourceFile = sourceDirectory.resolve("LongMinimumValues.kt").also { it.writeText(source) }
        val compilerOutput = ByteArrayOutputStream()

        val result = K2JVMCompiler().exec(
            PrintStream(compilerOutput),
            "-classpath", System.getProperty("java.class.path"),
            "-no-stdlib", "-no-reflect",
            "-d", outputDirectory.toString(),
            "-jvm-target", "17",
            sourceFile.toString(),
        )

        assertEquals(ExitCode.OK, result, compilerOutput.toString())
    }

    @Test
    fun compilesGeneratedWholeHourDateTimes() {
        val model = RootDataModel.Model.Serializer.readJson(
            MarykYamlModelReader(
                """
                name: WholeHourDateTimes
                ? 1: time
                : !DateTime
                  precision: SECONDS
                  minValue: 2000-01-01T00:00
                  maxValue: 2100-01-01T11:00
                  default: 2026-01-01T00:00
                """.trimIndent(),
            ),
            DefinitionsConversionContext(),
        ).toDataObject()
        val source = buildString {
            model.generateKotlin("example.generated") { append(it) }
        }
        val sourceDirectory = createTempDirectory()
        val outputDirectory = createTempDirectory()
        val sourceFile = sourceDirectory.resolve("WholeHourDateTimes.kt").also { it.writeText(source) }
        val compilerOutput = ByteArrayOutputStream()

        val result = K2JVMCompiler().exec(
            PrintStream(compilerOutput),
            "-classpath", System.getProperty("java.class.path"),
            "-no-stdlib", "-no-reflect",
            "-d", outputDirectory.toString(),
            "-jvm-target", "17",
            sourceFile.toString(),
        )

        assertEquals(ExitCode.OK, result, compilerOutput.toString())
    }

    @Test
    fun preservesGeneratedTopLevelAndNestedTypedAndCollectionIndexes() {
        val packageName = "example.generated"
        val generationContext = GenerationContext()
        val roots = listOf(SimpleTypedIndexes, AnyValueSetIndexModel, AnyValueMapIndexModel, AnyValueIncMapIndexModel)
        val sources = listOf(
            buildString { NestedTypedIndex.generateKotlin(packageName, generationContext) { append(it) } },
        ) + roots.map { model -> buildString { model.generateKotlin(packageName, generationContext) { append(it) } } }
        val sourceDirectory = createTempDirectory()
        val outputDirectory = createTempDirectory()
        val sourceFiles = sources.mapIndexed { index, source ->
            sourceDirectory.resolve("Generated$index.kt").also { it.writeText(source) }
        }
        val compilerOutput = ByteArrayOutputStream()

        val result = K2JVMCompiler().exec(
            PrintStream(compilerOutput),
            "-classpath", System.getProperty("java.class.path"),
            "-no-stdlib", "-no-reflect",
            "-d", outputDirectory.toString(),
            "-jvm-target", "17",
            *sourceFiles.map { it.toString() }.toTypedArray(),
        )

        assertEquals(ExitCode.OK, result, compilerOutput.toString())
        URLClassLoader(arrayOf(outputDirectory.toUri().toURL()), javaClass.classLoader).use { loader ->
            for (model in roots) {
                val generated = loader.loadClass("$packageName.${model.Meta.name}").getField("INSTANCE").get(null) as IsRootDataModel
                assertEquals(
                    model.Meta.indexes?.map { it.referenceStorageByteArray },
                    generated.Meta.indexes?.map { it.referenceStorageByteArray },
                    model.Meta.name,
                )
            }
        }
    }

    @Test
    fun compilesGeneratedValueDataModelInConsumerContext() {
        val source = buildString {
            ValueMarykObject.generateKotlin("example.generated") { append(it) }
        }
        val sourceDirectory = createTempDirectory()
        val outputDirectory = createTempDirectory()
        val sourceFile = sourceDirectory.resolve("GeneratedValue.kt").also { it.writeText(source) }
        val compilerOutput = ByteArrayOutputStream()

        val result = K2JVMCompiler().exec(
            PrintStream(compilerOutput),
            "-classpath", System.getProperty("java.class.path"),
            "-no-stdlib", "-no-reflect",
            "-d", outputDirectory.toString(),
            "-jvm-target", "17",
            sourceFile.toString(),
        )

        assertEquals(ExitCode.OK, result, compilerOutput.toString())
    }

    @Test
    fun compilesModelsWithSharedInlineEnumOnce() {
        val packageName = "example.generated"
        val generationContext = GenerationContext()
        val sources = listOf(
            buildString { FirstSharedEnumModel.generateKotlin(packageName, generationContext) { append(it) } },
            buildString { SecondSharedEnumModel.generateKotlin(packageName, generationContext) { append(it) } },
        )

        assertEquals(1, Regex("sealed class SharedKotlinEnum").findAll(sources.joinToString()).count())

        val sourceDirectory = createTempDirectory()
        val outputDirectory = createTempDirectory()
        val sourceFiles = sources.mapIndexed { index, source ->
            sourceDirectory.resolve("Generated$index.kt").also { it.writeText(source) }
        }
        val compilerOutput = ByteArrayOutputStream()

        val result = K2JVMCompiler().exec(
            PrintStream(compilerOutput),
            "-classpath", System.getProperty("java.class.path"),
            "-no-stdlib", "-no-reflect",
            "-d", outputDirectory.toString(),
            "-jvm-target", "17",
            *sourceFiles.map { it.toString() }.toTypedArray(),
        )

        assertEquals(ExitCode.OK, result, compilerOutput.toString())
    }

    @Test
    fun compilesGeneratedKeywordModelsWithNestedDefaultAndIndexReferences() {
        val packageName = "example.generated"
        val multipleReservations = RootDataModel.Model.Serializer.readJson(
            MarykYamlModelReader(
                """
                name: MultipleReservations
                reservedIndices: [2, 3]
                ? 1: value
                : !String
                """.trimIndent(),
            ),
            DefinitionsConversionContext(),
        ).toDataObject()
        val sources = listOf(
            buildString { `catch`.generateKotlin(packageName) { append(it) } },
            buildString { `when`.generateKotlin(packageName) { append(it) } },
            buildString { `nested-model`.generateKotlin(packageName) { append(it) } },
            buildString {
                `typeof`.generateKotlin(
                    packageName,
                    GenerationContext(enums = mutableListOf(`when`)),
                ) { append(it) }
            },
            buildString { multipleReservations.generateKotlin(packageName) { append(it) } },
        )
        val sourceDirectory = createTempDirectory()
        val outputDirectory = createTempDirectory()
        val sourceFiles = sources.mapIndexed { index, source ->
            sourceDirectory.resolve("Generated$index.kt").also { it.writeText(source) }
        }
        val compilerOutput = ByteArrayOutputStream()

        val result = K2JVMCompiler().exec(
            PrintStream(compilerOutput),
            "-classpath", System.getProperty("java.class.path"),
            "-no-stdlib", "-no-reflect",
            "-d", outputDirectory.toString(),
            "-jvm-target", "17",
            *sourceFiles.map { it.toString() }.toTypedArray(),
        )

        assertEquals(ExitCode.OK, result, compilerOutput.toString())
    }
}
