package maryk

import kotlin.reflect.KProperty1
import maryk.core.records.FieldLayout
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.BooleanDefinition
import maryk.core.properties.definitions.DateDefinition
import maryk.core.properties.definitions.DateTimeDefinition
import maryk.core.properties.definitions.EnumDefinition
import maryk.core.properties.definitions.IsSerializableFixedBytesEncodable
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.definitions.wrapper.FixedBytesDefinitionWrapper
import maryk.core.properties.enum.IndexedEnumComparable
import maryk.core.properties.enum.IndexedEnumDefinition
import maryk.core.properties.types.numeric.NumberDescriptor

private inline fun <M : Any, T : Any, reified D : IsSerializableFixedBytesEncodable<T, IsPropertyContext>>
    FieldLayout<M>.fixedProperty(
        property: KProperty1<M, *>, matches: (D) -> Boolean = { true }
    ): FixedBytesDefinitionWrapper<T, T, IsPropertyContext, D, Any> {
    val wrapper = requireNotNull(this[property.name]) { "Missing field ${Meta.name}.${property.name}" }
    val definition = wrapper.definition
    require(definition is D && matches(definition)) {
        "Unexpected storage type for ${Meta.name}.${property.name}"
    }
    @Suppress("UNCHECKED_CAST")
    return wrapper as FixedBytesDefinitionWrapper<T, T, IsPropertyContext, D, Any>
}

/** Keep width and signedness explicit for native number indices. */
fun <M : Any, T : Comparable<T>> FieldLayout<M>.numberProperty(
    property: KProperty1<M, T?>, type: NumberDescriptor<T>
) = fixedProperty<M, T, NumberDefinition<T>>(property) { it.type === type }

fun <M : Any> FieldLayout<M>.booleanProperty(property: KProperty1<M, Boolean?>) =
    fixedProperty<M, Boolean, BooleanDefinition>(property)

fun <M : Any> FieldLayout<M>.dateProperty(property: KProperty1<M, LocalDate?>) =
    fixedProperty<M, LocalDate, DateDefinition>(property)

fun <M : Any> FieldLayout<M>.dateTimeProperty(property: KProperty1<M, LocalDateTime?>) =
    fixedProperty<M, LocalDateTime, DateTimeDefinition>(property)

fun <M : Any, E : IndexedEnumComparable<E>> FieldLayout<M>.enumProperty(
    property: KProperty1<M, E?>, options: IndexedEnumDefinition<E>
) = fixedProperty<M, E, EnumDefinition<E>>(property) { it.enum === options }
