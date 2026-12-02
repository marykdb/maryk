package io.maryk.cli

import io.maryk.cli.commands.FakeDataStore
import kotlinx.coroutines.runBlocking
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.asValues
import maryk.core.models.key
import maryk.core.query.DefinitionsContext
import maryk.core.query.RequestContext
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.requests.ChangeRequest
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.get
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.properties.definitions.ListDefinition
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.embed
import maryk.core.properties.definitions.multiType
import maryk.core.properties.definitions.string
import maryk.core.properties.types.invoke
import maryk.core.properties.types.numeric.UInt32
import maryk.datastore.memory.InMemoryDataStore
import maryk.file.File
import maryk.test.models.EmbeddedMarykModel
import maryk.test.models.MarykTypeEnum
import maryk.test.models.SimpleMarykModel
import maryk.yaml.YamlWriter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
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
        assertFailsWith<IllegalArgumentException> { context.parseValueForDefinition(definition, "[1,") }
        val textList = ListDefinition(valueDefinition = StringDefinition())
        assertFailsWith<IllegalArgumentException> { context.parseValueForDefinition(textList, "[unterminated") }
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
    fun rejectsMalformedJsonAsARecoverableLoadFailure() {
        val model = SimpleMarykModel
        val record = model.create { value with "haha-before" }
        val path = "build/tmp/load-context-trailing.json"
        File.writeText(path, """{"value":"haha-first"} {"value":"haha-second"}""")
        val context = LoadContext(
            label = model.Meta.name,
            dataModel = model,
            key = model.key(record),
            dataStore = FakeDataStore(dataModelsById = mapOf(1u to model)),
        )

        val result = context.loadResult(path, SaveFormat.JSON)
        assertFalse(result.success)
        assertTrue(result.message.startsWith("Load failed:"), result.message)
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
    fun createsMissingParentsAndSwitchesTypesWhilePreservingExistingNestedFields() = runBlocking {
        val model = LoadPatchModel
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to model))
        val path = "build/tmp/load-context-nested-patch.json"
        try {
            val initial = model.create {
                title with "before"
                choice with MarykTypeEnum.T1("before type")
                fixedChoice with MarykTypeEnum.T1("before scalar")
            }
            val added = assertIs<AddSuccess<*>>(store.execute(model.add(initial)).statuses.single())
            val key = model.key(added.key.bytes)
            val context = LoadContext(model.Meta.name, model, key, store).withDisplayedVersion(added.version)
            File.writeText(path, """
                {
                  "details": {"value":"new parent","model":{"value":"preserved child"}},
                  "choice": ["T3(3)",{"value":"changed type"}]
                }
            """.trimIndent())
            val created = context.loadResult(path, SaveFormat.JSON)
            assertTrue(created.success, created.message)
            val current = store.execute(model.get(key)).values.single()
            assertEquals(MarykTypeEnum.T3, current.values.original { choice }?.type)
            assertEquals("new parent", current.values.original { details }?.original { value })

            File.writeText(path, """{"details":{"value":"updated parent"},"fixedChoice":["T1(1)","updated scalar"]}""")
            val stale = context.loadResult(path, SaveFormat.JSON)
            assertFalse(stale.success)
            assertTrue("changed since it was read" in stale.message, stale.message)
            assertEquals(current, store.execute(model.get(key)).values.single())

            val updated = context.loadResult(path, SaveFormat.JSON, ifVersion = current.lastVersion)
            assertTrue(updated.success, updated.message)
            val values = store.execute(model.get(key)).values.single().values
            assertEquals("before", values.original { title })
            assertEquals("updated parent", values.original { details }?.original { value })
            assertEquals("preserved child", values.original { details }?.original { this.model }?.original { value })
            assertEquals("updated scalar", values.original { fixedChoice }?.value)
        } finally {
            File.delete(path)
            store.close()
        }
    }

    @Test
    fun rejectsExplicitNullInLoadBeforeApplyingAnyValues() {
        val model = LoadPatchModel
        val key = model.key(model.create { title with "before" }).toString()
        var executeCalled = false
        val store = object : FakeDataStore(dataModelsById = mapOf(1u to model)) {
            override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP {
                executeCalled = true
                error("Invalid input must not reach the store")
            }
        }
        val context = LoadContext(model.Meta.name, model, model.key(key), store)
        val path = "build/tmp/load-context-explicit-null"
        try {
            File.writeText(path, "title: changed\ndetails: null\n")
            val yaml = context.loadResult(path, SaveFormat.YAML)
            assertFalse(yaml.success)
            assertTrue("Field `details` cannot be explicitly null" in yaml.message, yaml.message)

            File.writeText(path, """
                {
                  "key":"$key",
                  "firstVersion":"1",
                  "lastVersion":"1",
                  "isDeleted":false,
                  "values":{"title":"changed","details":{"value":"child","model":null}}
                }
            """.trimIndent())
            val json = context.loadResult(path, SaveFormat.JSON, useMeta = true)
            assertFalse(json.success)
            assertTrue("Field `model` cannot be explicitly null" in json.message, json.message)
            assertFalse(executeCalled)
        } finally {
            File.delete(path)
        }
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

private object LoadPatchModel : RootDataModel<LoadPatchModel>() {
    val title by string(1u)
    val details by embed(2u, required = false, dataModel = { EmbeddedMarykModel })
    val choice by multiType(3u, required = false, typeEnum = MarykTypeEnum, typeIsFinal = false)
    val fixedChoice by multiType(4u, required = false, typeEnum = MarykTypeEnum)
}
