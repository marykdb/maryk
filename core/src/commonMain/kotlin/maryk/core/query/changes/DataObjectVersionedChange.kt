package maryk.core.query.changes

import maryk.core.extensions.bytes.initIntByVar
import maryk.core.protobuf.ProtoBuf
import maryk.core.protobuf.WireType.LENGTH_DELIMITED
import maryk.lib.exceptions.ParseException

import maryk.core.exceptions.ContextNotFoundException
import maryk.core.models.IsRootDataModel
import maryk.core.models.QueryModel
import maryk.core.properties.definitions.EmbeddedObjectDefinition
import maryk.core.properties.definitions.contextual.ContextualReferenceDefinition
import maryk.core.properties.definitions.flexBytes
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.wrapper.contextual
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.query.RequestContext
import maryk.core.values.ObjectValues

/**
 * Contains versioned [changes] for a specific DataObject by [key]
 */
data class DataObjectVersionedChange<out DM : IsRootDataModel>(
    val key: Key<DM>,
    val sortingKey: Bytes? = null,
    val changes: List<VersionedChanges>
) {
    companion object : QueryModel<DataObjectVersionedChange<*>, Companion>() {
        /** Visits the encoded [VersionedChanges] frames in an owned archive record. */
        fun forEachVersionedChangeFrame(bytes: ByteArray, visit: (offset: Int, length: Int) -> Unit) {
            var offset = 0
            fun read(): Byte {
                if (offset >= bytes.size) throw ParseException("Truncated versioned record")
                return bytes[offset++]
            }
            while (offset < bytes.size) {
                val field = ProtoBuf.readKey(::read)
                if (field.tag == changes.index && field.wireType == LENGTH_DELIMITED) {
                    val length = initIntByVar(::read)
                    if (length < 0 || length > bytes.size - offset) throw ParseException("Truncated versioned change")
                    visit(offset, length)
                    offset += length
                } else {
                    ProtoBuf.skipField(field, ::read)
                }
            }
        }

        val key by contextual(
            index = 1u,
            getter = DataObjectVersionedChange<*>::key,
            definition = ContextualReferenceDefinition<RequestContext>(
                contextualResolver = {
                    it?.dataModel as? IsRootDataModel ?: throw ContextNotFoundException()
                }
            )
        )

        val sortingKey by flexBytes(
            index = 2u,
            getter = DataObjectVersionedChange<*>::sortingKey,
            default = null,
            required = false
        )

        val changes by list(
            index = 3u,
            getter = DataObjectVersionedChange<*>::changes,
            default = emptyList(),
            valueDefinition = EmbeddedObjectDefinition(
                dataModel = { VersionedChanges }
            )
        )

        override fun invoke(values: ObjectValues<DataObjectVersionedChange<*>, Companion>) = DataObjectVersionedChange<IsRootDataModel>(
            key = values(1u),
            sortingKey = values(2u),
            changes = values(3u)
        )
    }
}
