package maryk.datastore.rocksdb.processors.helpers

import maryk.core.properties.types.Bytes
import maryk.datastore.rocksdb.DBAccessor
import maryk.datastore.rocksdb.HistoricTableColumnFamilies
import maryk.datastore.rocksdb.TableColumnFamilies
import maryk.datastore.rocksdb.processors.HistoricalSoftDeleteState
import maryk.datastore.rocksdb.processors.SOFT_DELETE_INDICATOR
import maryk.datastore.rocksdb.processors.historicalSoftDeleteState
import maryk.datastore.rocksdb.processors.isSoftDeleted
import maryk.rocksdb.ReadOptions

internal class RequestKeySoftDeleteCache(
    private val dbAccessor: DBAccessor,
    private val columnFamilies: TableColumnFamilies,
    private val readOptions: ReadOptions,
    private val toVersion: ULong?,
    private val historicalReader: HistoricalTableReader? = null
) {
    private var softDeletedByKey: MutableMap<Bytes, Boolean>? = null
    private var historicalStateByKey: MutableMap<Bytes, HistoricalSoftDeleteState?>? = null
    private var creationVersionByKey: MutableMap<Bytes, ULong?>? = null

    fun get(
        key: ByteArray,
        keyOffset: Int = 0,
        keyLength: Int = key.size
    ): Boolean {
        if (toVersion != null) return getHistoricalState(key, keyOffset, keyLength)?.isDeleted == true
        val keyBytes = key.sliceKey(keyOffset, keyLength)
        val values = softDeletedByKey ?: mutableMapOf<Bytes, Boolean>().also { softDeletedByKey = it }
        return values.getOrPut(Bytes(keyBytes)) {
            isSoftDeleted(dbAccessor, columnFamilies, readOptions, toVersion, key, keyOffset, keyLength, historicalReader)
        }
    }

    fun getHistoricalState(
        key: ByteArray,
        keyOffset: Int = 0,
        keyLength: Int = key.size,
    ): HistoricalSoftDeleteState? {
        val upper = requireNotNull(toVersion)
        val families = columnFamilies as HistoricTableColumnFamilies
        val keyBytes = key.sliceKey(keyOffset, keyLength)
        val states = historicalStateByKey ?: mutableMapOf<Bytes, HistoricalSoftDeleteState?>().also { historicalStateByKey = it }
        val cacheKey = Bytes(keyBytes)
        if (cacheKey in states) return states[cacheKey]
        return dbAccessor.historicalSoftDeleteState(families, readOptions, upper, keyBytes + SOFT_DELETE_INDICATOR, historicalReader)
            .also { states[cacheKey] = it }
    }

    fun getHistoricalState(key: ByteArray, version: ULong): HistoricalSoftDeleteState? =
        if (version == toVersion) getHistoricalState(key)
        else dbAccessor.historicalSoftDeleteState(
            columnFamilies as HistoricTableColumnFamilies, readOptions, version, key + SOFT_DELETE_INDICATOR, null,
        )

    fun getCreationVersion(
        key: ByteArray,
        keyOffset: Int = 0,
        keyLength: Int = key.size
    ): ULong? {
        val keyBytes = key.sliceKey(keyOffset, keyLength)
        val values = creationVersionByKey ?: mutableMapOf<Bytes, ULong?>().also { creationVersionByKey = it }
        return values.getOrPut(Bytes(keyBytes)) {
            readCreationVersion(dbAccessor, columnFamilies, readOptions, keyBytes, toVersion)
        }
    }

    private fun ByteArray.sliceKey(keyOffset: Int, keyLength: Int) =
        if (keyOffset == 0 && keyLength == this.size) {
            this
        } else {
            this.copyOfRange(keyOffset, keyOffset + keyLength)
        }
}
