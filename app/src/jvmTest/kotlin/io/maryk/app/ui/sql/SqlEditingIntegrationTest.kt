package io.maryk.app.ui.sql

import kotlinx.coroutines.runBlocking
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.string
import maryk.datastore.memory.InMemoryDataStore
import maryk.sql.MarykSql
import maryk.sql.SqlAccessPath
import maryk.sql.SqlAccessSummary
import maryk.sql.SqlErrorCode
import maryk.sql.SqlExecutionStatus
import maryk.sql.SqlExecutionSummary
import maryk.sql.SqlException
import maryk.sql.SqlOptions
import maryk.sql.SqlType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private object SqlEditingItem : RootDataModel<SqlEditingItem>() {
    val value by string(1u)
}

class SqlEditingIntegrationTest {
    @Test
    fun longValueBlocksKeepUnicodeCharactersIntact() {
        val text = "a".repeat(2047) + "📖" + "b".repeat(4096)
        val blocks = sqlValueBlocks(text)
        assertEquals(text, blocks.joinToString(""))
        assertTrue(blocks.all { it.length <= 2048 && !it.last().isHighSurrogate() })
    }

    @Test
    fun storeAccessDetailsOnlyNameAnIndexWhenTheStoreReportsOne() {
        val access = SqlAccessSummary("Item", SqlAccessPath.INDEX_SCAN, "byValue", 1, 5L)
        assertEquals("Index byValue · 1 request · 5 rows fetched", access.details())
        val unknown = SqlAccessSummary("Item", SqlAccessPath.UNKNOWN_SCAN, null, 2, 1L)
        assertEquals("2 requests · 1 row fetched", unknown.details())
    }

    @Test
    fun executionDetailsDistinguishSmallBuffersAndIncludeTheSnapshot() {
        val summary = SqlExecutionSummary(
            status = SqlExecutionStatus.SUCCEEDED,
            fetchedRows = 10,
            returnedRows = 1,
            storeRequests = 1,
            expressionSteps = 1,
            peakBufferedBytes = 512,
            snapshotVersion = 42uL,
        )
        assertEquals(
            "Succeeded · 1 request · 10 fetched · 1 step · 512 B peak buffer · version 42",
            sqlExecutionDetails(summary),
        )
    }

    @Test fun selfJoinCompletionsPassSqlBinding() = runBlocking {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlEditingItem))
        try {
            val sql = MarykSql.create(store, options = SqlOptions(allowTableScan = true))
            val template = selectedModelQuery(sql.catalog.tables.single())
            assertEquals(listOf("__key", "__version", "value"), sql.prepare(template).columns.map { it.name })
            assertEquals("LIMIT 100", template.lineSequence().last())
            val text = "SELECT val FROM SqlEditingItem a JOIN SqlEditingItem b ON a.__key = b.__key"
            assertEquals(SqlErrorCode.BINDING, assertFailsWith<SqlException> {
                sql.prepare(text.replace("SELECT val", "SELECT value"))
            }.code)
            val completions = sqlCompletions(text, "SELECT val".length, sql.catalog).filter { it.label == "value" }
            assertEquals(2, completions.size)
            for (completion in completions) {
                val completed = applySqlCompletion(text, completion).first
                assertEquals(SqlType.TEXT, sql.prepare(completed).columns.single().type, completed)
            }
        } finally {
            store.close()
        }
    }
}
