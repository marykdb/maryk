package io.maryk.cli.commands

import io.maryk.cli.CliEnvironment
import io.maryk.cli.CliState
import io.maryk.cli.DirectoryResolution
import io.maryk.cli.InteractionResult
import io.maryk.cli.RocksDbStoreConnection
import maryk.core.definitions.Definitions
import maryk.core.definitions.MarykPrimitive
import maryk.core.models.DataModel
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.EmbeddedValuesDefinition
import maryk.core.properties.definitions.IsReferenceDefinition
import maryk.core.properties.definitions.embed
import maryk.core.properties.definitions.reference
import maryk.core.properties.definitions.string
import maryk.core.query.DefinitionsContext
import maryk.core.query.DefinitionsConversionContext
import maryk.core.yaml.MarykYamlReader
import maryk.json.JsonReader
import maryk.test.models.SimpleMarykModel
import maryk.test.models.TestMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private object TransferSource : RootDataModel<TransferSource>() {
    val link by reference(1u, dataModel = { TransferLink }, alternativeNames = setOf("priorLink"))
    val leaf by reference(2u, dataModel = { TransferLeaf })
}

private object TransferLink : RootDataModel<TransferLink>() {
    val source by reference(1u, dataModel = { TransferSource })
    val leaf by reference(2u, dataModel = { TransferLeaf })
}

private object TransferLeaf : RootDataModel<TransferLeaf>() {
    val caption by string(1u)
}

private object ZExportDetails : DataModel<ZExportDetails>() {
    val title by string(1u)
}

private object AExportWrapper : DataModel<AExportWrapper>() {
    val details by embed(1u, { ZExportDetails }, default = ZExportDetails.create { title with "default title" })
}

private object NestedExportRoot : RootDataModel<NestedExportRoot>() {
    val wrapper by embed(1u, { AExportWrapper })
}

class ModelCommandTest {
    private fun buildContext(
        state: CliState,
        environment: CliEnvironment,
        registry: CommandRegistry = CommandRegistry(state, environment),
    ): CommandContext = CommandContext(registry, state, environment)

    @Test
    fun errorsWhenNotConnected() {
        val state = CliState()
        val command = ModelCommand()

        val result = command.execute(
            buildContext(state, FakeEnvironment { it }),
            emptyList(),
        )

        assertTrue(result.isError)
        assertTrue(result.lines.first().contains("Not connected"))
    }

    @Test
    fun showsHelpWithoutConnection() {
        val state = CliState()
        val command = ModelCommand()

        val result = command.execute(buildContext(state, FakeEnvironment { it }), listOf("--help"))

        assertFalse(result.isError)
        assertEquals("Usage:", result.lines.first())
    }

    @Test
    fun showsYamlWhenModelIsNamed() {
        val store = FakeDataStore(
            dataModelsById = mapOf(1u to SimpleMarykModel),
        )
        val state = CliState().apply {
            replaceConnection(RocksDbStoreConnection("/data/store", store))
        }

        val command = ModelCommand()
        val context = buildContext(state, FakeEnvironment { it })
        val result = command.execute(context, listOf(SimpleMarykModel.Meta.name))

        assertFalse(result.isError)
        assertContainsModelLine(result.lines, SimpleMarykModel.Meta.name)
    }

    @Test
    fun showsYamlWhenModelIdIsProvided() {
        val store = FakeDataStore(
            dataModelsById = mapOf(7u to TestMarykModel),
        )
        val state = CliState().apply {
            replaceConnection(RocksDbStoreConnection("/data/store", store))
        }

        val command = ModelCommand()
        val context = buildContext(state, FakeEnvironment { it })
        val result = command.execute(context, listOf("7"))

        assertFalse(result.isError)
        assertContainsModelLine(result.lines, TestMarykModel.Meta.name)
    }

