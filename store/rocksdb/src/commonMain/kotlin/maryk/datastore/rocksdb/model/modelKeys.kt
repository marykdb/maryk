package maryk.datastore.rocksdb.model

internal val modelNameKey = byteArrayOf(0)
internal val modelVersionKey = byteArrayOf(1)
internal val modelDefinitionKey = byteArrayOf(2)
internal val modelDependentsDefinitionKey = byteArrayOf(3)
internal val modelMigrationStateKey = byteArrayOf(4)
internal val modelMigrationAuditLogKey = byteArrayOf(5)
internal val modelUpdateHistoryBackfillCompleteKey = byteArrayOf(6)
internal val modelReplicationTombstoneBackfillCompleteKey = byteArrayOf(7)
internal val modelHlcWatermarkKey = byteArrayOf(8)
internal val modelTransactionHlcWatermarkRepairCompleteKey = byteArrayOf(9)

internal val modelStorageFormatKey = "maryk.storage/source-schema-format".encodeToByteArray()

internal val modelMigrationTargetKey = "maryk.migration/target-schema".encodeToByteArray()
internal val modelInitializationSchemaKey = "maryk.migration/initial-schema".encodeToByteArray()
internal val modelInitializationNameKey = "maryk.migration/initial-name".encodeToByteArray()
internal val modelInitializationWithoutHandlerKey = "maryk.migration/initial-without-handler".encodeToByteArray()
internal val modelIndexTransitionKey = "maryk.migration/index-transition".encodeToByteArray()
internal val modelSecondaryIndexCoverageKey = "maryk.storage/secondary-index-coverage".encodeToByteArray()
internal val modelPendingHistoryDeletePrefix = "maryk.history/pending-hard-deletes/".encodeToByteArray()
internal val modelHistoryGapKey = "maryk.history/unretained-writes".encodeToByteArray()
