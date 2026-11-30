package maryk.sql

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import maryk.core.models.IsRootDataModel
import maryk.core.query.requests.IsFetchRequest
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.requests.add
import maryk.core.query.responses.AtomicStatus
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.TransactionResponse
import maryk.datastore.memory.InMemoryDataStore
import maryk.datastore.shared.AtomicDataStore
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.TransactionalDataStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class SqlSubmissionOwnershipTest {
    @Test
    fun autocommitOwnsParametersBeforeOpeningTransaction() = sqlTest {
        val gate = ReadGate()
        withSql(beforeTransaction = { if (!it.commit && it.requests.isEmpty()) gate.pause() }) { sql ->
            coroutineScope {
                val parameters = mutableListOf<SqlValue>(SqlValue.Text("original"))
                val write = async { sql.execute("INSERT INTO items (id, category) VALUES (2, ?) RETURNING category", parameters) }
                gate.entered.await()
                parameters[0] = SqlValue.Text("changed")
                gate.resume.complete(Unit)
                val result = write.await()
                assertEquals(AtomicStatus.Committed, result.response.status)
                assertEquals(SqlValue.Text("original"), result.returning.single().rows.single()[0])
                assertEquals(SqlValue.Text("original"), sql.query("SELECT category FROM items WHERE id = 2").rows.single()[0])
            }
        }
    }

    @Test
    fun queuedTransactionCallsOwnTheirParametersBeforeWaitingForTheLock() = sqlTest {
        val gate = ReadGate()
        withSql(beforeTransaction = { if (it.requests.lastOrNull() is IsFetchRequest<*, *>) gate.pause() }) { sql ->
            val tx = sql.beginTransaction()
            try {
                coroutineScope {
                    val holder = async { tx.query("SELECT id FROM items WHERE id = 1") }
                    gate.entered.await()
                    val parameters = mutableListOf<SqlValue>(SqlValue.Text("original"))
                    val query = async(start = CoroutineStart.UNDISPATCHED) { tx.query("SELECT ?", parameters) }
                    val write = async(start = CoroutineStart.UNDISPATCHED) {
                        tx.execute("INSERT INTO items (id, category) VALUES (2, ?) RETURNING category", parameters)
                    }
                    parameters[0] = SqlValue.Text("changed")
                    gate.resume.complete(Unit)
                    holder.await()
                    assertEquals(SqlValue.Text("original"), query.await().rows.single()[0])
                    assertEquals(SqlValue.Text("original"), write.await().returning.single().rows.single()[0])
                }
            } finally {
                tx.rollback()
            }
        }
    }

    @Test
    fun queuedSessionCallsOwnTheirParametersBeforeWaitingForTheLock() = sqlTest {
        val gate = ReadGate()
        withSql(beforeRead = gate::pause) { sql ->
            val session = sql.session()
            try {
                coroutineScope {
                    val holder = async { session.execute("SELECT id FROM items WHERE id = 1") }
                    gate.entered.await()
                    val parameters = mutableListOf<SqlValue>(SqlValue.Text("original"))
                    val query = async(start = CoroutineStart.UNDISPATCHED) { session.execute("SELECT ?", parameters) }
                    val write = async(start = CoroutineStart.UNDISPATCHED) {
                        session.execute("INSERT INTO items (id, category) VALUES (2, ?) RETURNING category", parameters)
                    }
                    parameters[0] = SqlValue.Text("changed")
                    gate.resume.complete(Unit)
                    holder.await()
                    assertEquals(SqlValue.Text("original"), assertIs<SqlSessionResult.Query>(query.await()).result.rows.single()[0])
                    assertEquals(SqlValue.Text("original"), assertIs<SqlSessionResult.Mutation>(write.await()).result.returning.single().rows.single()[0])
                }
            } finally {
                session.close()
            }
        }
    }

    @Test
    fun batchOwnsStatementAndParameterListsBeforeTheFirstPlanningRead() = sqlTest {
        val gate = ReadGate()
        withSql(beforeRead = gate::pause) { sql ->
            coroutineScope {
                val second = "INSERT INTO items (id, category) VALUES (3, ?) RETURNING category"
                val thirdParameters = mutableListOf<SqlValue>(SqlValue.Text("third"))
                val statements = mutableListOf(
                    SqlWriteStatement("INSERT INTO items (id, category) SELECT 2, category FROM items WHERE id = 1 RETURNING category"),
                    SqlWriteStatement(second, listOf(SqlValue.Text("second"))),
                    SqlWriteStatement("INSERT INTO items (id, category) VALUES (4, ?) RETURNING category", thirdParameters),
                )
                val write = async { sql.prepareAtomic("owned-batch", statements).execute() }
                gate.entered.await()
                statements[1] = SqlWriteStatement(second, listOf(SqlValue.Text("replaced")))
                thirdParameters[0] = SqlValue.Text("changed")
                gate.resume.complete(Unit)
                val result = write.await()
                assertEquals(AtomicStatus.Committed, result.response.status)
                val expected = listOf("seed", "second", "third").map { SqlValue.Text(it) }
                assertEquals(expected, result.returning.map { it.rows.single()[0] })
                assertEquals(expected, sql.query("SELECT category FROM items WHERE id > 1 ORDER BY id").rows.map { it[0] })
            }
        }
    }

    private class ReadGate {
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()

        suspend fun pause() {
            if (entered.complete(Unit)) resume.await()
        }
    }

    private suspend fun withSql(
        beforeTransaction: suspend (TransactionRequest) -> Unit = {},
        beforeRead: suspend () -> Unit = {},
        block: suspend (MarykSql) -> Unit,
    ) {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            store.execute(SqlTestModel.add(SqlTestModel.create { id with 1uL; category with "seed" }))
            val transport = object : IsDataStore by store, TransactionalDataStore, AtomicDataStore by store {
                override val transactionCapabilities = store.transactionCapabilities
                override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
                    beforeTransaction(request)
                    return store.executeTransaction(request)
                }

                override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP {
                    if (request is IsFetchRequest<*, *>) beforeRead()
                    return store.execute(request)
                }
            }
            block(MarykSql.create(transport, SqlCatalog(listOf(SqlTable("items", SqlTestModel))), SqlOptions(allowTableScan = true)))
        } finally {
            store.close()
        }
    }
}
