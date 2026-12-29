package maryk.core.models

import kotlin.reflect.KClass
import kotlin.reflect.KProperty1
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.values.AbstractValues

/** A typed object and its own row representation. Rows never cross serializer boundaries. */
interface DtoModel<D : Any, Row : Any> {
    fun encode(value: D): Row
    fun decode(values: Row): D
    fun <V> field(getter: KProperty1<D, V>): DtoField<D, V>
}

/** Invariant in both the owning DTO and its Kotlin value, including nullability. */
interface DtoField<D : Any, V> {
    val index: UInt
    val name: String
    val getter: KProperty1<D, V>
    fun read(value: D): V = getter.get(value)
}

private class NativeDtoField<D : Any, V, Row>(
    override val index: UInt, override val name: String, override val getter: KProperty1<D, V>,
    val readRow: (Row) -> Any?
) : DtoField<D, V>

/** Bind by the Kotlin getter, independently of the field's persisted name and position. */
class DtoFields<D : Any> {
    private val fields = mutableMapOf<String, DtoField<D, *>>()
    internal val names get() = fields.keys

    fun register(field: DtoField<D, *>) {
        val name = field.getter.name
        require(name !in fields) { "Duplicate getter $name" }
        fields[name] = field
    }

    fun <V> field(getter: KProperty1<D, V>): DtoField<D, V> = fields.boundField(getter)
}

private fun <D : Any, V> Map<String, DtoField<D, *>>.boundField(getter: KProperty1<D, V>): DtoField<D, V> {
    val field = this[getter.name]
    require(field != null && field.getter == getter) { "Unbound getter ${getter.name}" }
    // Registration preserves the getter and its value type together.
    @Suppress("UNCHECKED_CAST")
    return field as DtoField<D, V>
}

/** A constructor carrying the DTO class for models that derive their schema name from it. */
class TypedConstructor<D : Any>(
    val type: KClass<D>, delegate: MappedConstructor<D>
) : MappedConstructor<D> by delegate

/** One native DTO implementation. Only materialization and validation depend on the row format. */
internal class DtoBindings<D : Any, Row : AbstractValues<*, *>>(
    private val owner: IsTypedDataModel<*>,
    constructor: MappedConstructor<D>?,
    private val writeRow: (D) -> Row,
    private val validateRow: ((Row) -> Unit)? = null,
    private val validateObject: ((D) -> Unit)? = null
) : DtoModel<D, Row> {
    private val fields = mutableMapOf<String, NativeDtoField<D, *, Row>>()

    fun <V> register(field: IsDefinitionWrapper<*, *, *, *>, getter: KProperty1<D, V>, read: (Row) -> Any?) {
        require(owner[field.index] === field) { "Invalid field ${getter.name}" }
        require(getter.name !in fields) { "Duplicate getter ${getter.name}" }
        fields[getter.name] = NativeDtoField(field.index, field.name, getter, read)
    }

    override fun <V> field(getter: KProperty1<D, V>): DtoField<D, V> = fields.boundField(getter)

    private val checked = constructor?.let { target ->
        lazy {
            target.check(fields.keys.toSet())
            target
        }
    }

    fun verify(): MappedConstructor<D> {
        val target = checkNotNull(checked) { "Override invoke or supply a DTO constructor" }
        require(owner.size == fields.size) { "Bind every property before constructing a DTO" }
        return target.value
    }

    override fun encode(value: D): Row {
        verify()
        validateObject?.invoke(value)
        val row = writeRow(value)
        validateRow?.invoke(row)
        return row
    }

    fun <V> read(row: Row, getter: KProperty1<D, V>): V {
        require(row.dataModel === owner) { "Foreign DTO row" }
        val binding = fields[getter.name]
        require(binding != null && binding.getter == getter) { "Unbound getter ${getter.name}" }
        val value = binding.readRow(row)
        require(value != null || owner[binding.index]?.required == false) { "Missing required field ${binding.name}" }
        @Suppress("UNCHECKED_CAST")
        return value as V
    }

    fun construct(row: Row): D {
        require(row.dataModel === owner) { "Foreign DTO row" }
        validateRow?.invoke(row)
        return verify().construct { fields.getValue(it).readRow(row) }
    }

    override fun decode(values: Row): D = construct(values).also { validateObject?.invoke(it) }
}
