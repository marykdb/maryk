package maryk.core.properties.definitions.index

import maryk.core.extensions.bytes.calculateVarByteLength
import maryk.core.extensions.bytes.writeVarBytes
import maryk.core.models.IsRootDataModel
import maryk.core.properties.exceptions.ValidationException
import maryk.core.properties.types.Bytes
import maryk.core.values.IsValuesGetter
import maryk.lib.bytes.combineToByteArray
import maryk.lib.exceptions.ParseException

/**
 * Defines this item is usable to describe an Index Key
 */
interface IsIndexable {
    val indexKeyPartType: IndexKeyPartType<IsIndexable>
    val referenceStorageByteArray: Bytes
    val indexPartCount: Int get() = 1

    /** Convert indexable to a ByteArray so it can be referenced */
    fun toStorageByteArrayForIndex(values: IsValuesGetter, key: ByteArray? = null): ByteArray? =
        toStorageByteArraysForIndex(values, key).firstOrNull()

    /** Convert indexable to one or more ByteArrays for index entries */
    fun toStorageByteArraysForIndex(values: IsValuesGetter, key: ByteArray? = null): List<ByteArray> = try {
        indexComponents(values).map { valueBytes ->
            val length = valueBytes.size
            combineToByteArray(
                valueBytes,
                ByteArray(length.calculateVarByteLength()).also { lengthBytes ->
                    var index = 0
                    length.writeVarBytes { lengthBytes[index++] = it }
                },
                key ?: ByteArray(0)
            )
        }
    } catch (_: ValidationException) {
        emptyList()
    } catch (_: ParseException) {
        emptyList()
    }

    /** Emits one ByteArray for every index entry without retaining all entries. */
    fun forEachStorageByteArrayForIndex(
        values: IsValuesGetter,
        key: ByteArray? = null,
        emit: (ByteArray) -> Unit
    ) {
        toStorageByteArraysForIndex(values, key).forEach(emit)
    }

    /** Convert indexable value bytes without index key lengths */
    fun toStorageByteArrays(values: IsValuesGetter): List<ByteArray> = try {
        val bytes = mutableListOf<Byte>()
        this.writeStorageBytes(values) { bytes += it }
        listOf(bytes.toByteArray())
    } catch (_: ValidationException) {
        emptyList()
    } catch (_: ParseException) {
        emptyList()
    }

    /** Emits value bytes without index key lengths without retaining all values. */
    fun forEachStorageByteArray(values: IsValuesGetter, emit: (ByteArray) -> Unit) {
        toStorageByteArrays(values).forEach(emit)
    }

    /** Calculate byte length for reference to this indexable */
    fun calculateReferenceStorageByteLength(): Int

    /** Write storage bytes for reference to this indexable with [writer] */
    fun writeReferenceStorageBytes(writer: (Byte) -> Unit)

    /** Calculates the byte size of the storage bytes for index for [values] and [keySize] */
    fun calculateStorageByteLengthForIndex(values: IsValuesGetter, keySize: Int? = null): Int

    /**
     * Write bytes for storage of indexable for [values] to [writer]
     * Adds lengths and [key] to the end
     * Throws RequiredException if values are missing
     */
    fun writeStorageBytesForIndex(values: IsValuesGetter, key: ByteArray?, writer: (byte: Byte) -> Unit)

    /**
     * Write bytes for storage of indexable for [values] to [writer]
     * Throws RequiredException if values are missing
     */
    fun writeStorageBytes(values: IsValuesGetter, writer: (byte: Byte) -> Unit)

    /** Checks if [dataModel] is compatible with this indexable */
    fun isCompatibleWithModel(dataModel: IsRootDataModel): Boolean
}

/**
 * Checks whether this key definition has the same persisted encoding as [other].
 *
 * Migration decisions must use this canonical signature instead of Kotlin object equality,
 * because stored definitions are reconstructed as different object instances.
 */
internal fun IsIndexable.hasSameKeyEncodingAs(other: IsIndexable): Boolean = when {
    this is Multiple && other is Multiple ->
        references.size == other.references.size && references.indices.all { references[it].hasSameKeyEncodingAs(other.references[it]) }
    this is ReferenceToMax<*> && other is ReferenceToMax<*> ->
        referenceStorageByteArray == other.referenceStorageByteArray &&
            missingValueStorageBytes().contentEquals(other.missingValueStorageBytes())
    else -> referenceStorageByteArray == other.referenceStorageByteArray
}

/** Whether the secondary namespace and the encoding of its entries are both unchanged. */
fun IsIndexable.hasSameIndexEncodingAs(other: IsIndexable): Boolean =
    referenceStorageByteArray == other.referenceStorageByteArray && hasSameKeyEncodingAs(other)

/** Whether rows written under [storedModel] can contribute entries under this descriptor. */
internal fun IsIndexable.canIndexStoredRecords(storedModel: IsRootDataModel): Boolean = when (this) {
    is AnyOf -> references.any { it.canIndexStoredRecords(storedModel) }
    is Multiple -> references.all { it.canIndexStoredRecords(storedModel) }
    is ReferenceToMax<*> -> isCompatibleWithModel(storedModel) || missingValueStorageBytes() != null
    else -> isCompatibleWithModel(storedModel)
}

/** Convert indexable to a ByteArray so it can be referenced */
internal fun IsIndexable.toReferenceStorageByteArray(): ByteArray {
    var index = 0
    val referenceToCompareTo = ByteArray(this.calculateReferenceStorageByteLength())
    this.writeReferenceStorageBytes { referenceToCompareTo[index++] = it }
    return referenceToCompareTo
}
