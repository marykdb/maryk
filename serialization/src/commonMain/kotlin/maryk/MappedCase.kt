package maryk

import maryk.core.properties.definitions.EmbeddedValuesDefinition
import maryk.core.properties.enum.MultiTypeEnum
import maryk.core.properties.types.TypedValue
import maryk.core.properties.types.invoke
import maryk.core.values.Values as NativeValues

/** Read a primitive, enum or key. Use [case] to check the layout of an embedded record. */
inline fun <reified T : Any> MultiTypeEnum<T>.readScalar(item: TypedValue<*, *>): T {
    require(item.type === this) { "Expected $name, got ${item.type.name}" }
    val payload = item.value
    require(payload is T && payload !is NativeValues<*> && payload !is TypedValue<*, *> &&
        payload !is Collection<*> && payload !is Map<*, *>) { "Unexpected scalar for $name" }
    return payload
}

/** Link a numbered multi-type case to the same Kotlin type and native schema as its payload. */
fun <R : Any, E : MultiTypeEnum<Values<R>>> Mapping<R>.case(tag: E): MappedCase<R, E> =
    MappedCase(this, tag)

class MappedCase<R : Any, E : MultiTypeEnum<Values<R>>> internal constructor(
    private val mapping: Mapping<R>,
    val tag: E,
) {
    init {
        // The same Kotlin type can have multiple, incompatible named layouts.
        val definition = tag.definition
        require(definition is EmbeddedValuesDefinition<*> && definition.dataModel === mapping.model) {
            "Unexpected record layout for ${tag.name}"
        }
    }

    fun encode(value: R): TypedValue<E, Values<R>> = tag(mapping.encode(value))

    /** For a record assembled by a domain mapper, including fields owned by its parent. */
    fun wrap(record: Values<R>): TypedValue<E, Values<R>> = tag(mapping.model.checked(record))

    /** Select a payload for an explicit projection. Keep incomplete records incomplete. */
    fun values(item: TypedValue<*, *>): Values<R> {
        require(item.type === tag) { "Expected ${tag.name}, got ${item.type.name}" }
        return requireNotNull(mapping.valuesOrNull(item.value as? NativeValues<*>)) {
            "Unexpected payload for ${tag.name}"
        }
    }

    /** Ignore a different variant, but reject an impostor label or a malformed matching record. */
    fun valuesOrNull(item: TypedValue<*, *>): Values<R>? =
        if (item.type == tag) values(item) else null

    fun decode(item: TypedValue<*, *>): R = mapping.decode(values(item))
}