    @Test
    fun startsSelectorWhenNoArgumentsProvided() {
        val store = FakeDataStore(
            dataModelsById = mapOf(
                1u to SimpleMarykModel,
                2u to TestMarykModel,
            ),
        )
        val state = CliState().apply {
            replaceConnection(RocksDbStoreConnection("/data/store", store))
        }
        val command = ModelCommand()
        val context = buildContext(state, FakeEnvironment { it })

        val result = command.execute(context, emptyList())

        assertFalse(result.isError)
        assertNotNull(state.currentInteraction)
        assertTrue(result.lines.isEmpty())

        val interaction = state.currentInteraction!!
        val outcome = interaction.onInput(TestMarykModel.Meta.name)
        val complete = assertIs<InteractionResult.Complete>(outcome)
        assertContainsModelLine(complete.lines, TestMarykModel.Meta.name)
    }

    @Test
    fun includesDependenciesWhenRequested() {
        val store = FakeDataStore(
            dataModelsById = mapOf(7u to TestMarykModel),
        )
        val state = CliState().apply {
            replaceConnection(RocksDbStoreConnection("/data/store", store))
        }

        val command = ModelCommand()
        val context = buildContext(state, FakeEnvironment { it })
        val result = command.execute(context, listOf("--with-deps", "7"))

        assertFalse(result.isError)
        assertContainsModelLine(result.lines, TestMarykModel.Meta.name)

        val dependencies = mutableListOf<MarykPrimitive>()
        TestMarykModel.getAllDependencies(dependencies)
        assertTrue(dependencies.isNotEmpty(), "Expected TestMarykModel to have at least one dependency for this test.")
        val dependencyName = dependencies.first().Meta.name
        assertTrue(
            result.lines.any { it.startsWith("$dependencyName:") },
            "Expected dependency `$dependencyName` to be included as YAML key.",
        )
    }

    @Test
    fun singleModelExportBindsRegisteredReferencesAcrossFormatsAndCycles() {
        val store = FakeDataStore(dataModelsById = mapOf(
            1u to TransferSource,
            2u to TransferLink,
            3u to TransferLeaf,
            4u to SimpleMarykModel,
        ))
        val state = CliState().apply {
            replaceConnection(RocksDbStoreConnection("/data/store", store))
        }
        val result = ModelCommand().execute(buildContext(state, FakeEnvironment { it }), listOf("--with-deps", "1"))
        assertFalse(result.isError)
        val payload = assertNotNull(result.saveContext)
        fun context() = DefinitionsConversionContext(DefinitionsContext())
        var jsonOffset = 0
        var protoOffset = 0
        val definitions = listOf(
            Definitions.Serializer.readJson(JsonReader { payload.dataJson.getOrNull(jsonOffset++) }, context()),
            Definitions.Serializer.readJson(MarykYamlReader(payload.dataYaml), context()),
            Definitions.Serializer.readProtoBuf(payload.dataProto.size, { payload.dataProto[protoOffset++] }, context()),
        )
        for (decoded in definitions) {
            val models = decoded.toDataObject().definitions.associateBy { it.Meta.name }
            assertEquals(setOf("TransferSource", "TransferLink", "TransferLeaf"), models.keys)
            val source = assertIs<RootDataModel<*>>(models["TransferSource"])
            val link = assertIs<RootDataModel<*>>(models["TransferLink"])
            val leaf = assertIs<RootDataModel<*>>(models["TransferLeaf"])
            fun RootDataModel<*>.target(name: String) =
                assertIs<IsReferenceDefinition<*, *>>(assertNotNull(this[name]).definition).dataModel
            assertTrue(source.target("priorLink") === link)
            assertTrue(source.target("leaf") === leaf)
            assertTrue(link.target("leaf") === leaf)
            assertTrue(link.target("source") === source)
        }
        val without = Definitions.Serializer.readJson(MarykYamlReader(assertNotNull(payload.noDepsYaml)), context())
        assertEquals(listOf("TransferSource"), without.toDataObject().definitions.map { it.Meta.name })
    }

