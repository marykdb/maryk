package maryk.core.properties.references

import maryk.core.exceptions.DefNotFoundException
import maryk.core.exceptions.RetiredPropertyReferenceException
import maryk.core.models.IsDataModel
import maryk.core.models.IsValuesDataModel

internal fun IsDataModel?.missingPropertyReference(index: UInt, message: String): Nothing {
    if (this is IsValuesDataModel && index in Meta.reservedIndices.orEmpty()) {
        throw RetiredPropertyReferenceException(message)
    }
    throw DefNotFoundException(message)
}

/** Resolve retained storage qualifiers, omitting only explicitly retired fields. */
fun IsDataModel.getRetainedPropertyReference(length: Int, reader: () -> Byte): AnyPropertyReference? =
    try {
        getPropertyReferenceByStorageBytes(length, reader)
    } catch (_: RetiredPropertyReferenceException) {
        null
    }
