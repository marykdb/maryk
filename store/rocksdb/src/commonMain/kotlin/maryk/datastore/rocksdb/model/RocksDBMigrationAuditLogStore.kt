package maryk.datastore.rocksdb.model

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import maryk.core.models.migration.MigrationAuditEvent
import maryk.core.models.migration.MigrationAuditLogStore
import maryk.datastore.shared.migration.migrationAuditLines
import maryk.datastore.shared.migration.readMigrationAuditEvents
import maryk.rocksdb.ColumnFamilyHandle
import maryk.rocksdb.RocksDB

internal class RocksDBMigrationAuditLogStore(
    private val rocksDB: RocksDB,
    private val modelColumnFamiliesById: Map<UInt, ColumnFamilyHandle>,
    private val maxEntries: Int = 1000,
) : MigrationAuditLogStore {
    private val appendMutex = Mutex()

    init {
        require(maxEntries > 0) { "maxEntries should be positive but was $maxEntries" }
    }

    override suspend fun append(modelId: UInt, event: MigrationAuditEvent) = appendMutex.withLock {
        require(event.modelId == modelId) { "Migration audit event belongs to a different model" }
        val handle = modelColumnFamiliesById[modelId] ?: return@withLock
        val current = rocksDB.get(handle, modelMigrationAuditLogKey)
            ?.migrationAuditLines(modelId)
            ?.toMutableList()
            ?: mutableListOf()
        if (current.size >= maxEntries) {
            current.subList(0, current.size - maxEntries + 1).clear()
        }
        current.add(event.toPersistedLine())
        rocksDB.put(handle, modelMigrationAuditLogKey, current.joinToString("\n").encodeToByteArray())
    }

    override suspend fun read(modelId: UInt, limit: Int): List<MigrationAuditEvent> {
        val handle = modelColumnFamiliesById[modelId] ?: return emptyList()
        return rocksDB.get(handle, modelMigrationAuditLogKey)
            ?.readMigrationAuditEvents(modelId, limit)
            .orEmpty()
    }
}
