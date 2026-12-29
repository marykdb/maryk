package maryk.core.values

import kotlin.jvm.JvmInline
import kotlin.reflect.KProperty1
import maryk.core.models.BaseObjectDataModel
import maryk.core.models.IsObjectDataModel
import maryk.core.models.IsStorableDataModel
import maryk.core.models.IsTypedObjectDataModel
import maryk.core.models.ObjectDataModel
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.wrapper.BoundArgument
import maryk.core.properties.definitions.wrapper.ConstructorArgument
import maryk.core.properties.definitions.wrapper.ConstructorField
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.query.RequestContext

typealias SimpleObjectValues<DO> = ObjectValues<DO, IsObjectDataModel<DO>>

/**
 * Contains a [map] with all values related to a DataObject of [dataModel]
 */
data class ObjectValues<DO : Any, DM : IsObjectDataModel<DO>> internal constructor(
    override val dataModel: DM,
    override val values: IsValueItems,
    override val context: RequestContext? = null
) : AbstractValues<DO, DM>() {
    /** Read a constructor argument using its Kotlin type, including any field conversion. */
    internal inline fun <reified V : Any> required(field: IsDefinitionWrapper<*, V, *, DO>): V =
        argument(field, false) { it is V }

    /** Preserve absence as null even if the stored schema originally required the field. */
    internal inline fun <reified V : Any> optional(field: IsDefinitionWrapper<*, V, *, DO>): V? =
        argument(field, true) { it is V? }

    /** Named arguments, optional fields and custom conversions at any constructor arity. */
    internal inline fun <R : DO> construct(make: ConstructorFields<DO>.() -> R): R =
        ConstructorFields(this).make()

    /** A legacy collection wrapper only knows its element type. Its getter retains the full type. */
    internal inline fun <reified V, R : DO> construct(getter: KProperty1<DO, V>, make: (V) -> R): R =
        make(readGetter(getter))

    internal inline fun <reified A, reified B, R : DO> construct(
        a: KProperty1<DO, A>, b: KProperty1<DO, B>, make: (A, B) -> R
    ): R = make(readGetter(a), readGetter(b))

    internal inline fun <reified A, reified B, reified C, R : DO> construct(
        a: KProperty1<DO, A>, b: KProperty1<DO, B>, c: KProperty1<DO, C>, make: (A, B, C) -> R
    ): R = make(readGetter(a), readGetter(b), readGetter(c))

    private inline fun <reified V> readGetter(getter: KProperty1<DO, V>): V {
        if (dataModel is ObjectDataModel<*, *> && dataModel.objectLayout != null) return readLayout(getter)
        return readNativeGetter(getter)
    }

    internal inline fun <reified V> readNativeGetter(getter: KProperty1<*, V>): V {
        val field = getterField(getter, bind = true)
        return readField(field, original(field.index))
    }

    internal inline fun <reified A, R : DO> construct(
        first: ConstructorField<DO, A>, make: (A) -> R
    ): R = make(read(first))

    internal inline fun <reified A, reified B, R : DO> construct(
        first: ConstructorField<DO, A>, second: ConstructorField<DO, B>, make: (A, B) -> R
    ): R = make(read(first), read(second))

    internal inline fun <reified A, reified B, reified C, R : DO> construct(
        first: ConstructorField<DO, A>, second: ConstructorField<DO, B>, third: ConstructorField<DO, C>,
        make: (A, B, C) -> R
    ): R = make(read(first), read(second), read(third))

    internal inline fun <reified A, reified B, reified C, reified D, R : DO> construct(
        first: ConstructorField<DO, A>,
        second: ConstructorField<DO, B>,
        third: ConstructorField<DO, C>,
        fourth: ConstructorField<DO, D>,
        make: (A, B, C, D) -> R
    ): R = make(read(first), read(second), read(third), read(fourth))

    internal inline fun <reified A, reified B, reified C, reified D, reified E, R : DO> construct(
        a: ConstructorField<DO, A>, b: ConstructorField<DO, B>, c: ConstructorField<DO, C>,
        d: ConstructorField<DO, D>, e: ConstructorField<DO, E>, make: (A, B, C, D, E) -> R
    ): R = make(read(a), read(b), read(c), read(d), read(e))

    internal inline fun <reified A, reified B, reified C, reified D, reified E, reified F, R : DO> construct(
        a: ConstructorField<DO, A>, b: ConstructorField<DO, B>, c: ConstructorField<DO, C>,
        d: ConstructorField<DO, D>, e: ConstructorField<DO, E>, f: ConstructorField<DO, F>,
        make: (A, B, C, D, E, F) -> R
    ): R = make(read(a), read(b), read(c), read(d), read(e), read(f))

    internal inline fun <reified A, reified B, reified C, reified D, reified E, reified F, reified G, R : DO> construct(
        a: ConstructorField<DO, A>, b: ConstructorField<DO, B>, c: ConstructorField<DO, C>,
        d: ConstructorField<DO, D>, e: ConstructorField<DO, E>, f: ConstructorField<DO, F>,
        g: ConstructorField<DO, G>, make: (A, B, C, D, E, F, G) -> R
    ): R = make(read(a), read(b), read(c), read(d), read(e), read(f), read(g))

    internal inline fun <
        reified A, reified B, reified C, reified D, reified E, reified F, reified G, reified H, R : DO
    > construct(
        a: ConstructorField<DO, A>, b: ConstructorField<DO, B>, c: ConstructorField<DO, C>,
        d: ConstructorField<DO, D>, e: ConstructorField<DO, E>, f: ConstructorField<DO, F>,
        g: ConstructorField<DO, G>, h: ConstructorField<DO, H>, make: (A, B, C, D, E, F, G, H) -> R
    ): R = make(read(a), read(b), read(c), read(d), read(e), read(f), read(g), read(h))

    internal inline fun <
        reified A, reified B, reified C, reified D, reified E, reified F, reified G, reified H, reified I, R : DO
    > construct(
        a: ConstructorField<DO, A>, b: ConstructorField<DO, B>, c: ConstructorField<DO, C>,
        d: ConstructorField<DO, D>, e: ConstructorField<DO, E>, f: ConstructorField<DO, F>,
        g: ConstructorField<DO, G>, h: ConstructorField<DO, H>, i: ConstructorField<DO, I>,
        make: (A, B, C, D, E, F, G, H, I) -> R
    ): R = make(read(a), read(b), read(c), read(d), read(e), read(f), read(g), read(h), read(i))

    internal inline fun <
        reified A, reified B, reified C, reified D, reified E,
        reified F, reified G, reified H, reified I, reified J, R : DO
    > construct(
        a: ConstructorField<DO, A>, b: ConstructorField<DO, B>, c: ConstructorField<DO, C>,
        d: ConstructorField<DO, D>, e: ConstructorField<DO, E>, f: ConstructorField<DO, F>,
        g: ConstructorField<DO, G>, h: ConstructorField<DO, H>, i: ConstructorField<DO, I>,
        j: ConstructorField<DO, J>, make: (A, B, C, D, E, F, G, H, I, J) -> R
    ): R = make(read(a), read(b), read(c), read(d), read(e), read(f), read(g), read(h), read(i), read(j))

    internal inline fun <
        reified A, reified B, reified C, reified D, reified E, reified F,
        reified G, reified H, reified I, reified J, reified K, R : DO
    > construct(
        a: ConstructorField<DO, A>, b: ConstructorField<DO, B>, c: ConstructorField<DO, C>,
        d: ConstructorField<DO, D>, e: ConstructorField<DO, E>, f: ConstructorField<DO, F>,
        g: ConstructorField<DO, G>, h: ConstructorField<DO, H>, i: ConstructorField<DO, I>,
        j: ConstructorField<DO, J>, k: ConstructorField<DO, K>, make: (A, B, C, D, E, F, G, H, I, J, K) -> R
    ): R = make(
        read(a), read(b), read(c), read(d), read(e), read(f),
        read(g), read(h), read(i), read(j), read(k)
    )

    internal inline fun <
        reified A, reified B, reified C, reified D, reified E, reified F,
        reified G, reified H, reified I, reified J, reified K, reified L, R : DO
    > construct(
        a: ConstructorField<DO, A>, b: ConstructorField<DO, B>, c: ConstructorField<DO, C>,
        d: ConstructorField<DO, D>, e: ConstructorField<DO, E>, f: ConstructorField<DO, F>,
        g: ConstructorField<DO, G>, h: ConstructorField<DO, H>, i: ConstructorField<DO, I>,
        j: ConstructorField<DO, J>, k: ConstructorField<DO, K>, l: ConstructorField<DO, L>,
        make: (A, B, C, D, E, F, G, H, I, J, K, L) -> R
    ): R = make(
        read(a), read(b), read(c), read(d), read(e), read(f),
        read(g), read(h), read(i), read(j), read(k), read(l)
    )

    internal inline fun <reified V> read(field: ConstructorField<DO, V>): V {
        if (field is ConstructorArgument<DO, V>) return decode(field)
        val index = field.index
        return readField(registered(index, field), original(index))
    }

    private fun <V> decode(field: ConstructorArgument<DO, V>): V {
        registered(field.index, field.source)
        return field.decode(this)
    }

    private inline fun <V> argument(
        field: IsDefinitionWrapper<*, *, *, DO>, nullable: Boolean, accepts: (Any?) -> Boolean
    ): V = readChecked(registered(field.index, field), original(field.index), nullable, accepts)

    private fun registered(index: UInt, field: Any): IsDefinitionWrapper<Any, Any, IsPropertyContext, DO> {
        val registered = dataModel[index]
        val source = if (field is BoundArgument<*, *>) field.source else field
        require(registered != null && registered === source) { "Foreign constructor field at $index" }
        return registered
    }

    /** Resolve the declared Kotlin getter, including renamed fields and native conversions. */
    inline operator fun <reified V> get(getter: KProperty1<DO, V>): V =
        if (dataModel is ObjectDataModel<*, *> && dataModel.objectLayout != null) readLayout(getter)
        else invoke<V>(getterIndex(getter))

    @PublishedApi
    internal fun <V> readLayout(getter: KProperty1<DO, V>): V {
        val model: IsObjectDataModel<DO> = dataModel
        require(model is ObjectDataModel<DO, *>)
        val layout = requireNotNull(model.objectLayout)
        return layout.read(Values(requireNotNull(model.storedModel.bindings.prepare()), values, context), getter)
    }

    @PublishedApi
    internal fun getterIndex(getter: KProperty1<DO, *>): UInt = getterField(getter).index

    private fun getterField(
        getter: KProperty1<*, *>, bind: Boolean = false
    ): IsDefinitionWrapper<Any, Any, IsPropertyContext, DO> {
        val model: IsObjectDataModel<DO> = dataModel
        if (model is BaseObjectDataModel<DO>) {
            return if (bind) model.constructorField(getter) else model.resolveGetter(getter)
        }
        val named = dataModel[getter.name]
        if (named?.getter == getter) return named
        return requireNotNull(dataModel.singleOrNull { it.getter == getter }) { "Missing or ambiguous object getter ${getter.name}" }
    }

    /**
     * Converts values to a strong typed DataObject.
     * Will throw exception if values is missing values for a complete DataObject
     */
    @Suppress("UNCHECKED_CAST")
    fun toDataObject() = (dataModel as IsTypedObjectDataModel<DO, DM, *, *>)(this)

    // ignore context
    override fun equals(other: Any?) = when (other) {
        is ObjectValues<*, *> -> dataModel == other.dataModel && values == other.values
        else -> false
    }

    // ignore context
    override fun hashCode() = 31 * dataModel.hashCode() + values.hashCode()

    override fun toString() = "ObjectValues<${(dataModel as? IsStorableDataModel<*>)?.Meta?.name ?: dataModel}>$values"
}

/** Expose only field readers so model properties named dataModel, context or values stay in scope. */
@JvmInline
internal value class ConstructorFields<D : Any>(private val row: ObjectValues<D, *>) {
    inline fun <reified V : Any> required(field: IsDefinitionWrapper<*, V, *, D>): V = row.required(field)
    inline fun <reified V : Any> optional(field: IsDefinitionWrapper<*, V, *, D>): V? = row.optional(field)
}
