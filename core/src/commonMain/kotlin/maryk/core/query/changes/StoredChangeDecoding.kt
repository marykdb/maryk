package maryk.core.query.changes

import maryk.core.exceptions.RetiredPropertyReferenceException
import maryk.core.models.IsRootDataModel
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsEmbeddedObjectDefinition
import maryk.core.properties.definitions.IsSubDefinition
import maryk.core.properties.definitions.contextual.ContextualPropertyReferenceDefinition
import maryk.core.protobuf.BoundedProtoBufReader
import maryk.core.protobuf.ProtoBuf
import maryk.core.protobuf.WireType.LENGTH_DELIMITED
import maryk.core.query.RequestContext
import maryk.lib.exceptions.ParseException

/**
 * Decode a persisted change against the active schema. A pair targeting an
 * explicitly retired property is opaque, but its protobuf framing must be intact.
 * Empty revisions retain their version for replay.
 */
fun <DM : IsRootDataModel> DM.decodeStoredChange(bytes: ByteArray, context: RequestContext): DataObjectVersionedChange<DM> {
    require(context.dataModel === this) { "Stored change context belongs to another model" }
    fun read(): DataObjectVersionedChange<DM> {
        var offset = 0
        @Suppress("UNCHECKED_CAST")
        return DataObjectVersionedChange.Serializer.readProtoBuf(bytes.size, { bytes[offset++] }, context)
            .toDataObject() as DataObjectVersionedChange<DM>
    }
    val previousReference = context.reference
    return try {
        read()
    } catch (retired: RetiredPropertyReferenceException) {
        if (context.readingRetainedChangeReferences) throw retired
        context.reference = previousReference
        context.readingRetainedChangeReferences = true
        try {
            val decoded = read()
            decoded.copy(changes = decoded.changes.map { revision ->
                revision.copy(changes = revision.changes.filterNot { it.isEmptyReferenceChange() })
            })
        } finally {
            context.readingRetainedChangeReferences = false
        }
    }
}

internal fun <T : Any, CX : IsPropertyContext> IsSubDefinition<T, CX>.readStoredChangeListItem(
    length: Int,
    reader: () -> Byte,
    context: CX?,
    requestContext: RequestContext,
): T? {
    val item = this as? IsEmbeddedObjectDefinition<*, *, *, *>
    if (item?.dataModel?.get(1u)?.definition !is ContextualPropertyReferenceDefinition<*>) {
        return readTransportBytes(length, reader, context)
    }

    // These entries contain a reference followed by data using its definition.
    // Inspect the complete entry before dropping it so duplicate references and
    // a length extending into the next entry cannot hide a surviving operation.
    val bytes = ByteArray(length) { reader() }
    var offset = 0
    val message = BoundedProtoBufReader.create({ bytes[offset++] }, length, "Stored change item exceeds declared length")
    var sawReference = false
    var retired = false
    while (message.remaining > 0) {
        val field = ProtoBuf.readKey(message.read)
        if (field.tag != 1u) {
            ProtoBuf.skipField(field, message.read)
            continue
        }
        if (sawReference || field.wireType != LENGTH_DELIMITED) {
            throw ParseException("Invalid property reference in stored change")
        }
        val referenceLength = ProtoBuf.getLength(LENGTH_DELIMITED, message.read)
        val reference = BoundedProtoBufReader.create(message.read, referenceLength, "Stored change reference exceeds declared length")
        sawReference = true
        try {
            requireNotNull(requestContext.dataModel).getPropertyReferenceByBytes(referenceLength, reference.read, requestContext)
        } catch (_: RetiredPropertyReferenceException) {
            retired = true
            repeat(reference.remaining) { reference.readByte() }
        }
    }
    if (retired) return null

    offset = 0
    return readTransportBytes(length, { bytes[offset++] }, context)
}

private fun IsChange.isEmptyReferenceChange() = when (this) {
    is Change -> referenceValuePairs.isEmpty()
    is Check -> referenceValuePairs.isEmpty()
    is MultiTypeChange -> referenceTypePairs.isEmpty()
    is ListChange -> listValueChanges.isEmpty()
    is SetChange -> setValueChanges.isEmpty()
    is IncMapChange -> valueChanges.isEmpty()
    is IncMapAddition -> additions.isEmpty()
    else -> false
}
