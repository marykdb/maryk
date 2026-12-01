package maryk.datastore.shared

import maryk.core.models.IsRootDataModel
import maryk.datastore.shared.migration.migrationTargetIdentity

// Neither a legacy Protobuf record nor a positive frame length starts with zero.
private val envelopeMagic = "\u0000Maryk-proto".encodeToByteArray()
private const val envelopeVersion: Byte = 1
private const val identitySize = 32

/** Transport forms supported by the schema-bound data export header. */
enum class ModelBoundProtoKind(internal val scope: Byte, internal val history: Byte) {
    SingleRecord(1, 0),
    SingleRecordHistory(1, 1),
    MultipleRecords(2, 0),
    MultipleRecordsHistory(2, 1),
    SingleRecordValues(3, 0),
}

class ModelBoundProtoHeader internal constructor(
    val kind: ModelBoundProtoKind,
    val schemaIdentity: ByteArray,
    val payloadOffset: Int,
)

suspend fun modelBoundProtoHeader(model: IsRootDataModel, kind: ModelBoundProtoKind): ByteArray =
    modelBoundProtoHeader(migrationTargetIdentity(model), kind)

fun modelBoundProtoHeader(schemaIdentity: ByteArray, kind: ModelBoundProtoKind): ByteArray {
    require(schemaIdentity.size == identitySize) { "Invalid Maryk Protobuf schema identity length." }
    return envelopeMagic + byteArrayOf(envelopeVersion, kind.scope, kind.history) + schemaIdentity
}

fun ByteArray.readModelBoundProtoHeader(): ModelBoundProtoHeader? {
    if (size < envelopeMagic.size || !envelopeMagic.indices.all { this[it] == envelopeMagic[it] }) return null
    val schemaOffset = envelopeMagic.size + 3
    val payloadOffset = schemaOffset + identitySize
    require(size >= payloadOffset) { "Truncated Maryk Protobuf export header." }
    require(this[envelopeMagic.size] == envelopeVersion) { "Unsupported Maryk Protobuf export version." }
    val scope = this[envelopeMagic.size + 1]
    val history = this[envelopeMagic.size + 2]
    val kind = requireNotNull(ModelBoundProtoKind.entries.firstOrNull { it.scope == scope && it.history == history }) {
        "Invalid Maryk Protobuf export scope or history mode."
    }
    return ModelBoundProtoHeader(kind, copyOfRange(schemaOffset, payloadOffset), payloadOffset)
}
