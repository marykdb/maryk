package maryk.sql

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import maryk.core.exceptions.RequestException
import maryk.core.exceptions.StorageException
import maryk.core.models.IsRootDataModel
import maryk.core.models.graph
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.filters.IsFilter
import maryk.core.query.orders.IsOrder
import maryk.core.query.orders.Order
import maryk.core.query.orders.Orders
import maryk.core.query.orders.ascending
import maryk.core.query.orders.descending
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.definitions.IsComparableDefinition
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.properties.types.Bytes
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.FetchByTableScan
import maryk.core.query.requests.IsFetchRequest
import maryk.core.query.requests.ScanCursor
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.ValuesResponse
import maryk.datastore.shared.ScanType.IndexScan
import maryk.datastore.shared.Transaction
import maryk.datastore.shared.TransactionException
import maryk.datastore.shared.beginTransaction
import maryk.datastore.shared.captureSnapshotVersion
import maryk.datastore.shared.supportsSnapshotVersion
import maryk.datastore.shared.currentTransaction
import maryk.datastore.shared.orderToScanType
import maryk.datastore.shared.transactionCapabilities
import maryk.sql.syntax.LiteralKind
import maryk.sql.syntax.SqlExpr
import maryk.sql.syntax.SqlJoinType
import maryk.sql.syntax.SqlOrder
import maryk.sql.syntax.SqlSetOperator

private enum class QueryOutput { VALUES, EXISTS, ROW_COUNT }

