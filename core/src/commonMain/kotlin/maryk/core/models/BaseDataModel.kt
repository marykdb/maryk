package maryk.core.models

import kotlinx.collections.immutable.persistentListOf
import maryk.core.definitions.MarykPrimitive
import maryk.core.exceptions.DefNotFoundException
import maryk.core.extensions.bytes.initUIntByVar
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.HasDefaultValueDefinition
import maryk.core.properties.references.splitReferenceName
import maryk.core.properties.definitions.IsListDefinition
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.IsUsableInMultiType
import maryk.core.properties.definitions.wrapper.AnyTypedDefinitionWrapper
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.enum.TypeEnum
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.HasEmbeddedPropertyReference
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.references.ListAnyItemReference
import maryk.core.properties.references.ListAnyValuePropertyReference
import maryk.core.properties.references.ObjectReferencePropertyReference
import maryk.core.properties.references.requireNamedStorageType
import maryk.core.properties.references.decodeStorageIndex
import maryk.core.properties.references.missingPropertyReference
import maryk.lib.exceptions.ParseException

/**
 * The base class for all DataModels
 * Contains all property definitions and ways to retrieve them by plain or byte encoded name or index.
 */
abstract class BaseDataModel<DO : Any> : IsTypedDataModel<DO> {
    // Only the built-in iterator guarantees registration order. A custom model can override it.
    private class RegisteredFields<D : Any>(val owner: BaseDataModel<D>) : MutableIterator<AnyTypedDefinitionWrapper<D>> {
        private val fields = owner._allProperties.listIterator()

        // An overriding model may advance super.iterator() before returning it.
        val atStart get() = fields.nextIndex() == 0
        override fun hasNext() = fields.hasNext()
        override fun next() = fields.next()
        override fun remove(): Nothing = throw UnsupportedOperationException("Model properties cannot be removed through an iterator")
    }

    override fun iterator(): MutableIterator<AnyTypedDefinitionWrapper<DO>> = RegisteredFields(this)

    private var fieldsInIndexOrder = true
    internal fun inIndexOrder(fields: Iterator<*>) =
        fieldsInIndexOrder && fields is RegisteredFields<*> && fields.owner === this && fields.atStart

    private val _allProperties: MutableList<IsDefinitionWrapper<Any, Any, IsPropertyContext, DO>> =
        mutableListOf()

    protected val indexToDefinition = mutableMapOf<UInt, IsDefinitionWrapper<Any, Any, IsPropertyContext, DO>>()
    protected val nameToDefinition =
        mutableMapOf<String, IsDefinitionWrapper<Any, Any, IsPropertyContext, DO>>()

    private var defaultProperties = persistentListOf<IsDefinitionWrapper<Any, Any, IsPropertyContext, DO>>()
    override val allWithDefaults: List<IsDefinitionWrapper<Any, Any, IsPropertyContext, DO>>
        get() = defaultProperties

    // Implementation of Collection
    override val size get() = _allProperties.size

    override fun contains(element: IsDefinitionWrapper<Any, Any, IsPropertyContext, DO>) =
        this._allProperties.contains(element)

    override fun containsAll(elements: Collection<IsDefinitionWrapper<Any, Any, IsPropertyContext, DO>>) =
        this._allProperties.containsAll(elements)

    override fun isEmpty() = this._allProperties.isEmpty()

    override operator fun get(name: String) = nameToDefinition[name]

    override operator fun get(index: UInt): AnyTypedDefinitionWrapper<DO>? = registeredField(index)

    internal fun registeredField(index: UInt): AnyTypedDefinitionWrapper<DO>? {
        val slot = index.toInt() - 1
        val candidate = _allProperties.getOrNull(slot)
        return if (candidate != null && candidate.index == index) candidate else indexToDefinition[index]
    }

    internal fun declaredAt(position: Int) = _allProperties.getOrNull(position)

    /** Helper for definition maps for multi types. Add enum/usableInMultiType [pair] to map */
    fun <E : TypeEnum<*>> definitionMap(vararg pair: Pair<E, IsUsableInMultiType<*, IsPropertyContext>>) =
        mapOf(*pair)

    /** Add a single property definition wrapper */
    override fun addSingle(propertyDefinitionWrapper: IsDefinitionWrapper<out Any, *, *, DO>) {
        @Suppress("UNCHECKED_CAST")
        val wrapper = propertyDefinitionWrapper as IsDefinitionWrapper<Any, Any, IsPropertyContext, DO>
        require(wrapper.index <= Short.MAX_VALUE.toUInt()) { "${wrapper.index} for ${wrapper.name} is outside the supported property index range" }
        require(wrapper.index !in indexToDefinition) { "Duplicate index ${wrapper.index} for ${wrapper.name} and ${indexToDefinition[wrapper.index]?.name}" }
        val aliases = wrapper.alternativeNames.orEmpty()
        if (wrapper.name in aliases) throw ParseException("Model already has a definition for ${wrapper.name}")
        for (name in aliases + wrapper.name) {
            if (name in nameToDefinition) throw ParseException("Model already has a definition for $name")
        }
        val default = (wrapper.definition as? HasDefaultValueDefinition<*>)?.default
        if (default != null) wrapper.validate(newValue = default)

        if (_allProperties.isNotEmpty() && _allProperties.last().index > wrapper.index) fieldsInIndexOrder = false
        _allProperties.add(wrapper)
        indexToDefinition[wrapper.index] = wrapper
        nameToDefinition[wrapper.name] = wrapper
        for (name in aliases) nameToDefinition[name] = wrapper
        if (default != null) defaultProperties = defaultProperties.adding(wrapper)
    }

