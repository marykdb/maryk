package maryk.datastore.memory.records

import maryk.datastore.memory.records.DataStore.UpdateHistoryRecord
import maryk.lib.extensions.compare.compareTo

/** Seek a bounded version in the maintained descending index. */
internal fun List<UpdateHistoryRecord>.firstHistoryIndexAtOrBefore(version: ULong): Int {
    var low = 0
    var high = size
    while (low < high) {
        val middle = low + (high - low) / 2
        if (this[middle].version > version) low = middle + 1 else high = middle
    }
    return low
}

/** Read the maintained descending version/key index in descending version, ascending key order. */
internal fun List<UpdateHistoryRecord>.scanUpdateHistory(
    fromVersion: ULong,
    toVersion: ULong,
    afterKey: ByteArray? = null,
): Sequence<UpdateHistoryRecord> = sequence {
    var groupStart = firstHistoryIndexAtOrBefore(toVersion)
    while (groupStart < size) {
        val version = this@scanUpdateHistory[groupStart].version
        if (version < fromVersion) break
        var low = groupStart + 1
        var high = if (low < size && this@scanUpdateHistory[low].version == version) size else low
        while (low < high) {
            val middle = low + (high - low) / 2
            if (this@scanUpdateHistory[middle].version == version) low = middle + 1 else high = middle
        }
        val groupEnd = low
        var keyEnd = groupEnd
        if (version == toVersion && afterKey != null) {
            low = groupStart
            high = groupEnd
            while (low < high) {
                val middle = low + (high - low) / 2
                if (this@scanUpdateHistory[middle].keyBytes > afterKey) low = middle + 1 else high = middle
            }
            keyEnd = low
        }
        while (keyEnd > groupStart) {
            yield(this@scanUpdateHistory[--keyEnd])
        }
        groupStart = groupEnd
    }
}
