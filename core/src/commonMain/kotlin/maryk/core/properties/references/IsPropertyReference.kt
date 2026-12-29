package maryk.core.properties.references

import maryk.core.processors.datastore.matchers.IsFuzzyMatcher
import maryk.core.processors.datastore.matchers.IsQualifierMatcher
import maryk.core.processors.datastore.matchers.QualifierExactMatcher
import maryk.core.processors.datastore.matchers.QualifierFuzzyMatcher
import maryk.core.processors.datastore.matchers.ReferencedQualifierMatcher
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.definitions.wrapper.IsValueDefinitionWrapper
import maryk.core.protobuf.WriteCacheReader
import maryk.core.protobuf.WriteCacheWriter

typealias AnyPropertyReference = IsPropertyReference<*, *, *>
typealias TypedPropertyReference<T> = IsPropertyReference<T, IsPropertyDefinition<T>, *>
typealias AnyOutPropertyReference = TypedPropertyReference<out Any>
typealias AnySpecificWrappedPropertyReference = IsPropertyReference<Any, IsDefinitionWrapper<Any, *, *, *>, *>
typealias AnyValuePropertyReference = IsPropertyReference<*, IsValueDefinitionWrapper<*, *, IsPropertyContext, *>, *>

/**
 * Abstract for reference to a property of type [T] defined by [D] in Values [V]
 */
interface IsPropertyReference<T : Any, out D : IsPropertyDefinition<T>, V : Any> : IsPropertyReferenceForCache<T, D> {
    val completeName: String
    override val propertyDefinition: D

    /** Wrapper could be passed. This makes sure it is the lowest property definition. */
    val comparablePropertyDefinition: D
        get() =
            this.propertyDefinition.let {
                if (it is IsValueDefinitionWrapper<*, *, *, *>) {
                    @Suppress("UNCHECKED_CAST")
                    it.definition as D
                } else {
                    it
                }
            }

    /**
     * Calculate the transport length of encoding this reference
     * and stores result in [cacher] if relevant
     */
    fun calculateTransportByteLength(cacher: WriteCacheWriter): Int

    /**
     * Write transport bytes of property reference to [writer] and gets any needed
     * cached values from [cacheGetter]
     */
    fun writeTransportBytes(cacheGetter: WriteCacheReader, writer: (byte: Byte) -> Unit)

    /** Calculate the storage length of encoding only this reference */
    fun calculateSelfStorageByteLength(): Int

    /** Write storage bytes of only property reference to [writer] */
    fun writeSelfStorageBytes(writer: (byte: Byte) -> Unit)

    /** Calculate the storage length of encoding this reference and parents */
    fun calculateStorageByteLength(): Int

    /** Write storage bytes of property reference and parents to [writer] */
    fun writeStorageBytes(writer: (byte: Byte) -> Unit)

    /** Resolve the value from the given [values] */
    fun resolve(values: V): T?

    /** Get [value] with the reference */
    fun resolveFromAny(value: Any): Any

    /** Unwraps the references into an ordered list with parent to children */
    @Suppress("UNCHECKED_CAST")
    fun unwrap(
        listToUse: MutableList<IsPropertyReference<*, *, *>>? = null
    ): List<IsPropertyReference<*, *, in Any>> {
        val refList =
            (listToUse?.also { it.clear(); it.add(this) } ?: mutableListOf(this)) as MutableList<IsPropertyReference<*, *, in Any>>

        var ref = this as IsPropertyReference<*, *, in Any>
        while (ref is IsPropertyReferenceWithParent<*, *, *, *> && ref.parentReference != null) {
            ref = ref.parentReference as IsPropertyReference<*, *, in Any>
            refList.add(0, ref)
        }
        return refList
    }

    /** Convert property reference to a ByteArray */
    fun toStorageByteArray(): ByteArray {
        var index = 0
        val referenceToCompareTo = ByteArray(this.calculateStorageByteLength())
        this.writeStorageBytes { referenceToCompareTo[index++] = it }
        return referenceToCompareTo
    }

    /** Convert property reference to a ByteArray with [prefixBytes] as start */
    fun toStorageByteArray(prefixBytes: ByteArray, offset: Int = 0, length: Int = prefixBytes.size): ByteArray {
        if (offset < 0 || length < 0 || offset > prefixBytes.size || length > prefixBytes.size - offset) {
            throw IndexOutOfBoundsException("Range [$offset, ${offset.toLong() + length}) out of bounds for size ${prefixBytes.size}")
        }
        val referenceLength = this.calculateStorageByteLength()
        require(referenceLength >= 0) { "Reference storage length cannot be negative: $referenceLength" }
        require(length <= Int.MAX_VALUE - referenceLength) { "Combined reference storage length exceeds Int range" }

        val referenceToCompareTo = ByteArray(length + referenceLength)
        prefixBytes.copyInto(referenceToCompareTo, 0, offset, offset + length)
        var index = length
        this.writeStorageBytes { referenceToCompareTo[index++] = it }
        return referenceToCompareTo
    }

