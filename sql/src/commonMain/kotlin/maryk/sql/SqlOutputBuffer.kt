package maryk.sql

import maryk.sql.syntax.SqlOrder

private data class OutputRow(val values: List<SqlValue>, val order: List<SqlValue>, val sequence: Long)

/** All blocking projections share deduplication, stable pagination and handoff to the consumer. */
internal class SqlOutputBuffer(
    private val budget: SqlBudget,
    private val orders: List<SqlOrder>,
    distinct: Boolean,
    orderSlots: IntArray,
    limit: Long,
    offset: Long,
) {
    private val memory = SqlMemory(budget)
    private val keys = SqlMemory(budget)
    // Ordinals, aliases and projected columns reuse the actual output values.
    // Only separately evaluated expressions own another payload.
    private val buffer = SqlRowBuffer<OutputRow>(memory) { row ->
        96L + row.values.sumOf(::valueBytes) + row.order.indices.sumOf { i ->
            if (orderSlots[i] < 0) valueBytes(row.order[i]) else 8L
        }
    }
    private val rows get() = buffer.values
    private val seen = if (distinct) mutableSetOf<SqlSetRow>() else null
    private var sequence = 0L

    // A discarded key cannot re-enter the best prefix when equal projections
    // have equal order keys. Later ties always have a worse sequence number.
    private val count = if ((!distinct || orderSlots.all { it >= 0 }) && offset <= Int.MAX_VALUE.toLong() - limit)
        (offset + limit).toInt() else null

    private fun compare(a: OutputRow, b: OutputRow): Int = compareRows(a, b, orders)

    suspend fun add(values: List<SqlValue>, order: List<SqlValue>) {
        val key = if (seen != null) {
            budget.step()
            val candidate = SqlSetRow(values)
            if (candidate in seen) return
            candidate
        } else null
        val row = OutputRow(values, order, sequence++)
        if (count != null && rows.size == count) {
            if (orders.isEmpty() || compare(row, rows[0]) >= 0) return
            if (seen != null) check(seen.remove(SqlSetRow(rows[0].values)))
        } else if (seen != null) {
            // The index holds a reference to the buffered row and a cached hash.
            // Replacements reuse the space of the removed entry.
            keys.retain(64L)
        }
        if (key != null) check(requireNotNull(seen).add(key))
        if (count == null || orders.isEmpty()) {
            buffer.add(row)
        } else if (rows.size < count) {
            buffer.add(row)
            var index = rows.lastIndex
            while (index > 0) {
                budget.step()
                val parent = (index - 1) / 2
                if (compare(rows[index], rows[parent]) <= 0) break
                buffer.swap(parent, index)
                index = parent
            }
        } else {
            buffer.replace(0, row)
            var index = 0
            while (index * 2 + 1 < rows.size) {
                budget.step()
                var child = index * 2 + 1
                if (child + 1 < rows.size && compare(rows[child + 1], rows[child]) > 0) child++
                if (compare(rows[index], rows[child]) >= 0) break
                buffer.swap(index, child)
                index = child
            }
        }
    }

    suspend fun drain(emit: suspend (List<SqlValue>) -> Boolean) {
        seen?.clear()
        keys.close()
        if (orders.isNotEmpty()) buffer.sort(budget, ::compare)
        buffer.drain { emit(it.values) }
    }

    fun close() {
        keys.close()
        memory.close()
    }
}

private fun compareRows(left: OutputRow, right: OutputRow, orders: List<SqlOrder>): Int = compareOrderValues(left.order, right.order, orders).takeIf { it != 0 } ?: left.sequence.compareTo(right.sequence)
