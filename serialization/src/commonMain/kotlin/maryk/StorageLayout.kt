package maryk

import kotlinx.datetime.LocalDate
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.nonNullOriginal
import maryk.core.properties.types.numeric.NumberDescriptor
import kotlin.reflect.KProperty1

internal class StoredGetter(
    val index: UInt,
    val name: String,
    val wireName: String,
    val parent: Boolean,
    val useDefaultWhenMissing: Boolean,
    val omitDefault: Boolean,
    val minSize: Int?,
    val maxSize: Int?,
    val regEx: String?,
    val range: Range?
)

internal class LayoutSpec(
    val serialName: String, val storageName: String, val presenceIndex: UInt,
    val reservedIndices: List<UInt>, val reservedNames: List<String>,
    val properties: Map<String, StoredGetter>
) {
    fun omittedDefaults() = properties.values.mapNotNullTo(mutableSetOf()) { if (it.omitDefault) it.wireName else null }
}

internal class LayoutIndex(private val byName: Map<String, LayoutSpec>) {
    fun contains(type: SerialDescriptor) = type.nonNullOriginal.serialName in byName
    fun layout(type: SerialDescriptor): LayoutSpec {
        val key = type.nonNullOriginal.serialName
        val model = requireNotNull(byName[key]) { "Missing record definition for $key" }
        require(model.storageName.isEmpty() || model.storageName.isNotBlank()) { "Blank model name on $key" }
        val names = (0 until type.elementsCount).map { type.getElementName(it) }.toSet()
        require(model.properties.keys == names) {
            "Incomplete definition for $key. Missing ${names - model.properties.keys}, unexpected ${model.properties.keys - names}"
        }
        if (model.presenceIndex != 0u) {
            require(model.presenceIndex in 1u..32767u && model.presenceIndex !in model.reservedIndices &&
                "present" !in model.reservedNames) { "Invalid presence marker on $key" }
        }
        return model
    }
}

/** A local, immutable set of numbered getters. Only explicitly linked children are reachable. */
class StorageLayout<T : Any> internal constructor(
    internal val spec: LayoutSpec, private val children: List<StorageLayout<*>>
) {
    internal val index: LayoutIndex by lazy {
        val specs = mutableMapOf<String, LayoutSpec>()
        fun add(node: StorageLayout<*>) {
            val previous = specs.put(node.spec.serialName, node.spec)
            require(previous == null || previous === node.spec) { "Conflicting layouts for ${node.spec.serialName}" }
            if (previous == null) node.children.forEach(::add)
        }
        add(this)
        LayoutIndex(specs)
    }

    fun <V : T> bind(type: KSerializer<V>, name: String?, vararg bindings: StorageBinding<*>): Mapping<V> {
        require(type.descriptor.serialName == spec.serialName)
        return index.mapping(type, name, *bindings)
    }
}

class TypedStorage<T : Any> internal constructor(
    val layout: StorageLayout<T>, private val type: KSerializer<T>
) {
    @PublishedApi internal fun mappedModel(name: String?, vararg bindings: StorageBinding<*>) =
        layout.index.mappedModel(type, name, *bindings)

    fun mapping(vararg bindings: StorageBinding<*>) = layout.bind(type, null, *bindings)
    fun mapping(name: String, vararg bindings: StorageBinding<*>) = layout.bind(type, name, *bindings)
    init {
        val descriptor = type.descriptor
        layout.index.layout(descriptor)
        for (i in 0 until descriptor.elementsCount) descriptor.storageProperty(i, layout.spec)
    }
}

fun <T : Any> storage(type: KSerializer<T>, name: String = "", presenceIndex: UInt = 0u,
    reservedIndices: List<UInt> = emptyList(), reservedNames: List<String> = emptyList(),
    fields: StorageFields<T>.() -> Unit
): TypedStorage<T> {
    val builder = StorageFields<T>().apply(fields)
    return TypedStorage(StorageLayout(builder.spec(type.descriptor.serialName, name, presenceIndex, reservedIndices, reservedNames),
        builder.children.toList()), type)
}

/** Generic records supply a concrete serializer at the binding site. */
fun <T : Any> genericStorage(serialName: String, fields: StorageFields<T>.() -> Unit): StorageLayout<T> {
    val builder = StorageFields<T>().apply(fields)
    return StorageLayout(builder.spec(serialName, "", 0u, emptyList(), emptyList()), builder.children.toList())
}

