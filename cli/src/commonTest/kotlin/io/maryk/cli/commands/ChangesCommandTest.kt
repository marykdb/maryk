package io.maryk.cli.commands

import io.maryk.cli.CliEnvironment
import io.maryk.cli.CliState
import io.maryk.cli.DirectoryResolution
import io.maryk.cli.RocksDbStoreConnection
import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.core.query.changes.Change
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.pairs.with
import maryk.core.query.requests.GetChangesRequest
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.responses.ChangesResponse
import maryk.core.query.responses.IsResponse
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ChangesCommandTest {
    private val environment = object : CliEnvironment {
        override fun resolveDirectory(path: String): DirectoryResolution = DirectoryResolution.Success(path)
    }

    @Test
    fun rejectsInvalidHistoryLimitsAndRangesAsCommandErrors() {
        val model = SimpleMarykModel
        val key = model.key(model.create { value with "hello" })
        val store = object : FakeDataStore(dataModelsById = mapOf(1u to model)) {
            override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(
                request: RQ,
            ): RP = error("Invalid history options should be rejected before datastore access.")
        }
        val state = CliState().apply { replaceConnection(RocksDbStoreConnection("/data/store", store)) }
        val registry = CommandRegistry(state, environment).register(ChangesCommand())

        for ((flags, expected) in listOf(
            listOf("--limit", "0") to "at least 1",
            listOf("--limit=1001") to "maximum 1000",
            listOf("--from-version", "12", "--to-version=11") to "must not exceed",
            listOf("--from-version", "2", "--from-version=1") to "Provide only one",
            listOf("--limit", "1", "--limit=2") to "Provide only one",
        )) {
            val result = registry.execute("changes", listOf(model.Meta.name, key.toString()) + flags)
            assertTrue(result.isError, flags.toString())
            assertTrue(result.lines.single().startsWith("Changes failed: "), flags.toString())
            assertTrue(expected in result.lines.single(), result.lines.single())
        }
    }

    @Test
    fun reportsDataStoreFailure() {
        val values = SimpleMarykModel.create {
            value with "hello"
        }
        val key = SimpleMarykModel.key(values)
        val store = object : FakeDataStore(
            dataModelsById = mapOf(1u to SimpleMarykModel),
        ) {
            override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(
                request: RQ,
            ): RP {
                throw IllegalStateException("boom")
            }
        }
        val state = CliState().apply {
            replaceConnection(RocksDbStoreConnection("/data/store", store))
        }

        val result = ChangesCommand().execute(
            CommandContext(CommandRegistry(state, environment), state, environment),
            listOf("SimpleMarykModel", key.toString()),
        )

        assertTrue(result.isError)
        assertEquals(listOf("Changes failed: boom"), result.lines)
    }

    @Test
    fun returnsChangesYaml() {
        val values = SimpleMarykModel.create {
            value with "hello"
        }
        val key = SimpleMarykModel.key(values)

        var captured: GetChangesRequest<IsRootDataModel>? = null
        val store = object : FakeDataStore(
            dataModelsById = mapOf(1u to SimpleMarykModel),
        ) {
            @Suppress("UNCHECKED_CAST")
            override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(
                request: RQ,
            ): RP {
                val getRequest = request as GetChangesRequest<DM>
                captured = getRequest as GetChangesRequest<IsRootDataModel>
                val changes = listOf(
                    VersionedChanges(
                        version = 1uL,
                        changes = listOf(ObjectCreate, Change(SimpleMarykModel.ref { value } with "hello"))
                    )
                )
                val response = ChangesResponse(
                    dataModel = getRequest.dataModel,
                    changes = listOf(
                        maryk.core.query.changes.DataObjectVersionedChange(
                            key = key,
                            changes = changes,
                        )
                    )
                )
                return response as RP
            }
        }
        val state = CliState().apply {
            replaceConnection(RocksDbStoreConnection("/data/store", store))
        }

        val result = ChangesCommand().execute(
            CommandContext(CommandRegistry(state, environment), state, environment),
            listOf("SimpleMarykModel", key.toString()),
        )

        val request = assertNotNull(captured)
        assertEquals(key, request.keys.single())
        assertFalse(result.isError)
        assertTrue(result.lines.any { it.contains("----- Changes -----") })
        assertTrue(result.lines.any { it.contains("changes:") })
    }
}
