package maryk.core.query.changes

import maryk.core.extensions.bytes.initIntByVar
import maryk.core.extensions.bytes.initULongByVar
import maryk.core.protobuf.ProtoBuf
import maryk.core.protobuf.WireType.LENGTH_DELIMITED
import maryk.core.protobuf.WireType.VAR_INT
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
            val cursor = versionedChangeFrames(bytes)
            while (cursor.advance()) visit(cursor.offset, cursor.length)
        }

        /** Walk encoded changes without decoding their values. The supplied bytes must stay unchanged. */
        fun versionedChangeFrames(bytes: ByteArray): VersionedChangeFrames = VersionedChangeFrames(bytes)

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

        override fun invoke(values: ObjectValues<DataObjectVersionedChange<*>, Companion>): DataObjectVersionedChange<IsRootDataModel> =
            values.construct(
                DataObjectVersionedChange<*>::key, DataObjectVersionedChange<*>::sortingKey,
                DataObjectVersionedChange<*>::changes, ::DataObjectVersionedChange
            )
    }
}

/** Forward cursor over the encoded changes of one record. */
class VersionedChangeFrames internal constructor(private val bytes: ByteArray) {
    private var position = 0
    private val readRecordByte: () -> Byte = {
        if (position >= bytes.size) throw ParseException("Truncated versioned record")
        bytes[position++]
    }
    var offset = 0
        private set
    var length = 0
        private set

    fun advance(): Boolean {
        while (position < bytes.size) {
            val field = ProtoBuf.readKey(readRecordByte)
            if (field.tag != DataObjectVersionedChange.changes.index || field.wireType != LENGTH_DELIMITED) {
                ProtoBuf.skipField(field, readRecordByte)
                continue
            }
            length = initIntByVar(readRecordByte)
            if (length < 0 || length > bytes.size - position) throw ParseException("Truncated versioned change")
            offset = position
            position += length
            return true
        }
        return false
    }

    fun readVersion(): ULong {
        var index = offset
        val end = offset + length
        fun read(): Byte {
            if (index >= end) throw ParseException("Truncated versioned change")
            return bytes[index++]
        }
        while (index < end) {
            val field = ProtoBuf.readKey(::read)
            if (field.tag == VersionedChanges.version.index && field.wireType == VAR_INT) return initULongByVar(::read)
            ProtoBuf.skipField(field, ::read)
        }
        throw ParseException("Missing version in encoded change")
    }
}
