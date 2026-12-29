package maryk.core.properties.exceptions

import maryk.core.exceptions.ContextNotFoundException
import maryk.core.models.BaseDataModel
import maryk.core.models.IsObjectDataModel
import maryk.core.properties.definitions.EmbeddedObjectDefinition
import maryk.core.properties.definitions.IsSerializablePropertyDefinition
import maryk.core.properties.definitions.contextual.ContextualPropertyReferenceDefinition
import maryk.core.properties.definitions.wrapper.contextual
import maryk.core.properties.exceptions.ValidationExceptionType.ALREADY_EXISTS
import maryk.core.properties.exceptions.ValidationExceptionType.ALREADY_SET
import maryk.core.properties.exceptions.ValidationExceptionType.INVALID_SIZE
import maryk.core.properties.exceptions.ValidationExceptionType.INVALID_VALUE
import maryk.core.properties.exceptions.ValidationExceptionType.NOT_ENOUGH_ITEMS
import maryk.core.properties.exceptions.ValidationExceptionType.OUT_OF_RANGE
import maryk.core.properties.exceptions.ValidationExceptionType.REQUIRED
import maryk.core.properties.exceptions.ValidationExceptionType.TOO_MANY_ITEMS
import maryk.core.properties.exceptions.ValidationExceptionType.UMBRELLA
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.references.IsPropertyReferenceWithParent
import maryk.core.protobuf.WriteCache
import maryk.core.query.RequestContext
import maryk.lib.bytes.calculateUTF8ByteLength
import maryk.lib.exceptions.ParseException

/** Validation Exception with newMessage for properties */
abstract class ValidationException internal constructor(
    newMessage: String
) : Exception(
    newMessage
) {
    internal constructor(
        reason: String?,
        reference: AnyPropertyReference?
    ) : this(
        newMessage = "Property «${reference?.completeName}» $reason"
    )

    internal abstract val validationExceptionType: ValidationExceptionType
}

internal fun <DO : ValidationException> IsObjectDataModel<DO>.addReference(
    getter: (DO) -> AnyPropertyReference?
) =
    this.contextual<AnyPropertyReference, AnyPropertyReference?, RequestContext, ContextualPropertyReferenceDefinition<RequestContext>, DO>(
        index = 1u,
        getter = { value -> serializableValidationReference(getter(value)) },
        definition = ContextualPropertyReferenceDefinition<RequestContext>(
            required = false,
            contextualResolver = {
                it?.dataModel as? BaseDataModel<*>?
                    ?: throw ContextNotFoundException()
            }
        ),
        capturer = { context, value ->
            @Suppress("UNCHECKED_CAST")
            context.reference = value as IsPropertyReference<*, IsSerializablePropertyDefinition<*, *>, *>
        }
    )

/** Invalid key/member text cannot itself be encoded in a validation response. */
internal fun serializableValidationReference(reference: AnyPropertyReference?): AnyPropertyReference? {
    var candidate = reference
    while (candidate != null) {
        try {
            candidate.completeName.calculateUTF8ByteLength()
            candidate.calculateTransportByteLength(WriteCache())
            return candidate
        } catch (_: IllegalArgumentException) {
            candidate = (candidate as? IsPropertyReferenceWithParent<*, *, *, *>)?.parentReference
        } catch (_: ParseException) {
            candidate = (candidate as? IsPropertyReferenceWithParent<*, *, *, *>)?.parentReference
        } catch (_: ClassCastException) {
            candidate = (candidate as? IsPropertyReferenceWithParent<*, *, *, *>)?.parentReference
        }
    }
    return null
}

internal val mapOfValidationExceptionDefinitions = mapOf(
    ALREADY_EXISTS to EmbeddedObjectDefinition(dataModel = { AlreadyExistsException }),
    ALREADY_SET to EmbeddedObjectDefinition(dataModel = { AlreadySetException }),
    INVALID_SIZE to EmbeddedObjectDefinition(dataModel = { InvalidSizeException }),
    INVALID_VALUE to EmbeddedObjectDefinition(dataModel = { InvalidValueException }),
    OUT_OF_RANGE to EmbeddedObjectDefinition(dataModel = { OutOfRangeException }),
    REQUIRED to EmbeddedObjectDefinition(dataModel = { RequiredException }),
    NOT_ENOUGH_ITEMS to EmbeddedObjectDefinition(dataModel = { NotEnoughItemsException }),
    TOO_MANY_ITEMS to EmbeddedObjectDefinition(dataModel = { TooManyItemsException }),
    UMBRELLA to EmbeddedObjectDefinition(dataModel = { ValidationUmbrellaException })
)
