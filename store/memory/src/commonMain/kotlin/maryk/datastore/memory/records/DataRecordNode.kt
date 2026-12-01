package maryk.datastore.memory.records

import kotlinx.collections.immutable.toPersistentList
import maryk.core.clock.HLC

/** A sealed class for defines a node in a DataRecord at [reference] */
internal sealed class DataRecordNode {
    abstract val reference: ByteArray

    /** Commit any changes */
    open fun commit() {}
}

/** Defines a [reference] */
internal interface IsDataRecordValue<T> {
    val reference: ByteArray
    val version: HLC
}

/** Defines a [value] at [version] for [reference] */
internal class DataRecordValue<T : Any>(
    override val reference: ByteArray,
    val value: T,
    override val version: HLC
) : DataRecordNode(), IsDataRecordValue<T> {
    override fun toString() = "${reference.toHexString()}=$value"
}

/** Defines a deletion at [version] for [reference] */
internal class DeletedValue<T : Any>(
    override val reference: ByteArray,
    override val version: HLC
) : DataRecordNode(), IsDataRecordValue<T> {
    override fun toString() = "${reference.toHexString()}->§DELETED§"
}

/** Defines a [history] for [reference] */
internal class DataRecordHistoricValues<T : Any>(
    override val reference: ByteArray,
    history: List<IsDataRecordValue<T>>,
    internal var toAdd: IsDataRecordValue<T>? = null
) : DataRecordNode() {
    var history = history.toPersistentList()
        private set

    fun copyForChange() = DataRecordHistoricValues(reference, history, toAdd)

    fun add(node: IsDataRecordValue<T>) {
        toAdd = node
    }

    override fun toString() = history.lastOrNull().toString()

    override fun commit() {
        toAdd?.let {
            history = if (history.lastOrNull()?.version == it.version) history.replacingAt(history.lastIndex, it)
                else history.adding(it)
            toAdd = null
        }
    }
}
