package maryk.datastore.shared

import maryk.core.properties.definitions.index.GeoHash
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.definitions.index.Normalize
import maryk.core.properties.definitions.index.Reversed
import maryk.core.properties.exceptions.AlreadySetException
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.IsPropertyReferenceWithParent
import maryk.core.properties.references.ObjectReferencePropertyReference
import maryk.core.values.IsValuesGetter

/** Protect key components that can change through a containing value or a mutable reference property. */
fun IsIndexable.captureNestedKeyParts(storedValues: () -> IsValuesGetter): ((IsValuesGetter) -> AlreadySetException?)? {
    val parts = guardedKeyParts()
    if (parts.isEmpty()) return null

    val before = storedValues()
    val original = parts.map { (part, reference) -> Triple(part, reference, part.toStorageByteArrays(before).singleOrNull()) }
    return { candidate ->
        original.firstOrNull { (part, _, bytes) ->
            !bytes.contentEquals(part.toStorageByteArrays(candidate).singleOrNull())
        }?.let { (_, reference, _) -> AlreadySetException(reference) }
    }
}

private fun IsIndexable.guardedKeyParts(): List<Pair<IsIndexable, AnyPropertyReference>> = when (this) {
    is Multiple -> references.flatMap { it.guardedKeyParts() }
    else -> keyPropertyReference()?.takeIf {
        (it is IsPropertyReferenceWithParent<*, *, *, *> && it.parentReference != null) ||
            (it is ObjectReferencePropertyReference<*, *, *, *> && (!it.propertyDefinition.final || !it.propertyDefinition.required))
    }?.let { listOf(this to it) }.orEmpty()
}

private fun IsIndexable.keyPropertyReference(): AnyPropertyReference? = when (this) {
    is GeoHash -> reference.keyPropertyReference()
    is Normalize -> reference.keyPropertyReference()
    is Reversed<*> -> reference
    else -> this as? AnyPropertyReference
}
