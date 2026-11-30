package io.maryk.cli

import io.maryk.cli.commands.FakeDataStore
import maryk.core.models.IsRootDataModel
import maryk.core.models.asValues
import maryk.core.models.key
import maryk.core.query.DefinitionsContext
import maryk.core.query.RequestContext
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.requests.ChangeRequest
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.properties.definitions.ListDefinition
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.types.numeric.UInt32
import maryk.file.File
import maryk.test.models.SimpleMarykModel
import maryk.yaml.YamlWriter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertIs
import kotlin.test.assertTrue

class LoadContextTest {
    @Test
    fun inlineCollectionEditsRequireOneCompleteYamlDocument() {
        val model = SimpleMarykModel
        val context = LoadContext(
            label = model.Meta.name,
            dataModel = model,
            key = model.key(model.create { value with "record" }),
            dataStore = FakeDataStore(dataModelsById = mapOf(1u to model)),
        )
        val definition = ListDefinition(valueDefinition = NumberDefinition(type = UInt32))
        assertEquals(listOf(1u), context.parseValueForDefinition(definition, "--- [1]\n...\n# end\n"))
        for (yaml in listOf("[1]\n--- [2]", "[1]\n...\n[2]")) {
            assertFails(yaml) { context.parseValueForDefinition(definition, yaml) }
        }
    }

    @Test
    fun refreshReportsDataStoreFailure() {
        val values = SimpleMarykModel.create { value with "value" }
        val context = LoadContext(
            label = "SimpleMarykModel ${SimpleMarykModel.key(values)}",
            dataModel = SimpleMarykModel,
            key = SimpleMarykModel.key(values),
            dataStore = object : FakeDataStore() {
                override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP =
                    throw IllegalStateException("refresh boom")
            },
        )

        val result = assertIs<RefreshResult.Error>(context.refreshView())

        assertEquals("View refresh failed: refresh boom", result.message)
    }

    @Test
    fun loadsYamlAndAppliesChange() {
        val values = SimpleMarykModel.create {
            value with "updated"
        }
        val key = SimpleMarykModel.key(values)
        val yaml = buildString {
            val writer = YamlWriter { append(it) }
            SimpleMarykModel.Serializer.writeJson(values, writer)
        }

        val path = "build/tmp/load-context-test.yaml"
        File.writeText(path, yaml)

        var captured: ChangeRequest<IsRootDataModel>? = null
        val store = object : FakeDataStore(
            dataModelsById = mapOf(1u to SimpleMarykModel),
        ) {
            override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(
                request: RQ,
            ): RP {
                @Suppress("UNCHECKED_CAST")
                captured = request as ChangeRequest<IsRootDataModel>
                val response = ChangeResponse(
                    dataModel = request.dataModel,
                    statuses = listOf(ChangeSuccess<IsRootDataModel>(version = 1uL, changes = null)),
                )
                @Suppress("UNCHECKED_CAST")
                return response as RP
            }
        }

        val context = LoadContext(
            label = "SimpleMarykModel ${key.toString()}",
            dataModel = SimpleMarykModel,
            key = key,
            dataStore = store,
        )

        val message = context.load(path, SaveFormat.YAML)

        assertTrue(message.contains("Loaded"))
        val request = assertNotNull(captured)
        assertEquals(key, request.objects.single().key)
        assertTrue(request.objects.single().changes.isNotEmpty())
    }

    @Test
    fun rejectsTrailingYamlBeforeApplyingChange() {
        val values = SimpleMarykModel.create {
            value with "updated"
        }
        val path = "build/tmp/load-context-trailing.yaml"
        val yaml = buildString {
            val writer = YamlWriter { append(it) }
            SimpleMarykModel.Serializer.writeJson(values, writer)
        } + "\n...\ntrailing"
        File.writeText(path, yaml)

        var executeCalled = false
        val context = LoadContext(
            label = "SimpleMarykModel ${SimpleMarykModel.key(values)}",
            dataModel = SimpleMarykModel,
            key = SimpleMarykModel.key(values),
            dataStore = object : FakeDataStore(dataModelsById = mapOf(1u to SimpleMarykModel)) {
                override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP {
                    executeCalled = true
                    error("Trailing input must not reach the store")
                }
            },
        )

        val result = context.loadResult(path, SaveFormat.YAML)

        assertTrue(!result.success)
        assertTrue(result.message.startsWith("Load failed:"))
        assertTrue(!executeCalled)
    }

