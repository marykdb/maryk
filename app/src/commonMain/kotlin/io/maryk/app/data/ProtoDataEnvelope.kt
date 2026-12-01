package io.maryk.app.data

import maryk.core.models.IsRootDataModel
import maryk.datastore.shared.migration.migrationTargetIdentity

// Neither a legacy Protobuf record nor a positive frame length starts with zero.
private val envelopeMagic = "\u0000Maryk-proto".encodeToByteArray()
private const val envelopeVersion: Byte = 1
private const val schemaIdentitySize = 32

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
): ByteArray = envelopeMagic + byteArrayOf(
    envelopeVersion,
    if (scope == DataImportScope.SINGLE) 1 else 2,
    if (includesHistory) 1 else 0,
) + migrationTargetIdentity(model)

internal fun ByteArray.readProtoDataEnvelope(): ProtoDataEnvelope? {
    if (size < envelopeMagic.size || !envelopeMagic.indices.all { this[it] == envelopeMagic[it] }) return null
    val schemaOffset = envelopeMagic.size + 3
    val payloadOffset = schemaOffset + schemaIdentitySize
    require(size >= payloadOffset) { "Truncated Maryk Protobuf export header." }
    require(this[envelopeMagic.size] == envelopeVersion) { "Unsupported Maryk Protobuf export version." }
    val scope = when (this[envelopeMagic.size + 1].toInt()) {
        1 -> DataImportScope.SINGLE
        2 -> DataImportScope.MULTIPLE
        else -> throw IllegalArgumentException("Invalid Maryk Protobuf export scope.")
    }
    val includesHistory = when (this[envelopeMagic.size + 2].toInt()) {
        0 -> false
        1 -> true
        else -> throw IllegalArgumentException("Invalid Maryk Protobuf export history mode.")
    }
    return ProtoDataEnvelope(scope, includesHistory, copyOfRange(schemaOffset, payloadOffset), payloadOffset)
}