    /** Keep a failed batch out of the model, including its aliases and default values. */
    internal fun appendPropertyBatch(elements: Collection<AnyTypedDefinitionWrapper<DO>>): Boolean {
        val start = _allProperties.size
        val previousDefaults = defaultProperties
        val previousOrder = fieldsInIndexOrder
        try {
            for (element in elements) addSingle(element)
        } catch (failure: Throwable) {
            while (_allProperties.size > start) {
                val added = _allProperties.removeAt(_allProperties.lastIndex)
                indexToDefinition.remove(added.index)
                nameToDefinition.remove(added.name)
                for (alias in added.alternativeNames.orEmpty()) nameToDefinition.remove(alias)
            }
            defaultProperties = previousDefaults
            fieldsInIndexOrder = previousOrder
            throw failure
        }
        return _allProperties.size != start
    }

    /** Get PropertyReference by [referenceName] */
    final override fun getPropertyReferenceByName(
        referenceName: String,
        context: IsPropertyContext?
    ): IsPropertyReference<*, IsPropertyDefinition<*>, *> {
        val names = referenceName.splitReferenceName()

        var propertyReference: AnyPropertyReference? = null
        for (name in names) {
            if (name.isEmpty()) {
                throw ParseException("Property reference `$referenceName` contains an empty path segment")
            }
            propertyReference = when (propertyReference) {
                null -> this[name]?.ref(propertyReference)
                is ObjectReferencePropertyReference<*, *, *, *> -> propertyReference.propertyDefinition.dataModel[name]?.ref(propertyReference)
                is HasEmbeddedPropertyReference<*> -> propertyReference.getEmbedded(name, context)
                else -> throw DefNotFoundException("Illegal $referenceName, ${propertyReference.completeName} does not contain embedded property definitions for $name")
            } ?: throw DefNotFoundException("Property reference «$referenceName» does not exist")
        }

        val resolved = propertyReference ?: throw DefNotFoundException("Property reference «$referenceName» does not exist")

        return wrapListReferenceIfNeeded(resolved)
    }

    /** Get PropertyReference by bytes from [reader] with [length] */
    final override fun getPropertyReferenceByBytes(
        length: Int,
        reader: () -> Byte,
        context: IsPropertyContext?
    ): IsPropertyReference<*, IsPropertyDefinition<*>, *> {
        var readLength = 0

        val lengthReader = {
            if (readLength >= length) {
                throw ParseException("Property reference exceeds declared length")
            }
            readLength++
            reader()
        }

        var propertyReference: AnyPropertyReference? = null
        while (readLength < length) {
            propertyReference = when (propertyReference) {
                null -> {
                    val index = initUIntByVar(lengthReader)
                    this[index]?.ref() ?: missingPropertyReference(index, "Property reference does not exist")
                }
                is ObjectReferencePropertyReference<*, *, *, *> -> {
                    val model = propertyReference.propertyDefinition.dataModel
                    val index = initUIntByVar(lengthReader)
                    model[index]?.ref(propertyReference) ?: model.missingPropertyReference(index, "Property reference does not exist")
                }
                is HasEmbeddedPropertyReference<*> -> propertyReference.getEmbeddedRef(lengthReader, context)
                else -> throw DefNotFoundException("More property references found on property that cannot have any ")
            }
        }

        val resolved = propertyReference ?: throw DefNotFoundException("Property reference does not exist")

        return wrapListReferenceIfNeeded(resolved)
    }

    /** Get PropertyReference by storage bytes from [reader] with [length] */
    final override fun getPropertyReferenceByStorageBytes(
        length: Int,
        reader: () -> Byte,
        context: IsPropertyContext?
    ): IsPropertyReference<*, IsPropertyDefinition<*>, *> {
        var readLength = 0
        val lengthReader = {
            if (readLength >= length) {
                throw ParseException("Property reference exceeds declared length")
            }
            readLength++
            reader()
        }

        val resolved = decodeStorageIndex(lengthReader) { index, referenceType ->
            var propertyReference: AnyPropertyReference = this[index]?.ref()
                ?: missingPropertyReference(index, "Property reference does not exist")
            propertyReference.requireNamedStorageType(referenceType)
            while (readLength < length) {
                val start = readLength
                propertyReference = if (propertyReference is HasEmbeddedPropertyReference<*>) {
                    propertyReference.getEmbeddedStorageRef(lengthReader, context, referenceType) { readLength >= length }
                } else {
                    throw DefNotFoundException("More property references found on property that cannot have any: $propertyReference")
                }
                if (readLength <= start) throw ParseException("Stored property reference did not consume its next component")
            }
            propertyReference
        }
        if (resolved.calculateStorageByteLength() != length) {
            throw ParseException("Stored property reference is missing a required component")
        }
        return wrapListReferenceIfNeeded(resolved)
    }

    private fun wrapListReferenceIfNeeded(reference: AnyPropertyReference): AnyPropertyReference {
        if (reference.propertyDefinition is IsListDefinition<*, *>) return reference
        if (reference is ListAnyValuePropertyReference<*>) return reference

        return if (reference.unwrap(null).any { it is ListAnyItemReference<*, *> }) {
            @Suppress("UNCHECKED_CAST")
            ListAnyValuePropertyReference(
                reference as IsPropertyReference<Any, IsPropertyDefinition<Any>, *>
            )
        } else {
            reference
        }
    }

    override fun getAllDependencies(dependencySet: MutableList<MarykPrimitive>) {
        for (property in _allProperties) {
            property.definition.getAllDependencies(dependencySet)
        }
    }
}