    @Test
    fun rejectsTrailingMetadataYamlBeforeApplyingChange() {
        val values = SimpleMarykModel.create {
            value with "updated"
        }
        val key = SimpleMarykModel.key(values)
        val requestContext = RequestContext(
            DefinitionsContext(mutableMapOf(SimpleMarykModel.Meta.name to DataModelReference(SimpleMarykModel))),
            dataModel = SimpleMarykModel,
        )
        val yaml = buildString {
            val writer = YamlWriter { append(it) }
            ValuesWithMetaData.Serializer.writeJson(
                ValuesWithMetaData.asValues(
                    ValuesWithMetaData(key, values, firstVersion = 1uL, lastVersion = 1uL, isDeleted = false),
                    requestContext,
                ),
                writer,
                requestContext,
            )
        } + "\n...\ntrailing"
        val path = "build/tmp/load-context-meta-trailing.yaml"
        File.writeText(path, yaml)

        var executeCalled = false
        val context = LoadContext(
            label = "SimpleMarykModel $key",
            dataModel = SimpleMarykModel,
            key = key,
            dataStore = object : FakeDataStore(dataModelsById = mapOf(1u to SimpleMarykModel)) {
                override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP {
                    executeCalled = true
                    error("Trailing metadata must not reach the store")
                }
            },
        )

        val result = context.loadResult(path, SaveFormat.YAML, useMeta = true)

        assertTrue(!result.success)
        assertTrue(result.message.startsWith("Load failed:"))
        assertTrue(!executeCalled)
    }

    @Test
    fun usesMetaVersionGuardWhenPresent() {
        val values = SimpleMarykModel.create {
            value with "meta"
        }
        val key = SimpleMarykModel.key(values)
        val meta = ValuesWithMetaData(
            key = key,
            values = values,
            firstVersion = 1uL,
            lastVersion = 3uL,
            isDeleted = false,
        )

        val requestContext = RequestContext(
            DefinitionsContext(mutableMapOf(SimpleMarykModel.Meta.name to DataModelReference(SimpleMarykModel))),
            dataModel = SimpleMarykModel,
        )
        val metaValues = ValuesWithMetaData.asValues(meta, requestContext)
        val yaml = buildString {
            val writer = YamlWriter { append(it) }
            ValuesWithMetaData.Serializer.writeJson(metaValues, writer, requestContext)
        }

        val path = "build/tmp/load-context-meta.yaml"
        File.writeText(path, yaml)

        var captured: ChangeRequest<IsRootDataModel>? = null
        val store = object : FakeDataStore(
            dataModelsById = mapOf(1u to SimpleMarykModel),
        ) {
            override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(
                request: RQ,
            ): RP {
                @Suppress("UNCHECKED_CAST")
                captured = request as ChangeRequest<IsRootDataModel>
                val response = ChangeResponse(
                    dataModel = request.dataModel,
                    statuses = listOf(ChangeSuccess<IsRootDataModel>(version = 4uL, changes = null)),
                )
                @Suppress("UNCHECKED_CAST")
                return response as RP
            }
        }

        val context = LoadContext(
            label = "SimpleMarykModel ${key.toString()}",
            dataModel = SimpleMarykModel,
            key = key,
            dataStore = store,
        )

        val message = context.load(path, SaveFormat.YAML, useMeta = true)

        assertTrue(message.contains("Loaded"))
        val request = assertNotNull(captured)
        assertEquals(meta.lastVersion, request.objects.single().lastVersion)
    }
}
