package maryk.datastore.rocksdb.processors

import maryk.core.models.IsRootDataModel
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.references.IsPropertyReferenceForCache
import maryk.datastore.rocksdb.DBAccessor
import maryk.datastore.rocksdb.TableColumnFamilies
import maryk.datastore.rocksdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.rocksdb.processors.helpers.getValue
import maryk.datastore.rocksdb.processors.helpers.readVersionBytes
import maryk.datastore.shared.TypeIndicator
import maryk.datastore.shared.helpers.convertToValue
import maryk.datastore.shared.rootScalarReadProperty
import maryk.lib.extensions.compare.matchesRangePart
import maryk.rocksdb.ReadOptions

/** Reuse the last canonical string read by a current index candidate's filter. */
internal class IndexPredicateValue {
    private var candidate: ByteArray? = null
    private var keyOffset = 0
    private var reference: IsPropertyReference<*, *, *>? = null
    var version = 0uL
        private set
    lateinit var value: String
        private set

    fun <T : Any> matchString(
        model: IsRootDataModel,
        accessor: DBAccessor,
        families: TableColumnFamilies,
        options: ReadOptions,
        key: ByteArray,
        offset: Int,
        length: Int,
        property: IsPropertyReference<T, *, *>,
        test: (T?) -> Boolean,
    ): Boolean? {
        if (model.rootScalarReadProperty(property)?.definition !is StringDefinition) return null
        val qualifier = property.toStorageByteArray(key, offset, length)
        val decoded = accessor.getValue(families, options, null, qualifier) { bytes, start, size ->
            bytes.convertToValue(property, start, size).also { decoded ->
                // Plain canonical strings use the same strict UTF-8 decoder in
                // filtering and materialization. A decrypted buffer has no version header.
                if (decoded is String && start == VERSION_BYTE_SIZE && bytes[start] == TypeIndicator.NoTypeIndicator.byte) {
                    candidate = key
                    keyOffset = offset
                    reference = property
                    version = bytes.readVersionBytes()
                    value = decoded
                }
            }
        }
        return test(decoded)
    }

    fun forRow(key: ByteArray): IndexPredicateValue? =
        takeIf { candidate?.matchesRangePart(keyOffset, key) == true }

    fun matches(property: IsPropertyReferenceForCache<*, *>): Boolean = reference == property
}
