package maryk.datastore.memory.records

import maryk.datastore.memory.records.DataStore.UpdateHistoryRecord
import maryk.lib.extensions.compare.compareTo

internal fun UpdateHistoryRecord.comparePosition(otherVersion: ULong, otherKey: ByteArray): Int =
    if (version == otherVersion) keyBytes compareTo otherKey else version.compareTo(otherVersion)

/** Merge the two bounded views without buffering a revision group or scanning an unopened page. */
internal fun mergeUpdateHistory(
    appended: Sequence<UpdateHistoryRecord>,
    backdated: Sequence<UpdateHistoryRecord>,
    firstComesBefore: (UpdateHistoryRecord, UpdateHistoryRecord) -> Boolean,
): Sequence<UpdateHistoryRecord> = Sequence {
    val first = appended.iterator()
    val second = backdated.iterator()
    object : Iterator<UpdateHistoryRecord> {
        private var left = if (first.hasNext()) first.next() else null
        private var right = if (second.hasNext()) second.next() else null

        override fun hasNext() = left != null || right != null

        override fun next(): UpdateHistoryRecord {
            val appendedEntry = left
            val backdatedEntry = right
            if (appendedEntry != null && (backdatedEntry == null || firstComesBefore(appendedEntry, backdatedEntry))) {
                left = if (first.hasNext()) first.next() else null
                return appendedEntry
            }
            if (backdatedEntry == null) throw NoSuchElementException()
            right = if (second.hasNext()) second.next() else null
            return backdatedEntry
        }
    }
}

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

internal fun PersistentRecordList<UpdateHistoryRecord>.lastAtOrBefore(version: ULong): Int =
    if (version == ULong.MAX_VALUE) lastIndex else
        -binarySearch { if (it.version <= version) -1 else 1 } - 2

/** Iterate the backdated tree in version-descending and key-ascending order. */
internal fun PersistentRecordList<UpdateHistoryRecord>.scanBackdatedHistory(
    fromVersion: ULong,
    toVersion: ULong,
    afterKey: ByteArray?,
): Sequence<UpdateHistoryRecord> = sequence {
    var lastInGroup = lastAtOrBefore(toVersion)
    var descending = iterateFrom(lastInGroup, reverse = true)
    var entry = if (descending.hasNext()) descending.next() else null
    while (entry != null && entry.version >= fromVersion) {
        val version = entry.version
        val following = if (descending.hasNext()) descending.next() else null
        if (following?.version == version) {
            val firstInGroup = -binarySearch { if (it.version < version) -1 else 1 } - 1
            val start = if (version == toVersion && afterKey != null) {
                -binarySearch { if (it.comparePosition(version, afterKey) <= 0) -1 else 1 } - 1
            } else firstInGroup
            if (start <= lastInGroup) {
                val ascending = iterateFrom(start)
                for (index in start..lastInGroup) yield(ascending.next())
            }

            lastInGroup = firstInGroup - 1
            descending = iterateFrom(lastInGroup, reverse = true)
            entry = if (descending.hasNext()) descending.next() else null
        } else {
            if (version != toVersion || afterKey == null || entry.keyBytes > afterKey) yield(entry)
            lastInGroup--
            entry = following
        }
    }
}
