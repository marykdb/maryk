package maryk.datastore.foundationdb.processors.helpers

import maryk.foundationdb.Range
import maryk.foundationdb.Transaction
import maryk.core.properties.types.Key
import maryk.datastore.foundationdb.FoundationDBReadBudget
import maryk.datastore.foundationdb.IsTableDirectories

/**
 * Retrieve all current values for a given reference prefix under a specific key.
 * Returns a list of qualifier/value pairs where the qualifier is relative to the table+key prefix.
 */
internal fun getCurrentValuesForPrefix(
    tr: Transaction,
    tableDirs: IsTableDirectories,
    key: Key<*>,
    referencePrefix: ByteArray,
): List<Pair<ByteArray, ByteArray>> {
    val prefix = packKey(tableDirs.tablePrefix, key.bytes, referencePrefix)
    val list = mutableListOf<Pair<ByteArray, ByteArray>>()
    val budget = FoundationDBReadBudget(tableDirs.dataStore.executionConfiguration.maxRecordReadBytes)
    val iterator = tr.getRange(Range.startsWith(prefix)).iterator()
    while (iterator.hasNext()) {
        val kv = iterator.nextBlocking()
        budget.consume(kv)
        // Extract qualifier after (tablePrefix + key)
        val qualifier = kv.key.copyOfRange(prefix.size - referencePrefix.size, kv.key.size)
        list += qualifier to tr.expandField(tableDirs, key.bytes, qualifier, kv.value, budget = budget)
    }
    return list
}
