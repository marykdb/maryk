package maryk

import kotlin.reflect.KProperty1
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.DateTimeDefinition
import maryk.core.properties.definitions.FixedBytesDefinition
import maryk.core.properties.definitions.wrapper.FixedBytesDefinitionWrapper
import maryk.core.properties.enum.IndexedEnumComparable
import maryk.core.properties.enum.IndexedEnumDefinition
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.numeric.NumberDescriptor

/** Reuse the same conversion at model declaration and selection, including its precision. */
fun <M : Any, V : Any> DataModel<M>.dateTimeProperty(
    property: KProperty1<M, V?>, storage: StorageType<V, LocalDateTime>
): FixedBytesDefinitionWrapper<LocalDateTime, LocalDateTime, IsPropertyContext, DateTimeDefinition, Any> {
    require(storage.definition is DateTimeDefinition)
    return boundProperty(property, storage)
}

/** The binding owns the fixed byte count and the conversion from the Kotlin property. */
fun <M : Any, V : Any> DataModel<M>.fixedBytesProperty(
    property: KProperty1<M, V?>, storage: StorageType<V, Bytes>
): FixedBytesDefinitionWrapper<Bytes, Bytes, IsPropertyContext, FixedBytesDefinition, Any> {
    require(storage.definition is FixedBytesDefinition)
    return boundProperty(property, storage)
}

// Preserve the original JVM entry points without introducing additional extension overloads.
internal fun <M : Any, T : Comparable<T>> numberProperty(
    model: DataModel<M>, property: KProperty1<M, T?>, type: NumberDescriptor<T>
) = model.numberProperty(property, type)
internal fun <M : Any> booleanProperty(model: DataModel<M>, property: KProperty1<M, Boolean?>) =
    model.booleanProperty(property)
internal fun <M : Any> dateProperty(model: DataModel<M>, property: KProperty1<M, LocalDate?>) =
    model.dateProperty(property)
internal fun <M : Any> dateTimeProperty(model: DataModel<M>, property: KProperty1<M, LocalDateTime?>) =
    model.dateTimeProperty(property)
internal fun <M : Any, E : IndexedEnumComparable<E>> enumProperty(
    model: DataModel<M>, property: KProperty1<M, E?>, options: IndexedEnumDefinition<E>
) = model.enumProperty(property, options)
