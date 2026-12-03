package maryk.datastore.rocksdb

import maryk.core.clock.HLC
import maryk.datastore.rocksdb.model.modelHlcWatermarkKey
import maryk.rocksdb.ColumnFamilyHandle
import maryk.rocksdb.OptimisticTransactionDB
import maryk.rocksdb.Transaction as RocksDBTransaction

/** A local write reserves a revision even when validation rejects the mutation. */
internal class MutationClockWatermark(
    private val db: OptimisticTransactionDB,
    private val model: ColumnFamilyHandle,
    version: HLC,
    private val onPersisted: () -> Unit,
) {
    private val bytes = HLC.toStorageBytes(version)
    private var persisted = false
    val isPending: Boolean get() = !persisted

    fun stage(transaction: RocksDBTransaction) {
        transaction.put(model, modelHlcWatermarkKey, bytes)
    }

    fun committed() {
        persisted = true
        onPersisted()
    }

    fun persistIfNeeded() {
        if (persisted) return
        db.put(model, modelHlcWatermarkKey, bytes)
        committed()
    }
}
