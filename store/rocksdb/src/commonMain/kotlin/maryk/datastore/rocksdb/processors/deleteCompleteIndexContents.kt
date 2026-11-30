package maryk.datastore.rocksdb.processors

import maryk.core.properties.definitions.index.IsIndexable
import maryk.datastore.rocksdb.HistoricTableColumnFamilies
import maryk.datastore.rocksdb.TableColumnFamilies
import maryk.datastore.rocksdb.Transaction
import maryk.datastore.rocksdb.processors.helpers.createIndexKeyPrefix
import maryk.datastore.rocksdb.processors.helpers.createIndexRangeEnd
import maryk.datastore.rocksdb.processors.helpers.historicIndexPrefixBound
import maryk.rocksdb.ColumnFamilyHandle

/**
 * Deletes all index values in [transaction] at [tableColumnFamilies] for [indexable]
 */
internal fun deleteCompleteIndexContents(
    transaction: Transaction,
    tableColumnFamilies: TableColumnFamilies,
    indexable: IsIndexable,
    historicIndex: ColumnFamilyHandle? = (tableColumnFamilies as? HistoricTableColumnFamilies)?.historic?.index,
) {
    val indexReference = indexable.referenceStorageByteArray.bytes
    val indexStorageReference = createIndexKeyPrefix(indexReference)
    val indexEndStorageReference = createIndexRangeEnd(indexReference)

    transaction.deleteRange(
        tableColumnFamilies.index,
        indexStorageReference,
        indexEndStorageReference
    )

    // The iterator uses the historic comparator for seek. The delete loop compares the end bytewise.
    historicIndex?.let { transaction.deleteRange(it, historicIndexPrefixBound(indexStorageReference), indexEndStorageReference) }
}