/** All nested relations share one cache, consistency boundary and execution budget. */
internal class SqlRuntime(
    private val sql: MarykSql,
    private val parameters: List<SqlValue>,
    private val readOptions: SqlReadOptions,
    private val budget: SqlBudget,
    private val allowCutoffWithoutSnapshot: Boolean = false,
) {
    private val cache = mutableMapOf<BoundQuery, SqlSubqueryRows>()
    private val existenceCache = mutableMapOf<BoundQuery, Boolean>()
    private var snapshotCaptured = false
    private var ownedSnapshot: Transaction? = null

    private fun evaluator(plan: BoundQuery, outerRow: InputRow = emptyMap()) = SqlEvaluator(plan, parameters, budget,
        subquery = { child, row -> subqueryRows(child, row) }, exists = { child, row -> exists(child, row) }, outerRow = outerRow)

    private suspend fun subqueryRows(plan: BoundQuery, outerRow: InputRow): SqlSubqueryRows {
        if (plan.externalColumns.isEmpty()) return materialize(plan)
        val memory = SqlMemory(budget)
        val rows = mutableListOf<List<SqlValue>>()
        try {
            produce(plan, outerRow = outerRow) { values -> memory.retain(64L + values.sumOf(::valueBytes)); rows += values; true }
            return SqlSubqueryRows(rows, memory::close)
        } catch (error: Throwable) { memory.close(); throw error }
    }

    suspend fun execute(plan: BoundQuery, emit: suspend (List<SqlValue>) -> Unit) {
        try {
            produce(plan) { values -> budget.returned(); emit(values); true }
        } finally {
            ownedSnapshot?.let { withContext(NonCancellable) { it.rollback() } }
        }
    }

    private fun childOutput(output: QueryOutput, discardProjection: Boolean, offset: Long): QueryOutput = when {
        !discardProjection -> QueryOutput.VALUES
        output == QueryOutput.ROW_COUNT || offset > 0L -> QueryOutput.ROW_COUNT
        else -> QueryOutput.EXISTS
    }

    private fun inputs(plan: BoundQuery, discardProjection: Boolean, discardOrdering: Boolean): List<CatalogColumn> {
        // With the full projection every local reference is already present in
        // the bound plan. EXISTS may skip SELECT and ORDER BY (and their reads).
        if (!discardProjection && !discardOrdering && plan.subqueries.isEmpty()) return plan.inputs
        val needed = linkedSetOf<CatalogColumn>()
        fun visit(expression: SqlExpr) {
            if (expression is SqlExpr.Column) plan.references[expression]?.let(needed::add)
            plan.subqueries[expression]?.externalColumns?.filterTo(needed) { column -> plan.sources.any { it.id == column.sourceId } }
            children(expression).forEach(::visit)
        }
        val query = plan.query
        query.groupBy.forEach(::visit)
        query.where?.let(::visit)
        query.having?.let(::visit)
        plan.joins.forEach { it.condition?.let(::visit) }
        plan.sources.forEach { it.unnest?.let(::visit) }
        if (!discardProjection) {
            query.select.forEach { visit(it.expression) }
            query.values?.forEach { it.forEach(::visit) }
        }
        if (!discardOrdering) query.orderBy.forEach { visit(it.expression) }
        return needed.toList()
    }

    private suspend fun <DM : IsRootDataModel, RP : ValuesResponse<DM>> fetch(request: IsFetchRequest<DM, RP>): RP {
        val store = sql.dataStore
        ownedSnapshot?.let { return it.snapshotFetch(request) }
        if (store is SqlTransactionStore && store.snapshotOnly) return store.executeCommittedRead(request)
        if (readOptions.consistency != SqlConsistency.Current) {
            if (store is SqlTransactionStore) return store.executeCommittedRead(request)
            currentTransaction(store)?.let { return it.executeCommittedRead(request) }
        }
        return store.execute(request)
    }

    private suspend fun snapshot() {
        if (snapshotCaptured) return
        snapshotCaptured = true
        budget.snapshotVersion = try {
            val store = sql.dataStore
            // A cutoff alone cannot prevent hard deletion or history replay below the cutoff.
            // Bind the revision before reserving the cutoff, once per entire query, including joins.
            if (readOptions.consistency != SqlConsistency.Current && store.keepAllVersions &&
                (store.supportsSnapshotVersion || allowCutoffWithoutSnapshot) && store.transactionCapabilities != null &&
                store !is SqlTransactionStore && currentTransaction(store) == null
            ) {
                budget.request()
                ownedSnapshot = store.beginTransaction(readOnly = true)
            }
            when (val consistency = readOptions.consistency) {
                SqlConsistency.Current -> null
                SqlConsistency.Snapshot -> {
                    budget.request()
                    val boundary = store.captureSnapshotVersion()
                    if (boundary == 0uL) throw SqlException(SqlErrorCode.CONSISTENCY, "The store snapshot has no inclusive read version")
                    boundary - 1uL
                }
                is SqlConsistency.AtVersion -> {
                    if (!allowCutoffWithoutSnapshot || store.supportsSnapshotVersion || !store.keepAllVersions) {
                        budget.request()
                        val boundary = store.captureSnapshotVersion()
                        if (consistency.version >= boundary) throw SqlException(SqlErrorCode.CONSISTENCY, "Requested version is outside the authoritative store snapshot")
                    }
                    consistency.version
                }
            }
        } catch (error: TransactionException) {
            throw error.asSnapshotError()
        } catch (error: RequestException) {
            throw SqlException(SqlErrorCode.CONSISTENCY, error.message ?: "Historical reads are unavailable", cause = error)
        }
    }

    private suspend fun materialize(plan: BoundQuery): SqlSubqueryRows {
        cache[plan]?.let { return it }
        val rows = mutableListOf<List<SqlValue>>()
        produce(plan) { values ->
            budget.retain(64L + values.sumOf(::valueBytes))
            rows += values
            true
        }
        return SqlSubqueryRows(rows).also { cache[plan] = it }
    }

    private suspend fun exists(plan: BoundQuery, outerRow: InputRow = emptyMap()): Boolean {
        val correlated = plan.externalColumns.isNotEmpty()
        if (!correlated) existenceCache[plan]?.let { return it }
        var found = false
        produce(plan, QueryOutput.EXISTS, outerRow) { found = true; false }
        if (!correlated) existenceCache[plan] = found
        return found
    }

    private suspend fun produce(plan: BoundQuery, output: QueryOutput = QueryOutput.VALUES, outerRow: InputRow = emptyMap(), emit: suspend (List<SqlValue>) -> Boolean): Boolean {
        val query = plan.query
        val evaluator = evaluator(plan, outerRow)
        val limit = query.limit?.let { nonNegative(evaluator.eval(it), "LIMIT") } ?: Long.MAX_VALUE
        val offset = query.offset?.let { nonNegative(evaluator.eval(it), "OFFSET") } ?: 0L
        if (limit == 0L) return true
        val discardProjection = output != QueryOutput.VALUES && (!query.distinct || output == QueryOutput.EXISTS && offset == 0L)
        val childOutput = childOutput(output, discardProjection, offset)
        val distinct = query.distinct && !discardProjection
        val orderBy = if (output != QueryOutput.VALUES || nativeSqlOrder(plan, readOptions.filterSoftDeleted) != null) emptyList() else query.orderBy
        val inputs = inputs(plan, discardProjection, output != QueryOutput.VALUES)
        // The binder points aliases and ordinals at the selected expression.
        // Re-evaluating it can issue a second correlated read for each row.
        val orderSlots = IntArray(orderBy.size) { i ->
            val expression = orderBy[i].expression
            if (query.select.isEmpty() && expression is SqlExpr.Column) plan.references[expression]?.outputIndex ?: -1
            else query.select.indexOfFirst { it.expression === expression }
        }
        val emptyProjection = if (discardProjection) List(plan.columns.size) { SqlValue.Null } else emptyList()
        val memory = SqlMemory(budget)
        val windows = mutableListOf<SqlExpr.Window>()
        fun findWindows(expression: SqlExpr) {
            if (expression is SqlExpr.Window) windows += expression else children(expression).forEach(::findWindows)
        }
        if (!discardProjection) query.select.forEach { findWindows(it.expression) }
        orderBy.forEachIndexed { i, order -> if (orderSlots[i] < 0) findWindows(order.expression) }
        val aggregateCalls = streamingAggregateCalls(plan, orderBy, discardProjection)
        val aggregateGroups = linkedMapOf<Any, Pair<InputRow, List<SqlAggregateState>>>()
        fun newGroup(row: InputRow): Pair<InputRow, List<SqlAggregateState>> {
            if (aggregateGroups.size >= sql.options.maxGroups) budget.exceeded("groups", sql.options.maxGroups.toLong(), aggregateGroups.size.toLong() + 1)
            memory.retain(128L + row.values.sumOf(::valueBytes))
            val calls = aggregateCalls.orEmpty()
            val states = if (calls.size == 1) listOf(SqlAggregateState(calls[0], evaluator, budget))
                else calls.map { SqlAggregateState(it, evaluator, budget) }
            return row to states
        }
        if (aggregateCalls != null && query.groupBy.isEmpty()) aggregateGroups[Unit] = newGroup(emptyMap())
        try {
            val retained = mutableListOf<InputRow>()
            val outputs = mutableListOf<OutputRow>()
            val blocking = plan.aggregate || orderBy.isNotEmpty() || distinct
            var passed = 0L
            var produced = 0L
            var downstream = true
            var sequence = 0L
            val topCount = if (orderBy.isNotEmpty() && !distinct && limit != Long.MAX_VALUE && offset <= Int.MAX_VALUE.toLong() - limit) (offset + limit).toInt() else null
            val top = topCount?.let { SqlTopRows(it, orderBy, budget, memory) }
            suspend fun deliver(values: List<SqlValue>): Boolean {
                budget.step()
                if (passed++ < offset) return true
                if (produced >= limit) return false
                produced++
                downstream = emit(values)
                return downstream && produced < limit
            }
            // Most projections already have their output types. Never mutate a row
            // shared by a cached relation when a set operation needs numeric widening.
            fun normalize(values: List<SqlValue>): List<SqlValue> {
                var converted: MutableList<SqlValue>? = null
                for (i in values.indices) {
                    val value = values[i]
                    val result = coerceSqlValue(value, plan.columns[i].type)
                    if (result !== value) {
                        if (converted == null) converted = values.toMutableList()
                        converted[i] = result
                    }
                }
                return converted ?: values
            }
            suspend fun emitProjection(values: List<SqlValue>, row: InputRow, group: List<InputRow>? = null): Boolean {
                if (!blocking) return deliver(values)
                val order = if (orderBy.isEmpty()) emptyList() else if (orderBy.size == 1) {
                    val slot = orderSlots[0]
                    if (slot == 0 && values.size == 1) values
                    else listOf(if (slot >= 0) values[slot] else evaluator.eval(orderBy[0].expression, row, group))
                } else orderBy.mapIndexed { i, order ->
                    val slot = orderSlots[i]
                    if (slot >= 0) values[slot] else evaluator.eval(order.expression, row, group)
                }
                val outputRow = OutputRow(values, order, sequence++)
                if (top != null) top.add(outputRow) else {
                    memory.retain(outputRow.bytes)
                    outputs += outputRow
                }
                return true
            }
            suspend fun project(row: InputRow, group: List<InputRow>? = null): Boolean {
                val values = when {
                    discardProjection -> emptyProjection
                    query.select.size == 1 -> listOf(evaluator.eval(query.select[0].expression, row, group))
                    else -> query.select.map { evaluator.eval(it.expression, row, group) }
                }
                return emitProjection(normalize(values), row, group)
            }
            when {
                query.values != null || plan.setOperands != null || plan.body != null -> {
                    val orderInputs = if (orderSlots.any { it < 0 }) {
                        val outputId = plan.sources.single().id
                        inputs.filter { it.sourceId == outputId }
                    } else emptyList()
                    suspend fun accept(values: List<SqlValue>): Boolean {
                        val normalized = normalize(values)
                        val row = orderInputs.inputRow { normalized[it.outputIndex!!] }
                        return emitProjection(normalized, row)
                    }
                    if (plan.body != null) {
                        produce(plan.body, childOutput, outerRow) { values -> accept(values) }
                    } else if (query.values != null) {
                        for (expressions in query.values) {
                            budget.step()
                            if (!accept(if (discardProjection) emptyProjection else expressions.map { evaluator.eval(it) })) break
                        }
                    } else {
                        val operands = plan.setOperands!!
                        val operation = query.setOperation!!
                        if (operation.operator == SqlSetOperator.UNION && operation.all) {
                            var keepReading = true
                            produce(operands.first, childOutput, outerRow) { values -> accept(values).also { keepReading = it } }
                            if (keepReading) produce(operands.second, childOutput, outerRow) { values -> accept(values) }
                        } else {
                            val leftResult = subqueryRows(operands.first, outerRow)
                            try {
                                val rightResult = subqueryRows(operands.second, outerRow)
                                try {
                                    val left = leftResult.values
                                    val right = rightResult.values
                                    val counts = mutableMapOf<Any, Int>()
                                    val seen = mutableSetOf<Any>()
                                    if (operation.operator != SqlSetOperator.UNION) for (values in right) {
                                        budget.step()
                                        val key = values.sqlRowKey()
                                        if (key !in counts) memory.retain(64L + values.sumOf(::valueBytes))
                                        counts[key] = (counts[key] ?: 0) + 1
                                    }
                                    suspend fun setRow(values: List<SqlValue>): Boolean {
                                        budget.step()
                                        val key = values.sqlRowKey()
                                        val count = counts[key] ?: 0
                                        val include = when (operation.operator) {
                                            SqlSetOperator.UNION -> true
                                            SqlSetOperator.INTERSECT -> count > 0
                                            SqlSetOperator.EXCEPT -> count == 0
                                        }
                                        if (operation.all && count > 0) counts[key] = count - 1
                                        if (!include) return true
                                        if (!operation.all) {
                                            if (!seen.add(key)) return true
                                            memory.retain(64L + values.sumOf(::valueBytes))
                                        }
                                        return accept(values)
                                    }
                                    var more = true
                                    for (values in left) if (!setRow(values)) { more = false; break }
                                    if (more && operation.operator == SqlSetOperator.UNION) for (values in right) if (!setRow(values)) break
                                } finally { rightResult.close() }
                            } finally { leftResult.close() }
                        }
                    }
                }
                else -> {
                    suspend fun consume(row: InputRow): Boolean {
                        budget.step()
                        if (query.where != null && evaluator.eval(query.where, row).truth() != true) return true
                        if (windows.isNotEmpty()) {
                            memory.retain(128L + row.values.sumOf(::valueBytes)); retained += row
                            return true
                        }
                        if (plan.aggregate) {
                            if (aggregateCalls != null) {
                                val key = when (query.groupBy.size) {
                                    0 -> Unit
                                    1 -> sqlKey(evaluator.eval(query.groupBy.single(), row))
                                    else -> query.groupBy.map { evaluator.eval(it, row) }.sqlRowKey()
                                }
                                val group = aggregateGroups.getOrPut(key) { newGroup(row) }
                                val states = group.second
                                for (i in states.indices) states[i].add(row)
                            } else {
                                memory.retain(128L + row.values.sumOf(::valueBytes))
                                retained += row
                            }
                            return true
                        }
                        return project(row)
                    }
                    if (!rejectsRowsWithoutEvaluation(query.where)) {
                        if (plan.sources.isEmpty()) consume(emptyMap()) else joinRows(plan, inputs, evaluator, ::consume)
                    }
                    if (windows.isNotEmpty()) {
                        evaluator.windowResults = calculateWindows(windows.distinct(), retained, evaluator, budget, memory)
                        for ((index, row) in retained.withIndex()) {
                            evaluator.windowRow = index
                            if (!project(row)) break
                        }
                        evaluator.windowResults = emptyMap()
                    } else if (plan.aggregate) {
                        suspend fun projectGroup(group: List<InputRow>) {
                            val row = group.firstOrNull().orEmpty()
                            if (query.having != null && evaluator.eval(query.having, row, group).truth() != true) return
                            project(row, group)
                        }
                        if (aggregateCalls != null) {
                            val results = HashMap<SqlExpr.Call, SqlValue>(aggregateCalls.size)
                            evaluator.aggregateResults = results
                            for ((row, states) in aggregateGroups.values) {
                                for (index in aggregateCalls.indices) {
                                    results[aggregateCalls[index]] = states[index].result()
                                }
                                if (query.having == null || evaluator.eval(query.having, row).truth() == true) {
                                    project(row)
                                }
                            }
                            evaluator.aggregateResults = null
                        } else if (query.groupBy.isEmpty()) projectGroup(retained) else {
                            val groups = linkedMapOf<Any, MutableList<InputRow>>()
                            for (row in retained) {
                                budget.step()
                                val values = query.groupBy.map { evaluator.eval(it, row) }
                                val key = values.sqlRowKey()
                                val group = groups.getOrPut(key) {
                                    if (groups.size >= sql.options.maxGroups) budget.exceeded("groups", sql.options.maxGroups.toLong(), groups.size.toLong() + 1)
                                    memory.retain(96L + values.sumOf(::valueBytes))
                                    mutableListOf()
                                }
                                memory.retain(8L)
                                group += row
                            }
                            for (group in groups.values) projectGroup(group)
                        }
                    }
                }
            }
            if (!blocking) return downstream
            var result = top?.rows ?: outputs
            if (distinct) {
                val seen = mutableSetOf<Any>()
                val unique = mutableListOf<OutputRow>()
                for (row in result) {
                    budget.step()
                    if (seen.add(row.values.sqlRowKey())) {
                        memory.retain(64L + row.values.sumOf(::valueBytes))
                        unique += row
                    }
                }
                result = unique
            }
            if (orderBy.isNotEmpty()) sqlStableSort(result, budget) { a, b -> compareRows(a, b, orderBy) }
            for (row in result) if (!deliver(row.values)) break
            return downstream
        } finally {
            aggregateGroups.values.forEach { (_, states) -> states.forEach { it.close() } }
            memory.close()
        }
    }

    private suspend fun sourceRows(
        plan: BoundQuery, source: BoundSource, requiredInputs: List<CatalogColumn>, evaluator: SqlEvaluator,
        lookupKeys: List<SqlValue.Key>? = null, emit: suspend (InputRow) -> Boolean,
    ): Boolean {
        val inputs = requiredInputs.filter { it.sourceId == source.id }
        if (source.unnest != null) {
            for (row in collectionRows(inputs, evaluator.eval(source.unnest))) { budget.step(); if (!emit(row)) return false }
            return true
        }
        val relation = source.relation
        if (relation != null) {
            val result = subqueryRows(relation, evaluator.outerRow)
            try {
                for (values in result.values) {
                    budget.step()
                    if (!emit(inputs.inputRow { values[it.outputIndex!!] })) return false
                }
                return true
            } finally { result.close() }
        }
        val table = source.table!!
        val rootIndices = inputs.mapNotNull { it.indices.firstOrNull() }.distinct()
        // Some stores derive metadata's effective lastVersion from the selected values. Fetch the
        // whole record whenever SQL needs __version, so an optimistic write guard never receives
        // a version from a partial projection.
        val select = if (inputs.any { it.isVersion }) null else table.model.graph { rootIndices.map { this[it]!! } }
        val access = plan.access
        val where = access.filter(evaluator)
        if (lookupKeys != null || access.keyExpressions != null) {
            val keys = linkedSetOf<Key<IsRootDataModel>>()
            val memory = SqlMemory(budget)
            try {
                val binding = source.columns.single { it.isKey && it.outputIndex == null }
                fun addKey(value: SqlValue) {
                    if (value == SqlValue.Null) return
                    val key = domainValue(value, binding, SqlErrorCode.TYPE) as SqlValue.Key
                    if (keys.add(Key(key.value.bytes))) memory.retain(64L + key.value.size)
                }
                if (lookupKeys != null) {
                    for (key in lookupKeys) { budget.step(); addKey(key) }
                } else {
                    for (expression in access.keyExpressions!!) addKey(evaluator.eval(expression))
                }
                for (batch in keys.asSequence().chunked(sql.options.pageSize)) {
                    budget.checkpoint()
                    snapshot()
                    budget.request()
                    val page = fetch(table.model.get(*batch.toTypedArray(), select = select, where = where, toVersion = budget.snapshotVersion, filterSoftDeleted = readOptions.filterSoftDeleted))
                    budget.fetched(page.values.size)
                    budget.accessed("${table.schema}.${table.name}", SqlAccessPath.GET, null, page.values.size)
                    if (!emitRecords(page.values, inputs, emit)) return false
                }
                return true
            } finally { memory.close() }
        }
        val order = nativeSqlOrder(plan, readOptions.filterSoftDeleted)
        if (plan.query.where is SqlExpr.In && (order == null || order == Order.ascending || order == Order.descending)) {
            val candidates = uniqueTextKeys(plan, table, evaluator)
            if (candidates != null) {
                if (order == Order.descending) candidates.reverse()
                return sourceRows(plan, source, requiredInputs, evaluator, candidates, emit)
            }
        }
        if (!sql.options.allowTableScan && where == null && (order == null || order is Order && order.propertyReference == null)) {
            throw SqlException(SqlErrorCode.UNSUPPORTED, "This query requires a table scan; enable SqlOptions.allowTableScan with appropriate budgets")
        }
        var cursor: ScanCursor? = null
        do {
            budget.checkpoint()
            snapshot()
            budget.request()
            val page = try {
                fetch(table.model.scan(select = select, where = where, order = order, limit = sql.options.pageSize.toUInt(), cursor = cursor,
                    toVersion = budget.snapshotVersion, filterSoftDeleted = readOptions.filterSoftDeleted, allowTableScan = sql.options.allowTableScan))
            } catch (error: StorageException) {
                if (!sql.options.allowTableScan && error.message?.contains("minimum key scan bytes") == true) throw SqlException(SqlErrorCode.UNSUPPORTED, "No fitting indexed/key access path; table scans are disabled", cause = error)
                throw error
            }
            budget.fetched(page.values.size)
            val fetch = page.dataFetchType
            budget.accessed("${table.schema}.${table.name}", when (fetch) {
                is FetchByIndexScan -> SqlAccessPath.INDEX_SCAN
                is FetchByTableScan -> SqlAccessPath.TABLE_SCAN
                else -> SqlAccessPath.UNKNOWN_SCAN
            }, (fetch as? FetchByIndexScan)?.index?.let { Bytes(it).toString() }, page.values.size)
            if (!emitRecords(page.values, inputs, emit)) return false
            cursor = page.nextCursor
        } while (cursor != null)
        return true
    }

    // A native equality lookup can resolve a live unique text claim without
    // scanning the table. Preserve key order and let the usual GET path
    // recheck the SQL predicate, including duplicates and NULL semantics.
    private suspend fun uniqueTextKeys(
        plan: BoundQuery, table: SqlTable, evaluator: SqlEvaluator,
    ): MutableList<SqlValue.Key>? {
        val predicate = plan.query.where as? SqlExpr.In ?: return null
        if (predicate.negated || plan.sources.size != 1 || !readOptions.filterSoftDeleted ||
            sql.dataStore is SqlTransactionStore || predicate.values.size !in 1..128) return null
        val column = plan.references[predicate.operand as? SqlExpr.Column ?: return null] ?: return null
        if (column.sourceId != plan.sources.single().id || column.column.type != SqlType.TEXT ||
            column.indices.size != 1 || (column.wrapper?.definition as? IsComparableDefinition<*, *>)?.unique != true) return null
        val size = predicate.values.size
        val keyBytes = 64L + table.model.Meta.keyByteSize
        if (currentTransaction(sql.dataStore) != null) return null
        // For a large list a single projected page can resolve many claims
        // together on a small table or on clustered data. Probe only misses.
        val prefix = if (sql.options.allowTableScan && size >= 16) minOf(sql.options.pageSize, size * 2) else 0
        if (size + (size - 1) / sql.options.pageSize + 1 + (if (prefix > 0) 1 else 0) > sql.options.maxRequests - budget.requests ||
            2L * size + prefix > sql.options.maxFetchedRows - budget.fetched ||
            size * (keyBytes + 128) > sql.options.maxBufferedBytes - budget.retainedBytes) return null
        val filters = linkedMapOf<String, IsFilter>()
        for (term in predicate.values) {
            val value = when (term) {
                is SqlExpr.Literal -> plan.literals[term]
                is SqlExpr.Parameter -> parameters[term.index]
                else -> return null
            }
            if (value == SqlValue.Null) continue
            if (value !is SqlValue.Text) return null
            if (value.value in filters) continue
            val access = NativeAccess(null, listOf(NativePredicate(column, "=", term)))
            filters[value.value] = access.filter(evaluator) ?: return null
        }
        val keys = mutableListOf<SqlValue.Key>()
        val select = table.model.graph { emptyList() }
        val memory = SqlMemory(budget)
        try {
            memory.retain(filters.size * 128L)
            if (prefix > 0 && filters.isNotEmpty()) {
                budget.checkpoint()
                snapshot()
                budget.request()
                val projected = table.model.graph { listOf(this[column.indices.single()]!!) }
                val page = fetch(table.model.scan(select = projected, limit = prefix.toUInt(),
                    toVersion = budget.snapshotVersion, allowTableScan = true))
                budget.fetched(page.values.size)
                budget.accessed("${table.schema}.${table.name}", SqlAccessPath.TABLE_SCAN, null, page.values.size)
                for (record in page.values) {
                    budget.step()
                    val value = column.read(record) as? SqlValue.Text ?: continue
                    if (filters.remove(value.value) != null) {
                        memory.retain(keyBytes)
                        keys += SqlValue.Key(table.model.Meta.name, record.key)
                    }
                }
                if (page.nextCursor == null) filters.clear()
            }
            for (filter in filters.values) {
                budget.checkpoint()
                snapshot()
                budget.request()
                val page = fetch(table.model.scan(select = select, where = filter, limit = 1u,
                    toVersion = budget.snapshotVersion, allowTableScan = false))
                budget.fetched(page.values.size)
                budget.accessed("${table.schema}.${table.name}", SqlAccessPath.UNKNOWN_SCAN, null, page.values.size)
                page.values.singleOrNull()?.let {
                    memory.retain(keyBytes)
                    keys += SqlValue.Key(table.model.Meta.name, it.key)
                }
            }
            keys.sortBy { it.value }
            return keys
        } finally { memory.close() }
    }

    // Keep the per-record loop shared by GET and scan pages, separately
    // from request preparation, paging and cursor management.
    private suspend fun emitRecords(
        records: List<ValuesWithMetaData<*>>,
        inputs: List<CatalogColumn>,
        emit: suspend (InputRow) -> Boolean,
    ): Boolean {
        for (record in records) {
            budget.step()
            val row = if (inputs.size in 2..6) {
                ProjectedRow(inputs, Array(inputs.size) { budget.checkValue(inputs[it].read(record)) })
            } else inputs.inputRow { budget.checkValue(it.read(record)) }
            if (!emit(row)) return false
        }
        return true
    }

    private suspend fun joinRows(plan: BoundQuery, inputs: List<CatalogColumn>, evaluator: SqlEvaluator, emit: suspend (InputRow) -> Boolean) {
        if (plan.joins.isEmpty()) { sourceRows(plan, plan.sources.first(), inputs, evaluator, emit = emit); return }
        if (lookupJoin(plan, inputs, evaluator, emit)) return
        val memory = SqlMemory(budget)
        val hashMemories = mutableListOf<SqlMemory>()
        try {
        val rightRows = mutableListOf<List<InputRow>>()
        val keys = mutableListOf<List<Pair<CatalogColumn, CatalogColumn>>>()
        val hashes = mutableListOf<Map<Any, List<InputRow>>?>()
        val unnestInputs = plan.joins.map { join ->
            if (join.source.unnest == null) emptyList() else inputs.filter { it.sourceId == join.source.id }
        }
        for ((joinIndex, join) in plan.joins.withIndex()) {
            if (join.source.unnest != null) { rightRows += emptyList<InputRow>(); keys += emptyList<Pair<CatalogColumn, CatalogColumn>>(); hashes += null; continue }
            val rows = mutableListOf<InputRow>()
            sourceRows(plan, join.source, inputs, evaluator) { row ->
                memory.retain(128L + row.values.sumOf(::valueBytes))
                rows += row
                true
            }
            rightRows += rows
            val pairs = mutableListOf<Pair<CatalogColumn, CatalogColumn>>()
            val nullExtendedSources = plan.joins.take(joinIndex).filter { it.type == SqlJoinType.LEFT }.map { it.source.id }.toSet()
            fun equi(expression: SqlExpr, preserveUnknown: Boolean) {
                if (expression is SqlExpr.Binary && expression.operator == "=") {
                    val l = (expression.left as? SqlExpr.Column)?.let { plan.references[it] }
                    val r = (expression.right as? SqlExpr.Column)?.let { plan.references[it] }
                    if (l != null && r != null) {
                        if (preserveUnknown && (l.column.nullable || r.column.nullable ||
                                    l.sourceId in nullExtendedSources || r.sourceId in nullExtendedSources)) return
                        if (l.sourceId == join.source.id && r.sourceId != join.source.id && plan.sources.any { it.id == r.sourceId }) pairs += r to l
                        if (r.sourceId == join.source.id && l.sourceId != join.source.id && plan.sources.any { it.id == l.sourceId }) pairs += l to r
                    }
                }
            }
            join.condition?.takeUnless { hasDynamicOperand(it, plan) }?.let { condition ->
                visitPrunableConjuncts(condition, visit = ::equi)
            }
            keys += pairs
            if (pairs.isEmpty()) hashes += null else {
                val hash = mutableMapOf<Any, MutableList<InputRow>>()
                val hashMemory = SqlMemory(budget)
                hashMemories += hashMemory
                var fits = true
                for (row in rows) {
                    budget.step()
                    val key = row.joinKey(pairs) { it.second } ?: continue
                    val bucket = hash[key]
                    val bytes = 8L + if (bucket != null) 0L else 64L + pairs.sumOf { valueBytes(row.getValue(it.second)) }
                    if (bytes > sql.options.maxBufferedBytes - budget.retainedBytes) { fits = false; break }
                    hashMemory.retain(bytes)
                    if (bucket == null) hash[key] = mutableListOf(row) else bucket += row
                }
                if (fits) hashes += hash else { hashMemory.close(); hashes += null }
            }
        }
        suspend fun expand(row: InputRow, index: Int): Boolean {
            budget.step()
            if (index == plan.joins.size) return emit(row)
            val join = plan.joins[index]
            val hash = hashes[index]
            val matches = if (join.source.unnest != null) collectionRows(unnestInputs[index], evaluator.eval(join.source.unnest, row)) else if (hash == null) rightRows[index] else {
                row.joinKey(keys[index]) { it.first }?.let(hash::get).orEmpty()
            }
            var matched = false
            for (right in matches) {
                budget.step()
                val combined = when {
                    right.isEmpty() -> row
                    row.isEmpty() -> right
                    else -> row + right
                }
                if (join.condition != null && evaluator.eval(join.condition, combined).truth() != true) continue
                matched = true
                if (!expand(combined, index + 1)) return false
            }
            if (!matched && join.type == SqlJoinType.LEFT) {
                // Source IDs are unique across scopes. Absent bindings read as NULL.
                return expand(row, index + 1)
            }
            return true
        }
        sourceRows(plan, plan.sources.first(), inputs, evaluator) { expand(it, 0) }
        } finally { hashMemories.forEach { it.close() }; memory.close() }
    }

    /** A reference-to-key equijoin uses bounded batched Get requests instead of scanning its target. */
    private suspend fun lookupJoin(plan: BoundQuery, inputs: List<CatalogColumn>, evaluator: SqlEvaluator, emit: suspend (InputRow) -> Boolean): Boolean {
        val join = plan.joins.singleOrNull() ?: return false
        val condition = join.condition as? SqlExpr.Binary ?: return false
        if (condition.operator != "=" || join.source.table == null) return false
        val a = (condition.left as? SqlExpr.Column)?.let { plan.references[it] } ?: return false
        val b = (condition.right as? SqlExpr.Column)?.let { plan.references[it] } ?: return false
        val (left, right) = when {
            a.isKey && a.sourceId == join.source.id && b.sourceId != join.source.id -> b to a
            b.isKey && b.sourceId == join.source.id && a.sourceId != join.source.id -> a to b
            else -> return false
        }
        if (left.sourceId != plan.sources.first().id || left.column.type != SqlType.KEY || left.domain != right.domain) return false
        val batch = mutableListOf<InputRow>()
        val memory = SqlMemory(budget)
        var more = true
        suspend fun flush(): Boolean {
            val lookupKeys = batch.mapNotNull { it[left] as? SqlValue.Key }
            val found = mutableMapOf<SqlValue, InputRow>()
            sourceRows(plan, join.source, inputs, evaluator, lookupKeys) { row ->
                memory.retain(128L + row.values.sumOf(::valueBytes))
                found[row.getValue(right)] = row
                true
            }
            for (row in batch) {
                budget.step()
                val match = row[left]?.let(found::get)
                if (match != null) { if (!emit(row + match)) return false }
                else if (join.type == SqlJoinType.LEFT && !emit(row)) return false
            }
            batch.clear()
            memory.close()
            return true
        }
        try {
            sourceRows(plan, plan.sources.first(), inputs, evaluator) { row ->
                memory.retain(128L + row.values.sumOf(::valueBytes))
                batch += row
                if (batch.size < sql.options.pageSize) true else flush().also { more = it }
            }
            if (more && batch.isNotEmpty()) flush()
        } finally { memory.close() }
        return true
    }

}

