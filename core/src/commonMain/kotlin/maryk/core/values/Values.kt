package maryk.core.values


import maryk.core.models.IsValuesDataModel
import maryk.core.models.TypedValuesDataModel
import maryk.core.models.ValuesCollectorContext
import maryk.core.models.validate
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsChangeableValueDefinition
import maryk.core.properties.definitions.IsEmbeddedValuesDefinition
import maryk.core.properties.definitions.IsMultiTypeDefinition
import maryk.core.properties.definitions.wrapper.MultiTypeDefinitionWrapper
import maryk.core.properties.enum.TypeEnum
import maryk.core.properties.graph.IsPropRefGraph
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.types.TypedValue
import maryk.core.query.RequestContext
import maryk.core.query.changes.Change
import maryk.core.query.changes.IsChange
import maryk.core.query.pairs.IsReferenceValueOrNullPair
import maryk.core.query.pairs.ReferenceValuePair

/** Common read surface for stored rows and snapshots of explicitly selected fields. */
interface ReadableValues<M : Any> {
    /** Present when the source is a model-bound Maryk row. */
    val rowModel: IsValuesDataModel?
    operator fun <V> get(field: ValueField<M, V>): V
}

/** M is the source type, V includes any nullability along the path. */
interface ValueField<M : Any, V> {
    val read: (M) -> V
}

/** A model-bound read whose result type includes field and parent nullability. */
interface RowRead<D : IsValuesDataModel, V> : ValueField<Values<D>, V> {
    val owner: D
    override val read: (Values<D>) -> V
}

typealias ValuesImpl = Values<IsValuesDataModel>

/**
 * Contains a [map] with all values related to a DataObject of [dataModel]
 */
