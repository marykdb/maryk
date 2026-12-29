package maryk.core.models.getters

import kotlin.reflect.KProperty1
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import maryk.core.models.IsRootDataModel
import maryk.core.models.IsTypedObjectDataModel
import maryk.core.models.IsValueDataModel
import maryk.core.models.TypedObjectDataModel
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsSimpleValueDefinition
import maryk.core.properties.definitions.IsSubDefinition
import maryk.core.properties.definitions.IsUsableInMapValue
import maryk.core.properties.definitions.IsValueDefinition
import maryk.core.properties.definitions.ListDefinition
import maryk.core.properties.definitions.SetDefinition
import maryk.core.properties.definitions.boolean as objectBoolean
import maryk.core.properties.definitions.date as objectDate
import maryk.core.properties.definitions.dateTime as objectDateTime
import maryk.core.properties.definitions.decimal as objectDecimal
import maryk.core.properties.definitions.embedObject as objectEmbed
import maryk.core.properties.definitions.enum as objectEnum
import maryk.core.properties.definitions.fixedBytes as objectFixedBytes
import maryk.core.properties.definitions.flexBytes as objectBytes
import maryk.core.properties.definitions.geoPoint as objectGeoPoint
import maryk.core.properties.definitions.incrementingMap as objectIncMap
import maryk.core.properties.definitions.map as objectMap
import maryk.core.properties.definitions.multiType as objectMultiType
import maryk.core.properties.definitions.number as objectNumber
import maryk.core.properties.definitions.reference as objectReference
import maryk.core.properties.definitions.string as objectString
import maryk.core.properties.definitions.time as objectTime
import maryk.core.properties.definitions.valueObject as objectValue
import maryk.core.properties.definitions.wrapper.ListField
import maryk.core.properties.definitions.wrapper.ObjectDefinitionWrapperDelegateLoader
import maryk.core.properties.definitions.wrapper.SetField
import maryk.core.properties.enum.IndexedEnumComparable
import maryk.core.properties.enum.IndexedEnumDefinition
import maryk.core.properties.enum.MultiTypeEnum
import maryk.core.properties.enum.MultiTypeEnumDefinition
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Decimal
import maryk.core.properties.types.GeoPoint
import maryk.core.properties.types.Key
import maryk.core.properties.types.TimePrecision
import maryk.core.properties.types.TypedValue
import maryk.core.properties.types.ValueDataObject
import maryk.core.properties.types.numeric.NumberDescriptor

/** Opt into DTO nullability even for models with a hand-written decoder. Keep native wrappers. */
inline fun <D : Any, reified V : String?> TypedObjectDataModel<D, *, *, *>.string(
    index: UInt, getter: KProperty1<D, V>, minSize: UInt? = null, maxSize: UInt? = null,
    regEx: String? = null, final: Boolean = false, unique: Boolean = false, default: String? = null,
    sensitive: Boolean = false,
    required: Boolean = null !is V
) = objectString<V, D>(index, getter, required = required, minSize = minSize, maxSize = maxSize,
    regEx = regEx, final = final, unique = unique, default = default, sensitive = sensitive)

inline fun <D : Any, N : Comparable<N>, reified V : N?> TypedObjectDataModel<D, *, *, *>.number(
    index: UInt, type: NumberDescriptor<N>, getter: KProperty1<D, V>, minValue: N? = null,
    maxValue: N? = null, final: Boolean = false, unique: Boolean = false, default: N? = null,
    sensitive: Boolean = false,
    required: Boolean = null !is V
) = objectNumber<N, V, D>(index, getter, type, required = required, minValue = minValue, maxValue = maxValue,
    final = final, unique = unique, default = default, sensitive = sensitive)

inline fun <D : Any, reified V : Boolean?> TypedObjectDataModel<D, *, *, *>.boolean(
    index: UInt, getter: KProperty1<D, V>, final: Boolean = false, default: Boolean? = null, sensitive: Boolean = false,
    required: Boolean = null !is V
) = objectBoolean<V, D, IsPropertyContext>(index, getter, required = required, final = final, default = default, sensitive = sensitive)

inline fun <D : Any, reified V : LocalDate?> TypedObjectDataModel<D, *, *, *>.date(
    index: UInt, getter: KProperty1<D, V>, minValue: LocalDate? = null, maxValue: LocalDate? = null,
    final: Boolean = false, unique: Boolean = false, default: LocalDate? = null, sensitive: Boolean = false,
    required: Boolean = null !is V
) = objectDate<V, D>(index, getter, required = required, minValue = minValue, maxValue = maxValue,
    final = final, unique = unique, default = default, sensitive = sensitive)