private inline fun InputRow.joinKey(
    pairs: List<Pair<CatalogColumn, CatalogColumn>>,
    column: (Pair<CatalogColumn, CatalogColumn>) -> CatalogColumn,
): Any? {
    val parts = if (pairs.size > 1) ArrayList<Any>(pairs.size) else null
    for (pair in pairs) {
        val value = this[column(pair)] ?: return null
        if (value == SqlValue.Null) return null
        val key = sqlKey(value)
        if (parts == null) return key
        parts.add(key)
    }
    return parts
}

/** Only skip reads when WHERE rejects every row without evaluating a fallible branch. */
private tailrec fun rejectsRowsWithoutEvaluation(expression: SqlExpr?): Boolean = when (expression) {
    is SqlExpr.Literal -> expression.kind == LiteralKind.BOOLEAN && expression.text.equals("false", ignoreCase = true)
    is SqlExpr.Binary -> if (expression.operator == "AND") rejectsRowsWithoutEvaluation(expression.left) else false
    else -> false
}

internal class SqlMemory(private val budget: SqlBudget) {
    private var retained = 0L
    fun retain(bytes: Long) { budget.retain(bytes); retained += bytes }
    fun release(bytes: Long) { budget.release(bytes); retained -= bytes }
    fun close() { budget.release(retained); retained = 0 }
}

