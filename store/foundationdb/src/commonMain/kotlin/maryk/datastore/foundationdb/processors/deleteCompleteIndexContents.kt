package maryk.datastore.foundationdb.processors

import maryk.foundationdb.Range
import maryk.foundationdb.Transaction
import maryk.foundationdb.TransactionContext
import maryk.core.properties.definitions.index.IsIndexable
import maryk.datastore.foundationdb.HistoricTableDirectories
import maryk.datastore.foundationdb.IsTableDirectories
import maryk.datastore.foundationdb.processors.helpers.encodeZeroFreeUsing01
import maryk.datastore.foundationdb.processors.helpers.packKey

/**
 * Deletes all index values at [tableDirectories] for [indexable] for both
 * non-historic and historic index trees (when present).
 */
internal fun deleteCompleteIndexContents(
    tc: TransactionContext,
    tableDirectories: IsTableDirectories,
    indexable: IsIndexable,
    verifyOwnership: ((Transaction) -> Unit)? = null,
) {
    val indexRef = indexable.referenceStorageByteArray.bytes
    tc.run { tr ->
        verifyOwnership?.invoke(tr)
        deleteCompleteIndexContents(tr, tableDirectories, indexRef)
    }
}

internal fun deleteCompleteIndexContents(tr: Transaction, directories: IsTableDirectories, indexRef: ByteArray) {
    tr.clear(Range.startsWith(packKey(directories.indexPrefix, indexRef)))
    if (directories is HistoricTableDirectories) {
        tr.clear(Range.startsWith(packKey(directories.historicIndexPrefix, encodeZeroFreeUsing01(indexRef))))
    }
}