inline fun <D : Any, R : IsRootDataModel, reified V : Key<R>?> TypedObjectDataModel<D, *, *, *>.reference(
    index: UInt, noinline dataModel: () -> R, getter: KProperty1<D, V>, final: Boolean = false, unique: Boolean = false,
    required: Boolean = null !is V
) = objectReference<R, V, D>(index, getter, dataModel = dataModel, required = required, final = final, unique = unique)

inline fun <D : Any, C : Any, I : IsPropertyContext, X : IsPropertyContext, N : IsTypedObjectDataModel<C, N, I, X>, reified V : C?> TypedObjectDataModel<D, *, *, *>.embed(
    index: UInt, noinline dataModel: () -> N, getter: KProperty1<D, V>, final: Boolean = false,
    required: Boolean = null !is V
) = objectEmbed<V, D, C, N, I, X>(index, getter, dataModel, required = required, final = final)

inline fun <D : Any, E : Any, CX : IsPropertyContext, reified V : List<E>?> TypedObjectDataModel<D, *, *, *>.list(
    index: UInt, getter: KProperty1<D, V>, valueDefinition: IsValueDefinition<E, CX>,
    minSize: UInt? = null, maxSize: UInt? = null, final: Boolean = false,
    required: Boolean = null !is V
) = listField(index, getter, valueDefinition, minSize, maxSize, final, required)

@PublishedApi
internal fun <D : Any, E : Any, CX : IsPropertyContext, V : List<E>?> TypedObjectDataModel<D, *, *, *>.listField(
    index: UInt, getter: KProperty1<D, V>, valueDefinition: IsValueDefinition<E, CX>,
    minSize: UInt?, maxSize: UInt?, final: Boolean, required: Boolean
) = ObjectDefinitionWrapperDelegateLoader(this) { name ->
    ListField(index, name, ListDefinition(required, final, minSize, maxSize, valueDefinition), getter)
}

inline fun <D : Any, K : Any, E : Any, CX : IsPropertyContext, reified V : Map<K, E>?> TypedObjectDataModel<D, *, *, *>.map(
    index: UInt, getter: KProperty1<D, V>, keyDefinition: IsSimpleValueDefinition<K, CX>,
    valueDefinition: IsSubDefinition<E, CX>, minSize: UInt? = null, maxSize: UInt? = null, final: Boolean = false,
    required: Boolean = null !is V
) = objectMap<K, E, V, D, CX>(index, getter, required = required, final = final, minSize = minSize, maxSize = maxSize,
    keyDefinition = keyDefinition, valueDefinition = valueDefinition)

inline fun <D : Any, E : IndexedEnumComparable<E>, reified V : E?> TypedObjectDataModel<D, *, *, *>.enum(
    index: UInt, getter: KProperty1<D, V>, enum: IndexedEnumDefinition<E>, final: Boolean = false,
    default: E? = null, sensitive: Boolean = false,
    required: Boolean = null !is V
) = objectEnum<E, V, D>(index, getter, enum, required = required, final = final, default = default, sensitive = sensitive)

inline fun <D : Any, reified V : Bytes?> TypedObjectDataModel<D, *, *, *>.flexBytes(
    index: UInt, getter: KProperty1<D, V>, minSize: UInt? = null, maxSize: UInt? = null,
    final: Boolean = false, default: Bytes? = null, sensitive: Boolean = false,
    required: Boolean = null !is V
) = objectBytes<V, D>(index, getter, required = required, minSize = minSize, maxSize = maxSize,
    final = final, default = default, sensitive = sensitive)

inline fun <D : Any, E : Any, CX : IsPropertyContext, reified V : Set<E>?> TypedObjectDataModel<D, *, *, *>.set(
    index: UInt, getter: KProperty1<D, V>, valueDefinition: IsValueDefinition<E, CX>,
    minSize: UInt? = null, maxSize: UInt? = null, final: Boolean = false,
    required: Boolean = null !is V
) = setField(index, getter, valueDefinition, minSize, maxSize, final, required)

@PublishedApi
internal fun <D : Any, E : Any, CX : IsPropertyContext, V : Set<E>?> TypedObjectDataModel<D, *, *, *>.setField(
    index: UInt, getter: KProperty1<D, V>, valueDefinition: IsValueDefinition<E, CX>,
    minSize: UInt?, maxSize: UInt?, final: Boolean, required: Boolean
) = ObjectDefinitionWrapperDelegateLoader(this) { name ->
    SetField(index, name, SetDefinition(required, final, minSize, maxSize, valueDefinition), getter)
}