internal fun nonNegative(value: SqlValue, label: String): Long = exactLong(value, label).also {
    if (it < 0) throw SqlException(SqlErrorCode.TYPE, "$label cannot be negative")
}

// Narrow physical rows share the plan's distinct column list. Direct lookups
// dominate filtering, grouping and UPDATE, so defer building entries to joins.
private class ProjectedRow(
    private val columns: List<CatalogColumn>,
    private val cells: Array<SqlValue>,
) : AbstractMap<CatalogColumn, SqlValue>() {
    override val size get() = cells.size
    override fun get(key: CatalogColumn): SqlValue? {
        for (i in cells.indices) if (columns[i] === key) return cells[i]
        return cells.getOrNull(columns.indexOf(key))
    }
    override val values get() = cells.asList()
    override val entries get() = columns.indices.associate { columns[it] to cells[it] }.entries
}

private data class OutputRow(val values: List<SqlValue>, val order: List<SqlValue>, val sequence: Long = 0) {
    val bytes get() = 96L + values.sumOf(::valueBytes) + order.sumOf(::valueBytes)
}

/** A max heap retains only LIMIT + OFFSET rows; equal keys retain their original order. */
private class SqlTopRows(private val count: Int, private val orders: List<SqlOrder>, private val budget: SqlBudget, private val memory: SqlMemory) {
    val rows = mutableListOf<OutputRow>()
    private fun compare(a: OutputRow, b: OutputRow): Int = compareRows(a, b, orders)
    suspend fun add(row: OutputRow) {
        if (count == 0) return
        if (rows.size < count) {
            memory.retain(row.bytes)
            rows += row
            var index = rows.lastIndex
            while (index > 0) {
                budget.step()
                val parent = (index - 1) / 2
                if (compare(rows[index], rows[parent]) <= 0) break
                val swap = rows[parent]; rows[parent] = rows[index]; rows[index] = swap
                index = parent
            }
        } else if (compare(row, rows[0]) < 0) {
            memory.release(rows[0].bytes)
            memory.retain(row.bytes)
            rows[0] = row
            var index = 0
            while (index * 2 + 1 < rows.size) {
                budget.step()
                var child = index * 2 + 1
                if (child + 1 < rows.size && compare(rows[child + 1], rows[child]) > 0) child++
                if (compare(rows[index], rows[child]) >= 0) break
                val swap = rows[index]; rows[index] = rows[child]; rows[child] = swap
                index = child
            }
        }
    }
}

