package maryk.sql

/** One execution owns all reservations. Rebuildable indexes always yield to required data. */
internal class SqlBuffers(private val limit: Long) {
    var retainedBytes = 0L
        private set
    var peakBytes = 0L
        private set
    private var optionalBytes = 0L
    private val optional = mutableSetOf<Optional>()

    fun retain(bytes: Long) {
        check(bytes >= 0)
        if (bytes > limit - retainedBytes) {
            throw SqlLimitException("bufferedBytes", limit.toULong(), retainedBytes.toULong() + bytes.toULong())
        }
        if (bytes > limit - retainedBytes - optionalBytes) discardOptional()
        retainedBytes += bytes
        peakBytes = maxOf(peakBytes, retainedBytes + optionalBytes)
    }

    fun release(bytes: Long) {
        check(bytes in 0..retainedBytes)
        retainedBytes -= bytes
    }

    inline fun <T> withScratch(bytes: Long, block: () -> T): T {
        retain(bytes)
        return try { block() } finally { release(bytes) }
    }

    fun discardOptional() {
        while (optional.isNotEmpty()) optional.first().close()
    }

    /** The callback drops all references owned by this accelerator without reading the store again. */
    inner class Optional(private val discard: () -> Unit) {
        private var size = 0L

        fun tryRetain(bytes: Long): Boolean {
            check(bytes > 0)
            if (bytes > limit - retainedBytes - optionalBytes) return false
            if (size == 0L) optional.add(this)
            size += bytes
            optionalBytes += bytes
            peakBytes = maxOf(peakBytes, retainedBytes + optionalBytes)
            return true
        }

        fun close() {
            if (size == 0L) return
            optional.remove(this)
            optionalBytes -= size
            size = 0L
            discard()
        }
    }
}

/** Reservations for one operator or phase. Closing an empty scope is safe. */
internal class SqlMemory(private val budget: SqlBudget) : AutoCloseable {
    private var retained = 0L
    fun retain(bytes: Long) {
        budget.buffers.retain(bytes)
        retained += bytes
    }
    fun release(bytes: Long) {
        check(bytes in 0..retained)
        budget.buffers.release(bytes)
        retained -= bytes
    }
    override fun close() {
        budget.buffers.release(retained)
        retained = 0
    }
}

internal fun List<SqlValue>.rowBytes() = 64L + sumOf(::valueBytes)
internal fun InputRow.inputBytes() = 128L + values.sumOf(::valueBytes)

/** Reserve before insertion. Remove the row and its charge before passing ownership downstream. */
internal class SqlRowBuffer<T>(private val memory: SqlMemory, private val bytes: (T) -> Long) {
    private val rows = ArrayDeque<T>()
    val values: List<T> get() = rows
    fun add(row: T) {
        memory.retain(bytes(row))
        rows.addLast(row)
    }
    fun clear() = rows.clear()

    fun swap(first: Int, second: Int) {
        val temp = rows[first]
        rows[first] = rows[second]
        rows[second] = temp
    }
    fun replace(index: Int, row: T) {
        val delta = bytes(row) - bytes(rows[index])
        if (delta > 0) memory.retain(delta) else memory.release(-delta)
        rows[index] = row
    }
    suspend fun sort(budget: SqlBudget, compare: (T, T) -> Int) = sqlStableSort(rows, budget, compare)
    suspend fun retainWhere(budget: SqlBudget, keep: (T) -> Boolean) {
        var target = 0
        for (index in rows.indices) {
            budget.step()
            val row = rows[index]
            if (keep(row)) {
                if (target != index) rows[target] = row
                target++
            } else memory.release(bytes(row))
        }
        while (rows.size > target) {
            if (rows.size % 1024 == 0) budget.checkpoint()
            val _ = rows.removeLast()
        }
    }

    suspend fun drain(emit: suspend (T) -> Boolean) {
        while (rows.isNotEmpty()) {
            val row = rows.removeFirst()
            memory.release(bytes(row))
            if (!emit(row)) break
        }
    }
}

/** A distinct set result needs its original row, including its original numeric representation.
 * Store that row as the key and normalize only for hashing and equality. */
internal class SqlSetRow(val values: List<SqlValue>) {
    private val hash = values.sqlRowKey().hashCode()
    var matched = false
    override fun hashCode() = hash
    override fun equals(other: Any?) = this === other ||
        (other is SqlSetRow && hash == other.hash &&
            (values == other.values || values.sqlRowKey() == other.values.sqlRowKey()))
}

internal class SqlDistinctRows(private val memory: SqlMemory) {
    private val entries = linkedMapOf<SqlSetRow, SqlSetRow>()

    fun remember(row: List<SqlValue>) {
        val key = SqlSetRow(row)
        val _ = entries.getOrPut(key) {
            memory.retain(row.rowBytes())
            key
        }
    }

    fun match(row: List<SqlValue>) {
        entries[SqlSetRow(row)]?.matched = true
    }

    suspend fun drain(budget: SqlBudget, intersect: Boolean, emit: suspend (List<SqlValue>) -> Boolean) {
        val iterator = entries.values.iterator()
        while (iterator.hasNext()) {
            budget.step()
            val entry = iterator.next()
            iterator.remove()
            memory.release(entry.values.rowBytes())
            if (entry.matched == intersect && !emit(entry.values)) break
        }
    }
}

/** SQL equality and one reservation per distinct key. */
internal class SqlRowIndex<T : Any>(private val memory: SqlMemory) {
    private val entries = linkedMapOf<Any, T>()
    val values get() = entries.values
    operator fun get(row: List<SqlValue>) = entries[row.sqlRowKey()]

    inline fun getOrPut(row: List<SqlValue>, create: () -> T): T {
        val key = row.sqlRowKey()
        return entries.getOrPut(key) {
            memory.retain(row.rowBytes())
            create()
        }
    }

    fun insert(row: List<SqlValue>, value: T) {
        memory.retain(row.rowBytes())
        check(entries.put(row.sqlRowKey(), value) == null)
    }

    suspend fun removeWhere(budget: SqlBudget, chargeToRemove: (T) -> Long?) {
        val iterator = entries.values.iterator()
        while (iterator.hasNext()) {
            budget.step()
            val charge = chargeToRemove(iterator.next()) ?: continue
            iterator.remove()
            memory.release(charge)
        }
    }
}