inline fun <D : Any, reified V : LocalDateTime?> TypedObjectDataModel<D, *, *, *>.dateTime(
    index: UInt, getter: KProperty1<D, V>, precision: TimePrecision = TimePrecision.SECONDS,
    minValue: LocalDateTime? = null, maxValue: LocalDateTime? = null, final: Boolean = false,
    unique: Boolean = false, default: LocalDateTime? = null, sensitive: Boolean = false,
    required: Boolean = null !is V
) = objectDateTime<V, D>(index, getter, required = required, precision = precision, minValue = minValue,
    maxValue = maxValue, final = final, unique = unique, default = default, sensitive = sensitive)

inline fun <D : Any, C : ValueDataObject, N : IsValueDataModel<C, N>, reified V : C?> TypedObjectDataModel<D, *, *, *>.valueObject(
    index: UInt, getter: KProperty1<D, V>, dataModel: N, final: Boolean = false, unique: Boolean = false,
    required: Boolean = null !is V
) = objectValue<V, D, C, N>(index, getter, dataModel, required = required, final = final, unique = unique)

inline fun <D : Any, reified V : LocalTime?> TypedObjectDataModel<D, *, *, *>.time(
    index: UInt, getter: KProperty1<D, V>, precision: TimePrecision = TimePrecision.SECONDS,
    minValue: LocalTime? = null, maxValue: LocalTime? = null, final: Boolean = false,
    unique: Boolean = false, default: LocalTime? = null, sensitive: Boolean = false,
    required: Boolean = null !is V
) = objectTime<V, D>(index, getter, required = required, precision = precision, minValue = minValue,
    maxValue = maxValue, final = final, unique = unique, default = default, sensitive = sensitive)

inline fun <D : Any, reified V : Decimal?> TypedObjectDataModel<D, *, *, *>.decimal(
    index: UInt, scale: UInt, getter: KProperty1<D, V>, minValue: Decimal? = null,
    maxValue: Decimal? = null, final: Boolean = false, unique: Boolean = false,
    default: Decimal? = null, sensitive: Boolean = false,
    required: Boolean = null !is V
) = objectDecimal<V, D>(index, getter, scale, required = required, minValue = minValue,
    maxValue = maxValue, final = final, unique = unique, default = default, sensitive = sensitive)

inline fun <D : Any, reified V : GeoPoint?> TypedObjectDataModel<D, *, *, *>.geoPoint(
    index: UInt, getter: KProperty1<D, V>, final: Boolean = false, default: GeoPoint? = null,
    sensitive: Boolean = false,
    required: Boolean = null !is V
) = objectGeoPoint<V, D>(index, getter, required = required, final = final, default = default, sensitive = sensitive)

inline fun <D : Any, reified V : Bytes?> TypedObjectDataModel<D, *, *, *>.fixedBytes(
    index: UInt, byteSize: Int, getter: KProperty1<D, V>, final: Boolean = false, unique: Boolean = false,
    default: Bytes? = null, sensitive: Boolean = false,
    required: Boolean = null !is V
) = objectFixedBytes<V, D>(index, getter, byteSize, required = required, final = final, unique = unique,
    default = default, sensitive = sensitive)

inline fun <D : Any, K : Comparable<K>, E : Any, CX : IsPropertyContext, reified V : Map<K, E>?>
    TypedObjectDataModel<D, *, *, *>.incrementingMap(
    index: UInt, getter: KProperty1<D, V>, keyNumberDescriptor: NumberDescriptor<K>,
    valueDefinition: IsUsableInMapValue<E, CX>, minSize: UInt? = null, maxSize: UInt? = null, final: Boolean = false,
    required: Boolean = null !is V
) = objectIncMap<K, E, V, D, CX>(index, getter, required = required, final = final, minSize = minSize, maxSize = maxSize,
    keyNumberDescriptor = keyNumberDescriptor, valueDefinition = valueDefinition)

inline fun <D : Any, E : MultiTypeEnum<out T>, T : Any, reified V : TypedValue<E, T>?>
    TypedObjectDataModel<D, *, *, *>.multiType(
    index: UInt, getter: KProperty1<D, V>, typeEnum: MultiTypeEnumDefinition<E>,
    typeIsFinal: Boolean = true, final: Boolean = false, default: TypedValue<E, T>? = null,
    required: Boolean = null !is V
) = objectMultiType<E, T, V, D>(index, getter, required = required, final = final,
    typeEnum = typeEnum, typeIsFinal = typeIsFinal, default = default)