/** Stream eager aggregate expressions; keep lazy branches and potentially hidden failures on the reference path. */
internal fun streamingAggregateCalls(plan: BoundQuery, orders: List<SqlOrder>, discardProjection: Boolean = false): List<SqlExpr.Call>? {
    if (!plan.aggregate) return null
    val expressions = (if (discardProjection) emptyList() else plan.query.select.map { it.expression }) +
        orders.map { it.expression } + listOfNotNull(plan.query.having)
    val calls = mutableListOf<SqlExpr.Call>()
    fun collect(expression: SqlExpr): Boolean {
        if (!containsAggregate(expression)) return true
        if (expression is SqlExpr.Call && expression.name.normalized in aggregateNames) {
            if (expression.arguments.any { it !is SqlExpr.Star && !isSafeToReorder(it) } || expression.filter?.let { !isSafeToReorder(it) } == true) return false
            // HAVING may suppress a projection, including an overflowing SUM/AVG.
            if (plan.query.having != null && expression.name.normalized !in setOf("count", "min", "max")) return false
            calls += expression
            return true
        }
        if (expression is SqlExpr.Case || expression is SqlExpr.Subquery || expression is SqlExpr.Call ||
            expression is SqlExpr.Binary && expression.operator in setOf("AND", "OR")) return false
        return children(expression).all(::collect)
    }
    if (!expressions.all(::collect)) return null
    return calls.distinct()
}

