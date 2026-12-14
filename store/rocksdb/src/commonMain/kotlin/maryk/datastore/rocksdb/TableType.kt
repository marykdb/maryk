package maryk.datastore.rocksdb

import maryk.core.exceptions.StorageException
import maryk.core.extensions.bytes.decodeVarUInt
import maryk.core.extensions.bytes.writeVarBytes
import maryk.rocksdb.ColumnFamilyDescriptor
import maryk.rocksdb.ColumnFamilyOptions

internal enum class TableType(
    val byte: Byte
) {
    Model(1),
    Keys(2),
    Table(3),
    Index(4),
    Unique(5),
    HistoricTable(6),
    HistoricIndex(7),
    HistoricUnique(8),
    UpdateHistory(9),
    ReplicationTombstone(10),
    FramedHistoricUnique(11);

    fun getName(tableIndex: UInt): ByteArray {
        val name = ByteArray(6)
        name[0] = byte
        var index = 1
        tableIndex.writeVarBytes { name[index++] = it }
        return name.copyOf(index)
    }

    /** Distinct physical column families must never resolve to the same table and model. */
    fun readModelId(name: ByteArray): UInt {
        val id = name.decodeVarUInt(startIndex = 1)
        if (id == null || id == 0u || !getName(id).contentEquals(name)) {
            throw StorageException("Invalid RocksDB $this column family identity")
        }
        return id
    }

    fun getDescriptor(tableIndex: UInt, nameSize: Int, options: ColumnFamilyOptions? = null): ColumnFamilyDescriptor {
        val name = getName(tableIndex)

        return options?.let {
            ColumnFamilyDescriptor(name, it)
        } ?: ColumnFamilyDescriptor(name)
    }
}