    @Test
    fun exportsEmbeddedDefinitionsBeforeModelsThatNeedThemToReadDefaults() {
        val store = FakeDataStore(dataModelsById = mapOf(1u to NestedExportRoot))
        val state = CliState().apply { replaceConnection(RocksDbStoreConnection("/data/store", store)) }
        val context = buildContext(state, FakeEnvironment { it })
        val expected = listOf("ZExportDetails", "AExportWrapper", "NestedExportRoot")

        for (selection in listOf(NestedExportRoot.Meta.name, "--all")) {
            val payload = assertNotNull(ModelCommand().execute(context, listOf("--with-deps", selection)).saveContext)
            fun definitionsContext() = DefinitionsConversionContext(DefinitionsContext())
            var jsonOffset = 0
            var protoOffset = 0
            val decoded = listOf(
                Definitions.Serializer.readJson(MarykYamlReader(payload.dataYaml), definitionsContext()),
                Definitions.Serializer.readJson(JsonReader { payload.dataJson.getOrNull(jsonOffset++) }, definitionsContext()),
                Definitions.Serializer.readProtoBuf(payload.dataProto.size, { payload.dataProto[protoOffset++] }, definitionsContext()),
            )
            for (definitions in decoded) {
                val restored = definitions.toDataObject().definitions
                assertEquals(expected, restored.map { it.Meta.name })
                val wrapper = assertIs<DataModel<*>>(restored[1])
                val details = assertIs<EmbeddedValuesDefinition<*>>(wrapper["details"]?.definition)
                assertEquals("default title", details.default?.original(1u))
            }
        }
    }

    @Test
    fun reportsAmbiguousPrefix() {
        val store = FakeDataStore(
            dataModelsById = mapOf(
                1u to AlphaModel,
                2u to AlphaOtherModel,
            ),
        )
        val state = CliState().apply {
            replaceConnection(RocksDbStoreConnection("/data/store", store))
        }
        val command = ModelCommand()

        val result = command.execute(buildContext(state, FakeEnvironment { it }), listOf("Alpha"))

        assertTrue(result.isError)
        assertTrue(result.lines.first().contains("ambiguous"))
        assertTrue(result.lines.any { it.contains(AlphaModel.Meta.name) })
        assertTrue(result.lines.any { it.contains(AlphaOtherModel.Meta.name) })
    }

    @Test
    fun reportsUnknownModelName() {
        val store = FakeDataStore(dataModelsById = mapOf(1u to SimpleMarykModel))
        val state = CliState().apply {
            replaceConnection(RocksDbStoreConnection("/data/store", store))
        }

        val command = ModelCommand()
        val context = buildContext(state, FakeEnvironment { it })
        val result = command.execute(context, listOf("Missing"))

        assertTrue(result.isError)
        assertTrue(result.lines.first().contains("not found"))
    }

    @Test
    fun reportsEmptyStore() {
        val store = FakeDataStore()
        val state = CliState().apply {
            replaceConnection(RocksDbStoreConnection("/data/store", store))
        }

        val command = ModelCommand()
        val context = buildContext(state, FakeEnvironment { it })
        val result = command.execute(context, emptyList())

        assertFalse(result.isError)
        assertEquals(listOf("No models found in the connected store."), result.lines)
    }

    private fun assertContainsModelLine(lines: List<String>, name: String) {
        assertTrue(
            lines.any { it.startsWith("$name:") },
            "Expected model `$name` definition header in output.",
        )
    }

    private object AlphaModel : RootDataModel<AlphaModel>()
    private object AlphaOtherModel : RootDataModel<AlphaOtherModel>()
}

private class FakeEnvironment(
    private val resolver: (String) -> String,
) : CliEnvironment {
    override fun resolveDirectory(path: String) = DirectoryResolution.Success(resolver(path))
}
