package io.maryk.app.data

import java.nio.file.Files
import java.nio.file.Path
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.enum
import maryk.core.properties.definitions.boolean
import maryk.core.properties.definitions.string
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.FlexBytesDefinition
import maryk.core.properties.definitions.ListDefinition
import maryk.core.properties.definitions.MapDefinition
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.definitions.embed
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.ValueObjectDefinition
import maryk.core.properties.definitions.map
import maryk.core.properties.definitions.multiType
import maryk.core.properties.enum.IndexedEnumDefinition
import maryk.core.properties.enum.IndexedEnumImpl
import maryk.core.properties.types.invoke
import maryk.core.protobuf.WriteCache
import maryk.core.properties.types.numeric.UInt32
import maryk.test.models.TestValueObject
import maryk.test.models.SelectionIntegrityModel
import maryk.test.models.MarykTypeEnum

private sealed class SharedExportProtoEnum(index: UInt) : IndexedEnumImpl<SharedExportProtoEnum>(index) {
    object A : SharedExportProtoEnum(1u)

    class UnknownSharedExportProtoEnum(index: UInt, override val name: String) : SharedExportProtoEnum(index)

    companion object : IndexedEnumDefinition<SharedExportProtoEnum>(
        SharedExportProtoEnum::class,
        values = { listOf(A) },
        unknownCreator = ::UnknownSharedExportProtoEnum,
    )
}

private object FirstSharedExportProtoModel : RootDataModel<FirstSharedExportProtoModel>() {
    val kind by enum(index = 1u, enum = SharedExportProtoEnum)
}

private object SecondSharedExportProtoModel : RootDataModel<SecondSharedExportProtoModel>() {
    val kind by enum(index = 1u, enum = SharedExportProtoEnum)
}

private sealed class OtherExportProtoEnum(index: UInt) : IndexedEnumImpl<OtherExportProtoEnum>(index) {
    object A : OtherExportProtoEnum(1u)

    class UnknownOtherExportProtoEnum(index: UInt, override val name: String) : OtherExportProtoEnum(index)

    companion object : IndexedEnumDefinition<OtherExportProtoEnum>(
        OtherExportProtoEnum::class,
        values = { listOf(A) },
        unknownCreator = ::UnknownOtherExportProtoEnum,
    )
}

private object ThirdExportProtoModel : RootDataModel<ThirdExportProtoModel>() {
    val kind by enum(index = 1u, enum = OtherExportProtoEnum)
}

private object FourthExportProtoModel : RootDataModel<FourthExportProtoModel>() {
    val kind by enum(index = 1u, enum = OtherExportProtoEnum)
}

private object PackedKeyExportProtoModel : RootDataModel<PackedKeyExportProtoModel>() {
    val attributes by map(1u, keyDefinition = ValueObjectDefinition(dataModel = TestValueObject), valueDefinition = StringDefinition())
    val description by string(2u, default = "fallback")
    val active by boolean(3u, default = true)
    val result by multiType(4u, typeEnum = MarykTypeEnum)
    val names by map(5u, keyDefinition = StringDefinition(), valueDefinition = StringDefinition())
}

private object RecursiveCollectionProtoModel : RootDataModel<RecursiveCollectionProtoModel>(name = "EntriesEntry") {
    val label by string(1u, required = false)
    val entries by map(2u, required = false, keyDefinition = FlexBytesDefinition(), valueDefinition = StringDefinition())
    val self by embed(3u, required = false, dataModel = { RecursiveCollectionProtoModel })
    val numbers by list(4u, required = false, valueDefinition = NumberDefinition(type = UInt32))
    val nested by map(5u, required = false, keyDefinition = StringDefinition(),
        valueDefinition = MapDefinition(keyDefinition = StringDefinition(), valueDefinition = ListDefinition(valueDefinition = StringDefinition())))
}

class ModelExportProtoCompilationTest {
    @Test
    fun standaloneProtoPreservesRecursiveMessagesAndEmptyNestedCollections() {
        val model = RecursiveCollectionProtoModel
        val values = model.create {
            self with model.create { label with "recursive model" }
            numbers with emptyList()
            nested with mapOf("outer" to mapOf("empty" to emptyList(), "full" to listOf("label")))
        }
        val cache = WriteCache()
        val bytes = ByteArray(model.Serializer.calculateProtoBufLength(values, cache))
        var index = 0
        model.Serializer.writeProtoBuf(values, cache, { bytes[index++] = it })
        withProtoSources(serializeProtoModels(listOf(model))) { directory, sources ->
            val decoded = protoc(directory, sources, "--decode=EntriesEntry", bytes)
            val text = decoded.decodeToString()
            assertTrue(text.contains("label: \"recursive model\""), text)
            assertTrue(text.contains("maryk_empty_32772: \"\""), text)
            val encoded = protoc(directory, sources, "--encode=EntriesEntry", decoded)
            index = 0
            assertEquals(values, model.Serializer.readProtoBuf(encoded.size, { encoded[index++] }))

            val omittedList = protoc(directory, sources, "--encode=EntriesEntry",
                """nested { key: "outer" value { key: "empty" } }""".encodeToByteArray())
            index = 0
            val decodedOmitted = model.Serializer.readProtoBuf(omittedList.size, { omittedList[index++] })
            assertEquals(mapOf("outer" to mapOf("empty" to emptyList<String>())),
                decodedOmitted { nested })
        }
    }