    fun toQualifierMatcher(childMatcher: ReferencedQualifierMatcher? = null): IsQualifierMatcher {
        val bytes = mutableListOf<Byte>()
        val byteArrays = mutableListOf<ByteArray>()
        val fuzzyMatchers = mutableListOf<IsFuzzyMatcher>()

        var ref: IsPropertyReference<*, *, *> = this
        var lastRef: IsPropertyReference<*, *, *>? = null
        var referenceRef: ObjectReferencePropertyReference<*, *, *, *>? = null

        var writeIndex = 0
        while (ref !== lastRef) {
            if (ref is IsFuzzyReference) {
                val member = when (ref) {
                    is MapAnyKeyReference<*, *, *> -> ref.mapDefinition.valueDefinition
                    is MapAnyValueReference<*, *, *> -> ref.mapDefinition.valueDefinition
                    is ListAnyItemReference<*, *> -> ref.propertyDefinition.valueDefinition
                    else -> null
                }
                member?.anonymousCollectionReferenceType()?.let { bytes.add(0, it.value) }
                if (bytes.isNotEmpty() || fuzzyMatchers.isNotEmpty()) {
                    byteArrays.add(0, bytes.toByteArray())
                    bytes.clear()
                }
                fuzzyMatchers.add(0, ref.fuzzyMatcher())
            } else {
                ref.writeSelfStorageBytes {
                    bytes.add(writeIndex++, it)
                }
            }
            writeIndex = 0

            lastRef = ref
            if (ref is IsPropertyReferenceWithParent<*, *, *, *> && ref.parentReference != null) {
                ref.parentReference!!.let {
                    if (it is ObjectReferencePropertyReference<*, *, *, *>) {
                        referenceRef = it
                    } else {
                        ref = it
                    }
                }
            }
        }

        if(bytes.isNotEmpty()) {
            byteArrays.add(0, bytes.toByteArray())
        }

        // Resolve type checks and structural ancestors in the record owning this qualifier.
        val localReference = referenceRef?.let { link ->
            link.propertyDefinition.dataModel.getPropertyReferenceByName(completeName.removePrefix(link.completeName + "."))
        } ?: this
        val resultingMatcher = if (fuzzyMatchers.isEmpty()) {
            QualifierExactMatcher(
                reference = localReference,
                qualifier = bytes.toByteArray(),
                referencedQualifierMatcher = childMatcher
            )
        } else {
            QualifierFuzzyMatcher(
                reference = localReference,
                qualifierParts = byteArrays,
                fuzzyMatchers = fuzzyMatchers,
                referencedQualifierMatcher = childMatcher
            )
        }

        // If it encounters reference, wrap. Otherwise, return resultingMatcher.
        return referenceRef?.toQualifierMatcher(
            ReferencedQualifierMatcher(referenceRef, resultingMatcher)
        ) ?: resultingMatcher
    }
}

/** Keep an intermediate collection intact for its next selector. Terminal projections collect their results. */
internal fun AnyPropertyReference.resolvePath(start: Any, flattenTerminalCollections: Boolean = false): Any? {
    // A direct field has no ancestors or fuzzy traversal. Keep custom resolution intact.
    if (start is maryk.core.values.AbstractValues<*, *> &&
        this is IsPropertyReferenceForValues<*, *, *, *> && parentReference == null
    ) return resolve(start)
    var current = start
    val path = unwrap().iterator()
    while (path.hasNext()) {
        val part = path.next()
        current = part.resolve(current) ?: return null
        if (part is IsFuzzyReference && path.hasNext()) {
            return path.resolveMembers(current as Collection<*>, flattenTerminalCollections)
        }
    }
    return current
}

// Keep this traversal separate so Kotlin/Native debug builds check each selector's own type.
private fun Iterator<IsPropertyReference<*, *, in Any>>.resolveMembers(
    members: Collection<*>,
    flattenTerminalCollections: Boolean,
): Collection<*> {
    var current = members
    while (hasNext()) {
        val part = next()
        val terminal = !hasNext()
        val flattenCollections = part is IsFuzzyReference || terminal && flattenTerminalCollections
        val inputs = current
        current = buildList {
            for (item in inputs) {
                val resolved = item?.let { part.resolve(it) } ?: continue
                if (resolved is Collection<*> && (flattenCollections || terminal && resolved is List<*>)) {
                    resolved.filterNotNullTo(this)
                } else {
                    add(resolved)
                }
            }
        }
    }
    return current
}

/** Test each resolved wildcard branch, keeping a named terminal collection as one value. */
internal fun AnyPropertyReference.matchesFilterValue(start: Any, matches: (Any?) -> Boolean): Boolean =
    unwrap().matchesFilterValue(start, 0, matches)

private fun List<IsPropertyReference<*, *, in Any>>.matchesFilterValue(
    start: Any,
    startIndex: Int,
    matches: (Any?) -> Boolean,
): Boolean {
    var current = start
    for (index in startIndex until size) {
        val part = this[index]
        if (part is IsFuzzyReference) {
            val members = part.filterMembers(current) ?: return startIndex == 0 && matches(null)
            return members.any { member ->
                member != null && matchesFilterValue(member, index + 1, matches)
            }
        }
        // A missing concrete path may match null. A missing member path contributes no candidate.
        current = part.resolve(current) ?: return startIndex == 0 && matches(null)
    }
    return matches(current)
}

/** Built-in member selectors can traverse their backing collection directly. */
private fun IsPropertyReference<*, *, in Any>.filterMembers(value: Any): Collection<*>? {
    val reference: AnyPropertyReference = this
    return when (reference) {
        is MapAnyKeyReference<*, *, *> -> (value as Map<*, *>).keys
        is MapAnyValueReference<*, *, *> -> (value as Map<*, *>).values
        is SetAnyValueReference<*, *> -> value as Set<*>
        else -> resolve(value) as Collection<*>?
    }
}
