package maryk.core.models

import kotlin.reflect.KProperty1
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import maryk.core.models.getters.boolean as typedBoolean
import maryk.core.models.getters.date as typedDate
import maryk.core.models.getters.dateTime as typedDateTime
import maryk.core.models.getters.decimal as typedDecimal
import maryk.core.models.getters.embed as typedEmbed
import maryk.core.models.getters.enum as typedEnum
import maryk.core.models.getters.fixedBytes as typedFixedBytes
import maryk.core.models.getters.flexBytes as typedFlexBytes
import maryk.core.models.getters.geoPoint as typedGeoPoint
import maryk.core.models.getters.incrementingMap as typedIncrementingMap
import maryk.core.models.getters.list as typedList
import maryk.core.models.getters.map as typedMap
import maryk.core.models.getters.multiType as typedMultiType
import maryk.core.models.getters.number as typedNumber
import maryk.core.models.getters.reference as typedReference
import maryk.core.models.getters.set as typedSet
import maryk.core.models.getters.string as typedString
import maryk.core.models.getters.time as typedTime
import maryk.core.models.getters.valueObject as typedValueObject
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsSimpleValueDefinition
import maryk.core.properties.definitions.IsSubDefinition
import maryk.core.properties.definitions.IsUsableInMapValue
import maryk.core.properties.definitions.IsValueDefinition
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

/** Forward to the typed object DSL while preserving the original single-argument constructor defaults. */
inline fun <D : Any, reified V : String?> ObjectDataModel<D, *>.string(
    index: UInt, getter: KProperty1<D, V>, minSize: UInt? = null, maxSize: UInt? = null,
    regEx: String? = null, final: Boolean = false, unique: Boolean = false, default: String? = null,
    sensitive: Boolean = false
) = typedString(index, getter, minSize, maxSize, regEx, final, unique, default, sensitive,
    required = requiredForGetter(null is V))

inline fun <D : Any, N : Comparable<N>, reified V : N?> ObjectDataModel<D, *>.number(
    index: UInt, type: NumberDescriptor<N>, getter: KProperty1<D, V>, minValue: N? = null,
    maxValue: N? = null, final: Boolean = false, unique: Boolean = false, default: N? = null,
    sensitive: Boolean = false
) = typedNumber(index, type, getter, minValue, maxValue, final, unique, default, sensitive,
    required = requiredForGetter(null is V))

inline fun <D : Any, reified V : Boolean?> ObjectDataModel<D, *>.boolean(
    index: UInt, getter: KProperty1<D, V>, final: Boolean = false, default: Boolean? = null, sensitive: Boolean = false
) = typedBoolean(index, getter, final, default, sensitive,
    required = requiredForGetter(null is V))

inline fun <D : Any, reified V : LocalDate?> ObjectDataModel<D, *>.date(
    index: UInt, getter: KProperty1<D, V>, minValue: LocalDate? = null, maxValue: LocalDate? = null,
    final: Boolean = false, unique: Boolean = false, default: LocalDate? = null, sensitive: Boolean = false
) = typedDate(index, getter, minValue, maxValue, final, unique, default, sensitive,
    required = requiredForGetter(null is V))

inline fun <D : Any, R : IsRootDataModel, reified V : Key<R>?> ObjectDataModel<D, *>.reference(
    index: UInt, noinline dataModel: () -> R, getter: KProperty1<D, V>, final: Boolean = false, unique: Boolean = false
) = typedReference(index, dataModel, getter, final, unique,
    required = requiredForGetter(null is V))

inline fun <D : Any, N : ObjectDataModel<C, N>, C : Any, reified V : C?> ObjectDataModel<D, *>.embed(
    index: UInt, noinline dataModel: () -> N, getter: KProperty1<D, V>, final: Boolean = false
) = typedEmbed(index, dataModel, getter, final,
    required = requiredForGetter(null is V))

inline fun <D : Any, E : Any, CX : IsPropertyContext, reified V : List<E>?> ObjectDataModel<D, *>.list(
    index: UInt, getter: KProperty1<D, V>, valueDefinition: IsValueDefinition<E, CX>,
    minSize: UInt? = null, maxSize: UInt? = null, final: Boolean = false
) = typedList(index, getter, valueDefinition, minSize, maxSize, final,
    required = requiredForGetter(null is V))

inline fun <D : Any, K : Any, E : Any, CX : IsPropertyContext, reified V : Map<K, E>?> ObjectDataModel<D, *>.map(
    index: UInt, getter: KProperty1<D, V>, keyDefinition: IsSimpleValueDefinition<K, CX>,
    valueDefinition: IsSubDefinition<E, CX>, minSize: UInt? = null, maxSize: UInt? = null, final: Boolean = false
) = typedMap(index, getter, keyDefinition, valueDefinition, minSize, maxSize, final,
    required = requiredForGetter(null is V))

