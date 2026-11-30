package maryk.datastore.shared.helpers

import maryk.core.exceptions.StorageException
import maryk.core.properties.definitions.IsSimpleValueDefinition
import maryk.core.properties.enum.MultiTypeEnum
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.references.SimpleTypedValueReference
import maryk.core.properties.types.TypedValue
import maryk.datastore.shared.readValue

/** Convert a byte array from [offset] until [length] with [reference] to a value of [T] */
fun <T : Any> ByteArray.convertToValue(
    reference: IsPropertyReference<T, *, *>,
    offset: Int = 0,
    length: Int = this.size - offset
): T = convertToValueOrNull(reference, offset, length)
    ?: missingStoredValue(reference)

/** Convert a byte array from [offset] until [length] with [reference] to a nullable value of [T] */
fun <T : Any> ByteArray.convertToValueOrNull(
    reference: IsPropertyReference<T, *, *>,
    offset: Int = 0,
    length: Int = this.size - offset
): T? {
    var readIndex = offset
    val reader = {
        this[readIndex++]
    }

    if (reference is SimpleTypedValueReference<*, *, *>) {
        val storedValue = readValue(reference.parentReference!!.propertyDefinition, reader) {
            length - readIndex + offset
        }
        return readStoredSimpleTypeValue(reference, storedValue)
    }

    val value = readValue(reference.comparablePropertyDefinition, reader) {
        length - readIndex + offset
    }

    @Suppress("UNCHECKED_CAST")
    return if (value == Unit) null else value as T?
}

/** Resolve a scalar branch from a stored typed payload or a complex sibling's type marker. */
fun <T : Any> readStoredSimpleTypeValue(reference: SimpleTypedValueReference<*, *, *>, storedValue: Any?): T? {
    if (storedValue is TypedValue<*, *> && storedValue.value != Unit) {
        @Suppress("UNCHECKED_CAST")
        return if (storedValue.type == reference.type) storedValue.value as T else null
    }
    if (storedValue is MultiTypeEnum<*> && storedValue.index != reference.type.index) {
        val definition = storedValue.definition
        if (definition != null && definition !is IsSimpleValueDefinition<*, *>) return null
    }
    throw StorageException("Invalid stored simple type payload for ${reference.completeName}")
}

/** Read a stored aggregation value, treating an inactive simple type branch as absent. */
fun <T : Any> ByteArray.convertToAggregationValue(
    reference: IsPropertyReference<T, *, *>,
    offset: Int,
    length: Int,
): T? {
    val value = convertToValueOrNull(reference, offset, length)
    return if (value == null && reference !is SimpleTypedValueReference<*, *, *>) {
        missingStoredValue(reference)
    } else {
        value
    }
}

private fun missingStoredValue(reference: IsPropertyReference<*, *, *>): Nothing =
    throw NullPointerException("Could not decode non-null value for ${reference.completeName}")
