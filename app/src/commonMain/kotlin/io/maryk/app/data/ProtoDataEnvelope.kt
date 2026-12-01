package io.maryk.app.data

import maryk.core.models.IsRootDataModel
import maryk.datastore.shared.ModelBoundProtoKind
import maryk.datastore.shared.modelBoundProtoHeader
import maryk.datastore.shared.readModelBoundProtoHeader

internal class ProtoDataSchemaMismatch(modelName: String) :
    IllegalArgumentException("Maryk Protobuf export schema does not match $modelName. Import with its original schema.")

internal class ProtoDataEnvelope(
    val scope: DataImportScope,
    val includesHistory: Boolean,
    val schemaIdentity: ByteArray,
    val payloadOffset: Int,
)

internal suspend fun protoDataHeader(
    model: IsRootDataModel,
    scope: DataImportScope,
    includesHistory: Boolean,
): ByteArray = modelBoundProtoHeader(model, when (scope) {
    DataImportScope.SINGLE -> if (includesHistory) ModelBoundProtoKind.SingleRecordHistory else ModelBoundProtoKind.SingleRecord
    DataImportScope.MULTIPLE -> if (includesHistory) ModelBoundProtoKind.MultipleRecordsHistory else ModelBoundProtoKind.MultipleRecords
})

internal fun ByteArray.readProtoDataEnvelope(): ProtoDataEnvelope? {
    val header = readModelBoundProtoHeader() ?: return null
    val (scope, includesHistory) = when (header.kind) {
        ModelBoundProtoKind.SingleRecord -> DataImportScope.SINGLE to false
        ModelBoundProtoKind.SingleRecordHistory -> DataImportScope.SINGLE to true
        ModelBoundProtoKind.MultipleRecords -> DataImportScope.MULTIPLE to false
        ModelBoundProtoKind.MultipleRecordsHistory -> DataImportScope.MULTIPLE to true
        ModelBoundProtoKind.SingleRecordValues -> throw IllegalArgumentException("Maryk Protobuf export has no record metadata.")
    }
    return ProtoDataEnvelope(scope, includesHistory, header.schemaIdentity, header.payloadOffset)
}
