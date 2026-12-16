package maryk.datastore.rocksdb.processors.helpers

import maryk.core.properties.types.Bytes
import maryk.datastore.rocksdb.DBAccessor
import maryk.datastore.rocksdb.HistoricTableColumnFamilies
import maryk.datastore.rocksdb.TableColumnFamilies
import maryk.datastore.rocksdb.processors.HistoricalSoftDeleteState
import maryk.datastore.rocksdb.processors.SOFT_DELETE_INDICATOR
import maryk.datastore.rocksdb.processors.historicalSoftDeleteState
import maryk.datastore.rocksdb.processors.isSoftDeleted
import maryk.datastore.shared.ScanLookupCache
import maryk.rocksdb.ReadOptions

internal class RequestKeySoftDeleteCache(
    private val dbAccessor: DBAccessor,
    private val columnFamilies: TableColumnFamilies,
    private val readOptions: ReadOptions,
    private val toVersion: ULong?,
    private val historicalReader: HistoricalTableReader? = null
) {
    private var softDeletedByKey: ScanLookupCache<Bytes, Boolean>? = null
    private var historicalStateByKey: ScanLookupCache<Bytes, HistoricalSoftDeleteState?>? = null
    private var creationVersionByKey: ScanLookupCache<Bytes, ULong?>? = null

    fun get(
        key: ByteArray,
        keyOffset: Int = 0,
        keyLength: Int = key.size,
        creationVersion: ULong? = null,
    ): Boolean {
        if (toVersion != null) return getHistoricalState(key, keyOffset, keyLength, creationVersion)?.isDeleted == true
        val keyBytes = key.sliceKey(keyOffset, keyLength)
        val values = softDeletedByKey ?: ScanLookupCache<Bytes, Boolean>().also { softDeletedByKey = it }
        return values.getOrPut(Bytes(keyBytes)) {
            isSoftDeleted(dbAccessor, columnFamilies, readOptions, toVersion, key, keyOffset, keyLength, historicalReader)
        }
    }

    fun getHistoricalState(
        key: ByteArray,
        keyOffset: Int = 0,
        keyLength: Int = key.size,
        creationVersion: ULong? = null,
    ): HistoricalSoftDeleteState? {
        val upper = requireNotNull(toVersion)
        val families = columnFamilies as HistoricTableColumnFamilies
        val keyBytes = key.sliceKey(keyOffset, keyLength)
        val states = historicalStateByKey ?: ScanLookupCache<Bytes, HistoricalSoftDeleteState?>().also { historicalStateByKey = it }
        val cacheKey = Bytes(keyBytes)
        if (cacheKey in states) return states[cacheKey]
        val lower = creationVersion ?: getCreationVersion(keyBytes) ?: return null
        return dbAccessor.historicalSoftDeleteState(
            families, readOptions, upper, keyBytes + SOFT_DELETE_INDICATOR, historicalReader, lower,
        ).also { states[cacheKey] = it }
    }

    fun getHistoricalState(key: ByteArray, version: ULong, creationVersion: ULong): HistoricalSoftDeleteState? =
        if (version == toVersion) getHistoricalState(key, creationVersion = creationVersion)
        else dbAccessor.historicalSoftDeleteState(
            columnFamilies as HistoricTableColumnFamilies, readOptions, version, key + SOFT_DELETE_INDICATOR, null, creationVersion,
        )

    fun getCreationVersion(
        key: ByteArray,
        keyOffset: Int = 0,
        keyLength: Int = key.size
    ): ULong? {
        val keyBytes = key.sliceKey(keyOffset, keyLength)
        val values = creationVersionByKey ?: ScanLookupCache<Bytes, ULong?>().also { creationVersionByKey = it }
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
