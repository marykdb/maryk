package maryk.core.query.changes

import maryk.core.exceptions.ContextNotFoundException
import maryk.core.models.QueryModel
import maryk.core.models.serializers.ObjectDataModelSerializer
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.SubListDefinition
import maryk.core.properties.definitions.contextual.ContextualSubDefinition
import maryk.core.properties.definitions.contextual.ContextualPropertyValueDefinition
import maryk.core.properties.definitions.subList
import maryk.core.properties.definitions.wrapper.ListDefinitionWrapper
import maryk.core.properties.references.IncMapReference
import maryk.core.query.DefinedByReference
import maryk.core.query.RequestContext
import maryk.core.query.addReference
import maryk.core.values.MutableValueItems
import maryk.core.values.ObjectValues
import maryk.core.values.copyValueWithOwnedContent
import maryk.json.IsJsonLikeReader
import maryk.lib.exceptions.ParseException

/** Contains [addedKeys] for incrementing map property of [K] keys and [V] values referred by [reference] */
data class IncMapKeyAdditions<K : Comparable<K>, V : Any>(
    override val reference: IncMapReference<K, V, *>,
    val addedKeys: List<K>? = null,
    val addedValues: List<V>? = null
) : DefinedByReference<Map<K, V>> {
    companion object : QueryModel<IncMapKeyAdditions<out Comparable<Any>, out Any>, Companion>() {
        val reference by addReference(IncMapKeyAdditions<*, *>::reference)

        val addedKeys by subList(
            index = 2u,
            valueDefinition = ContextualSubDefinition(
                contextualResolver = { context: RequestContext? ->
                    @Suppress("UNCHECKED_CAST")
                    (context?.reference as IncMapReference<Comparable<Any>, Any, IsPropertyContext>?)?.propertyDefinition?.definition?.keyDefinition
                        ?: throw ContextNotFoundException()
                }
            ),
            getter = IncMapKeyAdditions<*, *>::addedKeys
        )

        val addedValues =
            ListDefinitionWrapper(
                3u,
                "addedValues",
                SubListDefinition(
                    ContextualPropertyValueDefinition(
                        contextualResolver = { context: RequestContext? ->
                            @Suppress("UNCHECKED_CAST")
                            (context?.reference as IncMapReference<Comparable<Any>, Any, IsPropertyContext>?)?.propertyDefinition?.definition?.valueDefinition
                                ?: throw ContextNotFoundException()
                        }
                    )
                ),
                getter = { addition: IncMapKeyAdditions<*, *> ->
                    validateSizes(addition.addedKeys, addition.addedValues)
                    addition.addedValues
                }
            ).also(::addSingle)

        override fun invoke(values: ObjectValues<IncMapKeyAdditions<out Comparable<Any>, out Any>, Companion>): IncMapKeyAdditions<out Comparable<Any>, out Any> =
            IncMapKeyAdditions(
                reference = values(reference.index),
                addedKeys = values(addedKeys.index),
                addedValues = values.optional(addedValues)
            )

        override val Serializer = object: ObjectDataModelSerializer<IncMapKeyAdditions<out Comparable<Any>, out Any>, Companion, RequestContext, RequestContext>(this) {
            override fun readProtoBuf(
                length: Int,
                reader: () -> Byte,
                context: RequestContext?
            ) =
                super.readProtoBuf(length, reader, context).also {
                    addAddedValuesFromContext(it.values as MutableValueItems, context)
                }

            override fun walkJsonToRead(reader: IsJsonLikeReader, values: MutableValueItems, context: RequestContext?) {
                super.walkJsonToRead(reader, values, context)

                addAddedValuesFromContext(values, context)
            }
        }

        private fun addAddedValuesFromContext(
            values: MutableValueItems,
            context: RequestContext?
        ) {
            val keys = values[addedKeys.index] as? List<*>
            if (values[addedValues.index] == null && context != null) {
                val target = values[reference.index] as? IncMapReference<*, *, *>
                var candidate: List<*>? = null
                var foundTarget = false
                for (change in context.getCollectedIncMapChanges()) {
                    for (input in change.valueChanges) {
                        if (input.reference != target || input.reference.propertyDefinition !== target.propertyDefinition) continue
                        foundTarget = true
                        val operands = input.addValues.orEmpty()
                        if (keys != null && operands.size != keys.size) continue
                        if (candidate != null && candidate != operands) {
                            throw ParseException("Ambiguous incrementing-map inputs for $target")
                        }
                        candidate = operands
                    }
                }
                if (foundTarget && candidate == null) {
                    throw ParseException("Incrementing-map added keys and values must have the same size")
                }
                if (candidate != null) values[addedValues.index] = copyValueWithOwnedContent(candidate)
            }
            validateSizes(keys, values[addedValues.index] as? List<*>)
        }

        private fun validateSizes(keys: List<*>?, values: List<*>?) {
            if (keys != null && values != null && keys.size != values.size) {
                throw ParseException("Incrementing-map added keys and values must have the same size")
            }
        }
    }
}