class StorageFields<T : Any> internal constructor() {
    // Keep Unit-returning builder methods separate from delegated properties.
    internal val children = mutableListOf<StorageLayout<*>>()
    internal fun spec(serialName: String, name: String, presence: UInt, indices: List<UInt>, names: List<String>) =
        LayoutSpec(serialName, name, presence, indices.toList(), names.toList(), properties.toMap())

    fun include(child: TypedStorage<*>) { children.add(child.layout) }
    fun include(child: StorageLayout<*>) { children.add(child) }

    private val properties = mutableMapOf<String, StoredGetter>()

    private fun register(field: StoredGetter) {
        require(field.wireName !in properties && properties.values.none { it.name == field.name }) {
            "Duplicate getter or wire name ${field.name}"
        }
        if (!field.parent) require(properties.values.none { !it.parent && it.index == field.index }) {
            "Duplicate index ${field.index}"
        }
        properties[field.wireName] = field
    }

    fun <V> property(
        index: UInt, getter: KProperty1<T, V>, useDefaultWhenMissing: Boolean = false, omitDefault: Boolean = false,
        minSize: Int? = null, maxSize: Int? = null, regEx: String? = null,
        minValue: Double? = null, maxValue: Double? = null, wireName: String = getter.name
    ) {
        val range = if (minValue == null && maxValue == null) null else
            Range(minValue, maxValue)
        register(StoredGetter(index, getter.name, wireName, false, useDefaultWhenMissing, omitDefault,
            minSize, maxSize, regEx, range))
    }

    fun <V : Comparable<V>> number(
        index: UInt, type: NumberDescriptor<V>, getter: KProperty1<T, V?>,
        minValue: V? = null, maxValue: V? = null,
        useDefaultWhenMissing: Boolean = false, omitDefault: Boolean = false
    ) {
        // The descriptor and getter must agree even when the Kotlin property is nullable.
        val range = if (minValue == null && maxValue == null) null else {
            Range(minValue?.toString()?.toDouble(), maxValue?.toString()?.toDouble())
        }
        register(StoredGetter(index, getter.name, getter.name, false, useDefaultWhenMissing, omitDefault,
            null, null, null, range))
    }

    fun <V : String?> string(
        index: UInt, getter: KProperty1<T, V>, minSize: Int? = null, maxSize: Int? = null, regEx: String? = null,
        useDefaultWhenMissing: Boolean = false, omitDefault: Boolean = false, wireName: String = getter.name
    ) = property(index, getter, useDefaultWhenMissing, omitDefault, minSize, maxSize, regEx, wireName = wireName)

    fun <V : Boolean?> boolean(
        index: UInt, getter: KProperty1<T, V>, useDefaultWhenMissing: Boolean = false, omitDefault: Boolean = false
    ) = property(index, getter, useDefaultWhenMissing, omitDefault)

    fun <V : LocalDate?> date(
        index: UInt, getter: KProperty1<T, V>, useDefaultWhenMissing: Boolean = false, omitDefault: Boolean = false
    ) = property(index, getter, useDefaultWhenMissing, omitDefault)

    fun <V : Collection<*>?> list(
        index: UInt, getter: KProperty1<T, V>, minSize: Int? = null, maxSize: Int? = null,
        useDefaultWhenMissing: Boolean = false, omitDefault: Boolean = false
    ) = property(index, getter, useDefaultWhenMissing, omitDefault, minSize, maxSize)

    fun <V : Map<*, *>?> map(
        index: UInt, getter: KProperty1<T, V>, minSize: Int? = null, maxSize: Int? = null,
        useDefaultWhenMissing: Boolean = false, omitDefault: Boolean = false
    ) = property(index, getter, useDefaultWhenMissing, omitDefault, minSize, maxSize)

    fun <V> embed(
        index: UInt, getter: KProperty1<T, V>, useDefaultWhenMissing: Boolean = false, omitDefault: Boolean = false, wireName: String = getter.name
    ) = property(index, getter, useDefaultWhenMissing, omitDefault, wireName = wireName)

    /** The enclosing model stores this property. It requires a Kotlin default on this type. */
    fun <V> parent(getter: KProperty1<T, V>) {
        val field = StoredGetter(0u, getter.name, getter.name, true, false, false, null, null, null, null)
        register(field)
    }
}