/** Sort an owned row buffer cooperatively, using at most one temporary buffer. */
internal suspend fun <T> sqlStableSort(rows: MutableList<T>, budget: SqlBudget, compare: (T, T) -> Int) {
    if (rows.size < 2) return
    // Store scans and preceding operators often already provide the right order.
    // Only reverse strictly decreasing keys, so equal peers keep their order.
    var sorted = true
    var reversed = true
    for (i in 1 until rows.size) {
        budget.step()
        if (compare(rows[i - 1], rows[i]) > 0) sorted = false else reversed = false
        if (!sorted && !reversed) break
    }
    if (sorted) return
    if (reversed) {
        for (i in 0 until rows.size / 2) {
            if (i % 1024 == 0) budget.checkpoint()
            val other = rows.lastIndex - i
            val tmp = rows[i]
            rows[i] = rows[other]
            rows[other] = tmp
        }
        return
    }
    budget.retain(rows.size * 8L)
    try {
        var source = rows
        var target = rows.toMutableList()
        var width = 1
        while (width < rows.size) {
            var start = 0
            while (start < rows.size) {
                val middle = minOf(start + width, rows.size)
                val end = minOf(start + 2 * width, rows.size)
                var left = start
                var right = middle
                for (output in start until end) {
                    budget.step()
                    target[output] = when {
                        left >= middle -> source[right++]
                        right >= end -> source[left++]
                        compare(source[left], source[right]) <= 0 -> source[left++]
                        else -> source[right++]
                    }
                }
                start = end
            }
            val previous = source
            source = target
            target = previous
            width *= 2
        }
        if (source !== rows) for (i in source.indices) {
            if (i % 1024 == 0) budget.checkpoint()
            rows[i] = source[i]
        }
    } finally { budget.release(rows.size * 8L) }
}