inline fun <D : Any, E : IndexedEnumComparable<E>, reified V : E?> ObjectDataModel<D, *>.enum(
    index: UInt, getter: KProperty1<D, V>, enum: IndexedEnumDefinition<E>, final: Boolean = false,
    default: E? = null, sensitive: Boolean = false
) = typedEnum(index, getter, enum, final, default, sensitive,
    required = requiredForGetter(null is V))

inline fun <D : Any, reified V : Bytes?> ObjectDataModel<D, *>.flexBytes(
    index: UInt, getter: KProperty1<D, V>, minSize: UInt? = null, maxSize: UInt? = null,
    final: Boolean = false, default: Bytes? = null, sensitive: Boolean = false
) = typedFlexBytes(index, getter, minSize, maxSize, final, default, sensitive,
    required = requiredForGetter(null is V))

inline fun <D : Any, E : Any, CX : IsPropertyContext, reified V : Set<E>?> ObjectDataModel<D, *>.set(
    index: UInt, getter: KProperty1<D, V>, valueDefinition: IsValueDefinition<E, CX>,
    minSize: UInt? = null, maxSize: UInt? = null, final: Boolean = false
) = typedSet(index, getter, valueDefinition, minSize, maxSize, final,
    required = requiredForGetter(null is V))

inline fun <D : Any, reified V : LocalDateTime?> ObjectDataModel<D, *>.dateTime(
    index: UInt, getter: KProperty1<D, V>, precision: TimePrecision = TimePrecision.SECONDS,
    minValue: LocalDateTime? = null, maxValue: LocalDateTime? = null, final: Boolean = false,
    unique: Boolean = false, default: LocalDateTime? = null, sensitive: Boolean = false
) = typedDateTime(index, getter, precision, minValue, maxValue, final, unique, default, sensitive,
    required = requiredForGetter(null is V))

inline fun <D : Any, C : ValueDataObject, N : IsValueDataModel<C, N>, reified V : C?> ObjectDataModel<D, *>.valueObject(
    index: UInt, getter: KProperty1<D, V>, dataModel: N, final: Boolean = false, unique: Boolean = false
) = typedValueObject(index, getter, dataModel, final, unique,
    required = requiredForGetter(null is V))

inline fun <D : Any, reified V : LocalTime?> ObjectDataModel<D, *>.time(
    index: UInt, getter: KProperty1<D, V>, precision: TimePrecision = TimePrecision.SECONDS,
    minValue: LocalTime? = null, maxValue: LocalTime? = null, final: Boolean = false,
    unique: Boolean = false, default: LocalTime? = null, sensitive: Boolean = false
) = typedTime(index, getter, precision, minValue, maxValue, final, unique, default, sensitive,
    required = requiredForGetter(null is V))

inline fun <D : Any, reified V : Decimal?> ObjectDataModel<D, *>.decimal(
    index: UInt, scale: UInt, getter: KProperty1<D, V>, minValue: Decimal? = null,
    maxValue: Decimal? = null, final: Boolean = false, unique: Boolean = false,
    default: Decimal? = null, sensitive: Boolean = false
) = typedDecimal(index, scale, getter, minValue, maxValue, final, unique, default, sensitive,
    required = requiredForGetter(null is V))

inline fun <D : Any, reified V : GeoPoint?> ObjectDataModel<D, *>.geoPoint(
    index: UInt, getter: KProperty1<D, V>, final: Boolean = false, default: GeoPoint? = null,
    sensitive: Boolean = false
) = typedGeoPoint(index, getter, final, default, sensitive,
    required = requiredForGetter(null is V))

inline fun <D : Any, reified V : Bytes?> ObjectDataModel<D, *>.fixedBytes(
    index: UInt, byteSize: Int, getter: KProperty1<D, V>, final: Boolean = false, unique: Boolean = false,
    default: Bytes? = null, sensitive: Boolean = false
) = typedFixedBytes(index, byteSize, getter, final, unique, default, sensitive,
    required = requiredForGetter(null is V))

inline fun <D : Any, K : Comparable<K>, E : Any, CX : IsPropertyContext, reified V : Map<K, E>?>
    ObjectDataModel<D, *>.incrementingMap(
    index: UInt, getter: KProperty1<D, V>, keyNumberDescriptor: NumberDescriptor<K>,
    valueDefinition: IsUsableInMapValue<E, CX>, minSize: UInt? = null, maxSize: UInt? = null, final: Boolean = false
) = typedIncrementingMap(index, getter, keyNumberDescriptor, valueDefinition, minSize, maxSize, final,
    required = requiredForGetter(null is V))

inline fun <D : Any, E : MultiTypeEnum<out T>, T : Any, reified V : TypedValue<E, T>?>
    ObjectDataModel<D, *>.multiType(
    index: UInt, getter: KProperty1<D, V>, typeEnum: MultiTypeEnumDefinition<E>,
    typeIsFinal: Boolean = true, final: Boolean = false, default: TypedValue<E, T>? = null
) = typedMultiType(index, getter, typeEnum, typeIsFinal, final, default,
    required = requiredForGetter(null is V))
