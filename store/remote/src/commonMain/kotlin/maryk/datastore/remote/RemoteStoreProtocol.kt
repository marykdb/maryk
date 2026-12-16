package maryk.datastore.remote

internal object RemoteStoreProtocol {
    const val valueStorageFormatHeader = "X-Maryk-Value-Storage-Format"
    const val contentType = "application/x-maryk-protobuf"
    const val streamContentType = "application/x-maryk-protobuf-stream"
    const val executeProtocolHeader = "X-Maryk-Execute-Protocol"
    const val bytePagesHeader = "X-Maryk-Byte-Pages-V1"
    const val scanPageHeader = "X-Maryk-Scan-Page-V1"
    const val batchExecuteProtocol = "2"
    const val orderedViewHeader = "X-Maryk-Ordered-View"
    const val sharedOrderedViewVersion = "1"
    const val smallBatchResponseBytes = 16 * 1024
    const val flowProtocolHeader = "X-Maryk-Flow-Protocol"
    const val resumableFlowProtocol = "2"
    const val flowGapHeader = "X-Maryk-Flow-Gap"
    const val flowGapVersion = "1"
    const val flowGapLength = -1
    val flowGapFrame = byteArrayOf(-1, -1, -1, -1)
    const val mutationOutcomeHeader = "X-Maryk-Mutation-Outcome"
    const val completedRequestCountHeader = "X-Maryk-Completed-Request-Count"
    const val readBudgetExceededHeader = "X-Maryk-Read-Budget-Exceeded"
    const val readBudgetExceededVersion = "1"

    const val infoPath = "/v1/info"
    const val infoVersionHeader = "X-Maryk-Info-Version"
    const val readCapabilitiesInfoVersion = "2"
    const val executePath = "/v1/execute"
    const val transactionReceiptPath = "/v1/transaction-receipt"
    const val transactionReceiptStoreHeader = "X-Maryk-Receipt-Store"
    const val transactionReceiptOriginHeader = "X-Maryk-Receipt-Origin"
    const val scanRowsPath = "/v1/scan-rows"
    const val scanRowsHeader = "X-Maryk-Scan-Rows-V1"
    const val flowPath = "/v1/flow"
    const val stateBackupPath = "/v1/state-backup"
    const val stateBackupCancelPath = "/v1/state-backup-cancel"
    const val stateRestorePath = "/v1/state-restore"
    const val stateSchemaHeader = "X-Maryk-State-Schema"
    const val schemaBoundRequestContentType = "application/x-maryk-schema-bound-request"
    const val schemaBoundUpdateContentType = "application/x-maryk-schema-bound-update"
    const val stateStreamContentType = "application/x-maryk-state-backup-stream"
    const val stateArchiveContentType = "application/x-maryk-state-backup-v2"
    const val restoreVersionPath = "/v1/restore-version"
    // Protobuf acknowledgement: bool committed = 1.
    val restoreVersionAcknowledgement = byteArrayOf(8, 1)
    const val restoreTargetAbsencePath = "/v1/restore-target-absence"
    const val restoreTargetEmptyPath = "/v1/restore-target-empty"
    const val restoreTargetCreationsContentType = "application/vnd.maryk.restore-creations"
    const val restoreTargetKeysContentType = "application/octet-stream"
    // Protobuf acknowledgement: bool verified = 1.
    val restoreTargetVerificationAcknowledgement = byteArrayOf(8, 1)
    const val processUpdatePath = "/v1/process-update"
    const val historyAllocationsPath = "/v1/history-allocations"
    const val historyBackupCoveragePath = "/v1/history-backup-coverage"
    const val retainedDeletedLifetimesPath = "/v1/retained-deleted-lifetimes"
    const val snapshotVersionPath = "/v1/snapshot-version"
    const val migrationsPath = "/v1/admin/migrations"
}
