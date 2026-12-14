package maryk.core.properties.references

import maryk.core.exceptions.RequestException
import maryk.core.properties.definitions.IsPropertyDefinition

/** Property reference with parent */
interface IsPropertyReferenceWithParent<T : Any, out D : IsPropertyDefinition<T>, out P : AnyPropertyReference, V : Any> : IsPropertyReference<T, D, V> {
    val parentReference: P?

    override fun calculateStorageByteLength(): Int {
        val parent = storageParent()?.calculateStorageByteLength() ?: 0
        return parent + this.calculateSelfStorageByteLength()
    }

    override fun writeStorageBytes(writer: (byte: Byte) -> Unit) {
        storageParent()?.writeStorageBytes(writer)
        this.writeSelfStorageBytes(writer)
    }
}

/** Reject before the regular parent-first writer can emit a partial qualifier. */
internal fun AnyPropertyReference.rejectNonStoredReference(): Nothing {
    val reason = when (this) {
        is MapKeyReference<*, *, *> -> "A map key has no separate storage qualifier. Use toQualifierMatcher() for the entry."
        is IncMapAddIndexReference<*, *, *> -> "A pending map addition has no storage key. Use its allocated key after the change."
        else -> "A wildcard has no single storage qualifier. Use toQualifierMatcher() or select a concrete member."
    }
    throw RequestException("Cannot encode $completeName. $reason")
}

/** A physical qualifier addresses one record. Query matchers follow links one record at a time. */
private fun IsPropertyReferenceWithParent<*, *, *, *>.storageParent(): AnyPropertyReference? =
    parentReference.also {
        if (it is ObjectReferencePropertyReference<*, *, *, *>) {
            throw RequestException("Property $completeName belongs to a different record")
        }
    }
