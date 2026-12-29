package maryk.core.properties.exceptions

import maryk.core.models.SimpleQueryModel
import maryk.core.models.getters.number
import maryk.core.properties.definitions.string
import maryk.core.properties.exceptions.ValidationExceptionType.INVALID_SIZE
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.types.numeric.UInt32
import maryk.core.values.SimpleObjectValues

/**
 * Exception for property with [value] referred by [reference]
 * which got a wrong new size outside [min] and [max].
 */
data class InvalidSizeException internal constructor(
    val reference: AnyPropertyReference?,
    val value: String,
    val min: UInt?,
    val max: UInt?
) : ValidationException(
    reference = reference,
    reason = "has incorrect size: «$value» with size limits [$min,$max]"
) {
    override val validationExceptionType = INVALID_SIZE

    internal companion object : SimpleQueryModel<InvalidSizeException>() {
        val reference by addReference(InvalidSizeException::reference)
        val value by string(2u, InvalidSizeException::value)
        val min by number(3u, UInt32, InvalidSizeException::min, required = false)
        val max by number(4u, UInt32, InvalidSizeException::max, required = false)

        override fun invoke(values: SimpleObjectValues<InvalidSizeException>) =
            values.construct(reference, value, min, max, ::InvalidSizeException)
    }
}
