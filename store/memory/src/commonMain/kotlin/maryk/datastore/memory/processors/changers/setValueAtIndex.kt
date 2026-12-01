package maryk.datastore.memory.processors.changers

import kotlinx.collections.immutable.persistentListOf

import maryk.core.clock.HLC
import maryk.datastore.memory.records.DataRecordHistoricValues
import maryk.datastore.memory.records.DataRecordNode
import maryk.datastore.memory.records.DataRecordValue
import maryk.datastore.memory.records.DeletedValue
import maryk.datastore.memory.records.IsDataRecordValue
import maryk.datastore.memory.records.haveSameStoredValue

/**
 * Sets a [value] at a specific [valueIndex] and stores it below [reference] at [version] in [values]
 * Use [keepAllVersions] on true to keep all versions
 * [recordSameValue] retains an acknowledged revision even when the stored marker already has [value].
 * Returns the new DataRecordValue or null if not changed
 */
internal fun <T : Any> setValueAtIndex(
    values: List<DataRecordNode>,
    valueIndex: Int,
    reference: ByteArray,
    value: T,
    version: HLC,
    keepAllVersions: Boolean,
    recordSameValue: Boolean = false,
): DataRecordValue<T>? {
    return if (valueIndex < 0) {
        DataRecordValue(reference, value, version).also {
            // When not found add it
            (values as MutableList<DataRecordNode>).add(
                valueIndex * -1 - 1,
                it
            )
        }
    } else when (val matchedValue = values[valueIndex]) {
        is DataRecordValue<*> -> {
            if (keepAllVersions && matchedValue.version != version) {
                if (recordSameValue || !haveSameStoredValue(matchedValue.value, value)) {
                    DataRecordValue(reference, value, version).also {
                        @Suppress("UNCHECKED_CAST")
                        (values as MutableList<DataRecordNode>)[valueIndex] =
                            DataRecordHistoricValues(
                                reference,
                                persistentListOf(matchedValue as IsDataRecordValue<T>),
                                it
                            )
                    }
                } else null
            } else {
                if (recordSameValue || !haveSameStoredValue(matchedValue.value, value)) {
                    DataRecordValue(reference, value, version).also {
                        (values as MutableList<DataRecordNode>)[valueIndex] = it
                    }
                } else null
            }
        }
        is DeletedValue<*> -> {
            // Cannot be historic otherwise delete would be written inside DataRecordHistoricValues
            // So simple overwrite
            DataRecordValue(reference, value, version).also {
                (values as MutableList<DataRecordNode>)[valueIndex] = it
            }
        }
        is DataRecordHistoricValues<*> -> {
            val lastValue = matchedValue.toAdd ?: matchedValue.history.last()

            if (recordSameValue || lastValue !is DataRecordValue<*> || !haveSameStoredValue(lastValue.value, value)) {
                DataRecordValue(reference, value, version).also {
                    @Suppress("UNCHECKED_CAST")
                    (matchedValue.copyForChange() as DataRecordHistoricValues<T>).let { historicValues ->
                        (values as MutableList<DataRecordNode>)[valueIndex] = historicValues
                        historicValues.add(it)
                    }
                }
            } else null
        }
    }
}