data class Values<DM : IsValuesDataModel> internal constructor(
    override val dataModel: DM,
    override val values: IsValueItems,
    override val context: RequestContext? = null
) : AbstractValues<Any, DM>(), ReadableValues<Values<DM>> {
    override val rowModel: DM get() = dataModel

    override operator fun <V> get(field: ValueField<Values<DM>, V>): V {
        if (field is RowRead<*, *>) require(field.owner === dataModel) { "Foreign row field" }
        return field.read(this)
    }

    @OptIn(kotlin.experimental.ExperimentalTypeInference::class)
    @OverloadResolutionByLambdaReturnType
    @kotlin.jvm.JvmName("invokeRowRead")
    operator fun <V> invoke(field: DM.() -> RowRead<DM, V>): V {
        return this[dataModel.field()]
    }

    /** Resolve marked scalars without weakening their owner or nullability. */
    @OptIn(kotlin.experimental.ExperimentalTypeInference::class)
    @OverloadResolutionByLambdaReturnType
    @kotlin.jvm.JvmName("invokeRequired")
    operator fun <T : Any> invoke(
        field: DM.() -> maryk.core.properties.definitions.wrapper.DeclaredRead<DM, T>
    ): T {
        val path = dataModel.field()
        require(path.owner === dataModel)
        return checkNotNull(this[path.scalar.ref(null)]) { "Missing required value" }
    }

    /** make a copy of Values and add new pairs from [block] */
    fun copy(block: DM.() -> Unit): Values<DM> {
        val items = ValuesCollectorContext.collect(dataModel, false) { collected ->
            collected.fillWithPairs(dataModel, values, false)
            dataModel.block()
        }

        return Values(dataModel, items, context)
    }

    fun copy(values: IsValueItems) =
        Values(dataModel, this.values.copyAdding(values), context)

    /** Copy values and add or replace one raw root value item for datastore materialization. */
    fun copyWithValue(index: UInt, value: Any): Values<DM> {
        val items = MutableValueItems(values.toMutableList())
        if (value is Unit || (value as? TypedValue<*, *>)?.value is Unit) items.remove(index)
        else items[index] = value
        return Values(dataModel, items, context)
    }

    fun filterWithSelect(select: IsPropRefGraph<*>?): Values<DM> {
        if (select == null) {
            return this
        }

        return Values(
            dataModel = dataModel,
            values = this.values.copySelecting(select),
            context = context,
        )
    }

    /** Change the Values with given [change] */
    fun change(vararg change: IsChange) = change(change.toList())

    fun change(changes: List<IsChange>): Values<DM> =
        if (changes.isEmpty()) this
        else {
            val valueItemsToChange = MutableValueItems(mutableListOf())
            changes.forEach { change ->
                change.changeValues { ref, valueChanger ->
                    valueItemsToChange.copyFromOriginalAndChange(values, ref.index, valueChanger)
                }
            }
            // Completed working slots replace roots; copyAdding deliberately merges embedded values.
            val changedItems = MutableValueItems(values.toMutableList())
            for ((index, value) in valueItemsToChange) {
                if (value is Unit || (value as? TypedValue<*, *>)?.value is Unit) changedItems.remove(index)
            }
            for ((index, value) in valueItemsToChange.toImmutableValueItems()) changedItems[index] = value
            Values(dataModel, changedItems, context)
        }

    /** Convert these values to a list of [IsChange]s */
    fun toChanges(): Array<IsChange> {
        if (values.size == 0) return emptyArray()
        val referenceValuePairs = mutableListOf<IsReferenceValueOrNullPair<Any>>()

        fun addPairs(
            itemsDataModel: IsValuesDataModel,
            valueItems: IsValueItems,
            parentRef: IsPropertyReference<*, *, *>?
        ) {
            for (valueItem in valueItems) {
                val def = itemsDataModel[valueItem.index] ?: continue
                val value = valueItem.value
                val definition = def.definition

                when {
                    definition is IsEmbeddedValuesDefinition<*, *> -> {
                        val ref = def.ref(parentRef)
                        val embedded = value as Values<*>
                        if (embedded.size == 0) {
                            @Suppress("UNCHECKED_CAST")
                            referenceValuePairs += ReferenceValuePair(
                                ref as IsPropertyReference<Any, IsChangeableValueDefinition<Any, IsPropertyContext>, *>,
                                embedded,
                            )
                        } else addPairs(definition.dataModel, embedded.values, ref)
                    }
                    definition is IsMultiTypeDefinition<*, *, *> -> {
                        val typedValue = value as TypedValue<TypeEnum<Any>, Any>
                        @Suppress("UNCHECKED_CAST")
                        val multiDef = def as MultiTypeDefinitionWrapper<TypeEnum<Any>, Any, *, *, *>
                        val type = typedValue.type
                        val typeRef = multiDef.atType(type).ref(parentRef)

                        val subDef = multiDef.definition(type)
                        if (subDef is IsEmbeddedValuesDefinition<*, *> && (typedValue.value as Values<*>).size > 0) {
                            addPairs(subDef.dataModel, (typedValue.value as Values<*>).values, typeRef)
                        } else {
                            @Suppress("UNCHECKED_CAST")
                            referenceValuePairs += ReferenceValuePair(
                                typeRef as IsPropertyReference<Any, IsChangeableValueDefinition<Any, IsPropertyContext>, *>,
                                typedValue.value
                            )
                        }
                    }
                    else -> {
                        val ref = def.ref(parentRef)
                        @Suppress("UNCHECKED_CAST")
                        referenceValuePairs += ReferenceValuePair(
                            ref as IsPropertyReference<Any, IsChangeableValueDefinition<Any, IsPropertyContext>, *>,
                            value
                        )
                    }
                }
            }
        }

        addPairs(dataModel, values, null)

        return arrayOf(Change(referenceValuePairs))
    }

    // ignore context
    override fun equals(other: Any?) = when {
        this === other -> true
        other !is Values<*> -> false
        dataModel != other.dataModel -> false
        values != other.values -> false
        else -> true
    }

    // ignore context
    override fun hashCode() = 31 * dataModel.Meta.hashCode() + values.hashCode()

    override fun toString() = "Values<${dataModel.Meta.name}>${values.toString(dataModel)}"

    /**
     * Validates the contents of values
     */
    fun validate() = dataModel.validate(this)
}

/** Output values to a json string */
fun <V: Values<DM>, DM: TypedValuesDataModel<DM>> V.toJson(pretty: Boolean = false) =
    dataModel.Serializer.writeJson(this, pretty = pretty)
