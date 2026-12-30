package maryk.engine

import kotlinx.coroutines.runBlocking
import maryk.DataModel
import maryk.write
import maryk.InvalidRecord
import maryk.contract.Dataset
import maryk.contract.Repository
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.*
import maryk.core.properties.types.numeric.SInt32
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.pairs.with
import maryk.core.query.requests.*
import maryk.core.query.responses.TransactionStatus
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.Values
import maryk.database.*
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.transactionWithRetry
import maryk.sync.Outcome
import java.security.MessageDigest

private class Row<T : Any>(val payload: DataModel<T>) : RootDataModel<Row<T>>(name = payload.Meta.name + "Record") {
    val externalId by string(1u, final = true, unique = true, maxSize = 120u)
    val revision by number(2u, SInt32)
    val body by embed(3u, { payload })
}

private object Receipt : RootDataModel<Receipt>() {
    val token by string(1u, unique = true, final = true)
    val fingerprint by string(2u, final = true)
    val revision by number(3u, SInt32, final = true)
}

private object StreamHead : RootDataModel<StreamHead>() {
    val stream by string(1u, unique = true, final = true)
    val position by number(2u, SInt32)
}

private fun fingerprint(vararg fields: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for (field in fields) digest.update(("${field.length}:" + field).encodeToByteArray())
    return digest.digest().toHexString()
}

class Store private constructor(
    private val rows: Map<Dataset<*, *>, Row<*>>,
    private val db: IsDataStore
) : AutoCloseable {
    companion object {
        /** The factory owns the choice of engine and may register additional classic roots.
         * This adapter assumes ownership of the opened store and closes it on validation failure. */
        fun open(
            datasets: List<Dataset<*, *>>,
            openStore: suspend (Map<UInt, IsRootDataModel>) -> IsDataStore,
        ): Store = runBlocking {
            require(datasets.map { it.id }.distinct().size == datasets.size && datasets.all { it.id >= 10u })
            require(datasets.map { it.mapping.model.Meta.name }.distinct().size == datasets.size) { "Duplicate storage model name" }
            require(datasets.map { it.path }.distinct().size == datasets.size)
            val rows = datasets.associateWith { Row(it.mapping.model) }
            val roots = rows.mapKeys { it.key.id } + mapOf(1u to Receipt, 2u to StreamHead)
            val db = openStore(roots.toMap())
            try {
                require(db.keepAllVersions && db.keepUpdateHistoryIndex) {
                    "A dataset feed requires retained versions and an update history index"
                }
                require(roots.all { (id, model) -> db.dataModelsById[id] === model }) {
                    "A dataset root was missing or replaced"
                }
                Store(rows, db)
            } catch (failure: Throwable) {
                try {
                    db.close()
                } catch (closing: Throwable) {
                    failure.addSuppressed(closing)
                }
                throw failure
            }
        }
    }

    override fun close() = runBlocking { db.close() }

    fun <T : Any> repository(dataset: Dataset<T, *>): Repository<T> = object : Repository<T> {
        // Rows are registered with the exact model owned by their dataset.
        @Suppress("UNCHECKED_CAST")
        private val model = rows.getValue(dataset).also {
            check(it.payload === dataset.mapping.model)
        } as Row<T>
        private val mapping = dataset.mapping

        private suspend fun lookup(key: Key<T>) = db.execute(model.scan(
            where = Equals(model.externalId.ref() with key.value), limit = 1u
        )).values.singleOrNull()

        private fun record(row: ValuesWithMetaData<Row<T>>): Record<T> {
            val values = row.values
            val body = requireNotNull(values { body })
            return Record(Key(requireNotNull(values { externalId })), Revision(requireNotNull(values { revision })),
                mapping.decode(body))
        }

        override fun find(key: Key<T>) = runBlocking { lookup(key)?.let(::record) }

        override fun commit(request: Write<T>, actor: String): Outcome = runBlocking {
            val encoded = try {
                mapping.encode(request.value)
            } catch (e: InvalidRecord) {
                return@runBlocking Outcome.Rejected(e.issues)
            }
            val tokenKey = fingerprint(dataset.id.toString(), actor, request.requestId.value)
            val hash = fingerprint(request.key.value, request.expectedRevision.value.toString(), encoded.write())
            var candidate: Outcome? = null
            val result = db.transactionWithRetry {
                val outcome = applyWrite(request, tokenKey, hash, encoded)
                candidate = outcome
                outcome
            }
            val commit = if (result.commit.status == TransactionStatus.OutcomeUnknown)
                result.transaction.resolveCommit() else result.commit
            check(commit.status == TransactionStatus.Committed) { "Unconfirmed transaction ${commit.status}" }
            checkNotNull(candidate)
        }

        private suspend fun applyWrite(
            request: Write<T>, tokenKey: String, hash: String, payload: Values<T>
        ): Outcome {
            val receipt = db.execute(Receipt.scan(where = Equals(Receipt.token.ref() with tokenKey), limit = 1u))
                .values.singleOrNull()?.values
            if (receipt != null) {
                return Outcome.Processed(if (receipt { fingerprint } == hash)
                    Commit.Accepted(Revision(requireNotNull(receipt { revision })), replay = true) else Commit.ReusedId)
            }
            val previous = lookup(request.key)
            val original = previous?.let(::record)
            val current = original?.revision ?: Revision.New
            if (request.expectedRevision != current) return Outcome.Processed(Commit.Conflict(current))
            val issues = dataset.issues(original?.value, request.value)
            if (issues.isNotEmpty()) return Outcome.Rejected(issues)

            val streamId = dataset.id.toString()
            val head = db.execute(StreamHead.scan(where = Equals(StreamHead.stream.ref() with streamId), limit = 1u))
                .values.singleOrNull()
            val next = Math.addExact(head?.values?.invoke { position } ?: 0, 1)
            if (head == null) {
                check(db.execute(StreamHead.add(StreamHead.create {
                    stream with streamId
                    position with next
                })).statuses.single() is AddSuccess<*>)
            } else {
                check(db.execute(StreamHead.change(head.key.change(
                    Change(StreamHead.position.ref() with next), lastVersion = head.lastVersion
                ))).statuses.single() is ChangeSuccess<*>)
            }
            if (previous == null) {
                check(db.execute(model.add(model.create {
                    externalId with request.key.value
                    revision with next
                    body with payload
                })).statuses.single() is AddSuccess<*>)
            } else {
                check(db.execute(model.change(previous.key.change(
                    Change(model.revision.ref() with next, model.body.ref() with payload),
                    lastVersion = previous.lastVersion
                ))).statuses.single() is ChangeSuccess<*>)
            }
            check(db.execute(Receipt.add(Receipt.create {
                token with tokenKey
                fingerprint with hash
                revision with next
            })).statuses.single() is AddSuccess<*>)
            return Outcome.Processed(Commit.Accepted(Revision(next)))
        }

        override fun changes(after: Cursor): List<Record<T>> = runBlocking {
            val result = mutableListOf<Record<T>>()
            var cursor: UpdateHistoryCursor? = null
            history@ do {
                val page = db.execute(model.scanUpdateHistory(limit = 64u, cursor = cursor))
                for (event in page.updates) {
                    val (key, version) = when (event) {
                        is AdditionUpdate -> event.key to event.version
                        is ChangeUpdate -> event.key to event.version
                        else -> continue
                    }
                    val row = record(db.execute(model.get(key, toVersion = version)).values.single())
                    if (row.revision.value <= after.position) break@history
                    result.add(row)
                }
                cursor = page.nextCursor
            } while (cursor != null)
            result.reversed()
        }
    }
}