    @Test
    fun standaloneAndGroupedProtoExportsIncludeEmbeddedModels() {
        val root = SelectionIntegrityModel
        assertCompiles(listOf("single.proto" to serializeModel(root, ModelExportFormat.PROTO, mapOf(root.Meta.name to root))))
        assertCompilesInBothOrders(listOf(root, FirstSharedExportProtoModel))
    }

    @Test
    fun packedValueObjectMapKeysRoundTripThroughProtoc() {
        val model = PackedKeyExportProtoModel
        val key = TestValueObject(3, LocalDateTime(1969, 12, 31, 23, 59, 59), true)
        val expected = mapOf(key to "packed key", key.copy(int = 4) to "")
        val values = model.create {
            attributes with expected
            description with ""
            active with false
            result with MarykTypeEnum.T2(0)
            names with mapOf("" to "")
        }
        val cache = WriteCache()
        val payload = ByteArray(model.Serializer.calculateProtoBufLength(values, cache))
        var offset = 0
        model.Serializer.writeProtoBuf(values, cache, { payload[offset++] = it })
        assertEquals(payload.size, offset)

        withProtoSources(serializeProtoModels(listOf(model))) { directory, sources ->
            val decoded = protoc(directory, sources, "--decode=PackedKeyExportProtoModel", payload)
            assertTrue(decoded.decodeToString().contains("value: \"packed key\""))
            assertTrue(decoded.decodeToString().contains("value: \"\""), decoded.decodeToString())
            val encoded = protoc(directory, sources, "--encode=PackedKeyExportProtoModel", decoded)
            offset = 0
            val roundTrip = model.Serializer.readProtoBuf(encoded.size, { encoded[offset++] })
            assertEquals(expected, roundTrip { attributes })
            assertEquals("", roundTrip { description })
            assertEquals(false, roundTrip { active })
            assertEquals(MarykTypeEnum.T2(0), roundTrip { result })
            assertEquals(mapOf("" to ""), roundTrip { names })
            assertEquals(encoded.size, offset)
        }
    }

    @Test
    fun exportAllProtoCompilesSharedEnumInBothModelOrders() {
        val models = listOf(FirstSharedExportProtoModel, SecondSharedExportProtoModel)
        assertEquals(3, serializeProtoModels(models).size)
        assertCompilesInBothOrders(models)
    }

    @Test
    fun exportAllProtoKeepsCollidingEnumCasesInTheirModelScope() {
        val models = listOf(FirstSharedExportProtoModel, SecondSharedExportProtoModel, ThirdExportProtoModel, FourthExportProtoModel)
        assertEquals(4, serializeProtoModels(models).size)
        assertCompilesInBothOrders(models)
    }

    @Test
    fun exportAllProtoDoesNotConfuseSharedAndLocalEnumsWithEqualCases() {
        val models = listOf(FirstSharedExportProtoModel, SecondSharedExportProtoModel, ThirdExportProtoModel)
        assertEquals(4, serializeProtoModels(models).size)
        assertCompilesInBothOrders(models)
    }

    private fun assertCompilesInBothOrders(models: List<IsRootDataModel>) {
        listOf(models, models.reversed()).forEach { orderedModels ->
            assertCompiles(serializeProtoModels(orderedModels))
        }
    }

    private fun assertCompiles(outputs: List<Pair<String, String>>) {
        withProtoSources(outputs) { directory, sources ->
            protoc(directory, sources, "--descriptor_set_out=${directory.resolve("models.pb")}")
        }
    }

    private fun withProtoSources(outputs: List<Pair<String, String>>, action: (Path, List<Path>) -> Unit) {
        val directory = Files.createTempDirectory("maryk-proto-export-")
        try {
            val sourceFiles = outputs.map { (fileName, content) ->
                directory.resolve(fileName).also { Files.writeString(it, content) }
            }
            action(directory, sourceFiles)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    private fun protoc(directory: Path, sources: List<Path>, option: String, input: ByteArray = byteArrayOf()): ByteArray {
        val diagnostics = directory.resolve("protoc.log")
        val process = ProcessBuilder(
            System.getProperty("maryk.protoc.path"),
            "--proto_path=$directory",
            option,
            *sources.map { it.toString() }.toTypedArray(),
        ).redirectError(diagnostics.toFile()).start()
        process.outputStream.use { it.write(input) }
        val output = process.inputStream.use { it.readBytes() }
        assertEquals(0, process.waitFor(), Files.readString(diagnostics))
        return output
    }
}