private fun compareRows(left: OutputRow, right: OutputRow, orders: List<SqlOrder>): Int = compareOrderValues(left.order, right.order, orders).takeIf { it != 0 } ?: left.sequence.compareTo(right.sequence)

internal fun compareOrderValues(left: List<SqlValue>, right: List<SqlValue>, orders: List<SqlOrder>): Int {
    for (index in orders.indices) {
        val l = left[index]
        val r = right[index]
        val order = orders[index]
        val comparison = if (l == SqlValue.Null || r == SqlValue.Null) {
            val nullsFirst = order.nullsFirst ?: !order.ascending
            when { l == r -> 0; l == SqlValue.Null -> if (nullsFirst) -1 else 1; else -> if (nullsFirst) 1 else -1 }
        } else sqlCompare(l, r)!!.let { if (order.ascending) it else -it }
        if (comparison != 0) return comparison
    }
    return 0
}


/** Only byte-compatible, complete access paths can replace SQL ordering. */
internal fun nativeSqlOrder(plan: BoundQuery, filterSoftDeleted: Boolean = true): IsOrder? {
    val order = plan.query.orderBy.singleOrNull() ?: return null
    if (plan.aggregate || plan.query.distinct || plan.joins.isNotEmpty() || plan.sources.size != 1 || plan.sources.single().table == null) return null
    val column = (order.expression as? SqlExpr.Column)?.let { plan.references[it] } ?: return null
    val source = plan.sources.single()
    if (column.sourceId != source.id) return null
    val access = plan.access
    if (access.keyExpressions != null) return null
    if (plan.query.select.any { !isSafeToReorder(it.expression) } || plan.query.where?.let { !isSafeToReorder(it) } == true) return null
    if (column.isKey) return if (order.ascending) Order.ascending else Order.descending
    if (!filterSoftDeleted) return null
    // SQL can use a sparse property index only when its WHERE excludes absent values.
    if ((column.wrapper?.definition as? NumberDefinition<*>)?.reversedStorage == true) return null
    if (column.column.type !in setOf(SqlType.BOOLEAN, SqlType.INT64, SqlType.UINT64, SqlType.DATE, SqlType.TIME, SqlType.TIMESTAMP, SqlType.KEY, SqlType.ENUM)) return null
    fun excludesNull(expression: SqlExpr): Boolean = when (expression) {
        is SqlExpr.Binary -> if (expression.operator == "AND") excludesNull(expression.left) || excludesNull(expression.right)
            else expression.operator in nativeComparisonOperators && listOf(expression.left, expression.right).any { it is SqlExpr.Column && plan.references[it] == column }
        is SqlExpr.Is -> expression.test == "NULL" && expression.negated && (expression.operand as? SqlExpr.Column)?.let { plan.references[it] == column } == true
        else -> false
    }
    if (plan.query.where?.let(::excludesNull) != true) return null
    val reference = column.reference ?: return null
    val indexable = reference as? IsIndexable ?: return null
    val model = source.table!!.model
    val scalarIndex = indexable.referenceStorageByteArray
    if (model.Meta.indexes.orEmpty().none { it.referenceStorageByteArray == scalarIndex }) return null
    val nativeOrder = if (order.ascending) reference.ascending() else reference.descending()
    fun resolvesScalarIndex(candidate: IsOrder): Boolean {
        val resolved = model.orderToScanType(candidate, emptyList()) as? IndexScan ?: return false
        return resolved.index.referenceStorageByteArray == scalarIndex && resolved.direction == nativeOrder.direction
    }
    if (resolvesScalarIndex(nativeOrder)) return nativeOrder

    // A key tie-break skips compound indexes whose remaining components are unbound.
    // Pushed equality can bind those components depending on runtime parameter values.
    if (access.filters.any { it.operator == "=" }) return null
    val keyOrder = if (order.ascending) Order.ascending else Order.descending
    return Orders(nativeOrder, keyOrder).takeIf(::resolvesScalarIndex)
}
