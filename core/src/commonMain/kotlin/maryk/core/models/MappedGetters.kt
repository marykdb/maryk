package maryk.core.models

import kotlin.reflect.KProperty1
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsSimpleValueDefinition
import maryk.core.properties.definitions.IsSubDefinition
import maryk.core.properties.definitions.IsUsableInMapValue
import maryk.core.properties.definitions.IsValueDefinition
import maryk.core.properties.definitions.boolean as nativeBoolean
import maryk.core.properties.definitions.date as nativeDate
import maryk.core.properties.definitions.dateTime as nativeDateTime
import maryk.core.properties.definitions.decimal as nativeDecimal
import maryk.core.properties.definitions.embed as nativeEmbed
import maryk.core.properties.definitions.enum as nativeEnum
import maryk.core.properties.definitions.fixedBytes as nativeFixedBytes
import maryk.core.properties.definitions.flexBytes as nativeBytes
import maryk.core.properties.definitions.geoPoint as nativeGeoPoint
import maryk.core.properties.definitions.incrementingMap as nativeIncMap
import maryk.core.properties.definitions.list as nativeList
import maryk.core.properties.definitions.map as nativeMap
import maryk.core.properties.definitions.multiType as nativeMultiType
import maryk.core.properties.definitions.number as nativeNumber
import maryk.core.properties.definitions.reference as nativeReference
import maryk.core.properties.definitions.set as nativeSet
import maryk.core.properties.definitions.string as nativeString
import maryk.core.properties.definitions.time as nativeTime
import maryk.core.properties.definitions.valueObject as nativeValue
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

/** For final scalar types only getter nullability differs. Subtype-capable fields retain their reified cast.
 * Keep one reader implementation across all native fields, including large models. */
@PublishedApi
internal fun <T : Any, V : T?> nativeRead(nullable: Boolean): (T?) -> V = { value ->
    @Suppress("UNCHECKED_CAST")
    (if (nullable) value else requireNotNull(value) { "Missing required value" }) as V
}

/** Keep the native wrapper for key definitions, query paths and indexes. */
inline fun <D : Any, reified V : String?> MappedModel<*, D>.string(
    index: UInt, getter: KProperty1<D, V>, minSize: UInt? = null, maxSize: UInt? = null,
    regEx: String? = null, final: Boolean = false, unique: Boolean = false, default: String? = null,
    sensitive: Boolean = false
) = bindings.owner.nativeString(index, required = null !is V, minSize = minSize, maxSize = maxSize,
    regEx = regEx, final = final, unique = unique, default = default, sensitive = sensitive)
    .bind(getter, { it }, nativeRead(null is V))

inline fun <D : Any, N : Comparable<N>, reified V : N?> MappedModel<*, D>.number(
    index: UInt, type: NumberDescriptor<N>, getter: KProperty1<D, V>, minValue: N? = null,
    maxValue: N? = null, final: Boolean = false, unique: Boolean = false, default: N? = null,
    sensitive: Boolean = false
) = bindings.owner.nativeNumber(index, type, required = null !is V, minValue = minValue, maxValue = maxValue,
    final = final, unique = unique, default = default, sensitive = sensitive).bind(getter, { it }, { it as V })

inline fun <D : Any, reified V : Boolean?> MappedModel<*, D>.boolean(
    index: UInt, getter: KProperty1<D, V>, final: Boolean = false, default: Boolean? = null, sensitive: Boolean = false
) = bindings.owner.nativeBoolean(index, required = null !is V, final = final, default = default, sensitive = sensitive)
    .bind(getter, { it }, nativeRead(null is V))

inline fun <D : Any, reified V : LocalDate?> MappedModel<*, D>.date(
    index: UInt, getter: KProperty1<D, V>, minValue: LocalDate? = null, maxValue: LocalDate? = null,
    final: Boolean = false, unique: Boolean = false, default: LocalDate? = null, sensitive: Boolean = false
) = bindings.owner.nativeDate(index, required = null !is V, minValue = minValue, maxValue = maxValue,
    final = final, unique = unique, default = default, sensitive = sensitive).bind(getter, { it }, nativeRead(null is V))

inline fun <D : Any, R : IsRootDataModel, reified V : Key<R>?> MappedModel<*, D>.reference(
    index: UInt, noinline dataModel: () -> R, getter: KProperty1<D, V>, final: Boolean = false, unique: Boolean = false
) = bindings.owner.nativeReference(index, dataModel = dataModel, required = null !is V, final = final, unique = unique)
    .bind(getter, { it }, nativeRead(null is V))

/** Embed a constructor-backed object without declaring its fields twice. */
inline fun <D : Any, C : Any, N : IsObjectDataModel<C>, reified V : C?> MappedModel<*, D>.embed(
    index: UInt, dataModel: ObjectDataModel<C, N>, getter: KProperty1<D, V>, final: Boolean = false
) = embed(index, { dataModel.storedModel }, getter, final)

inline fun <D : Any, N, C : Any, reified V : C?> MappedModel<*, D>.embed(
    index: UInt, noinline dataModel: () -> N, getter: KProperty1<D, V>, final: Boolean = false
) where N : TypedValuesDataModel<N>, N : MappedModel<N, C> =
    bindings.owner.nativeEmbed(index, dataModel, required = null !is V, final = final)
        .bind(getter, { value -> value?.let { dataModel().encode(it) } },
            { row -> row?.let { dataModel().decode(it) } as V })

inline fun <D : Any, E : Any, CX : IsPropertyContext, reified V : List<E>?> MappedModel<*, D>.list(
    index: UInt, getter: KProperty1<D, V>, valueDefinition: IsValueDefinition<E, CX>,
    minSize: UInt? = null, maxSize: UInt? = null, final: Boolean = false
) = bindings.owner.nativeList(index, required = null !is V, final = final, minSize = minSize,
    maxSize = maxSize, valueDefinition = valueDefinition).bind(getter, { it }, { it as V })

inline fun <D : Any, K : Any, E : Any, CX : IsPropertyContext, reified V : Map<K, E>?> MappedModel<*, D>.map(
    index: UInt, getter: KProperty1<D, V>, keyDefinition: IsSimpleValueDefinition<K, CX>,
    valueDefinition: IsSubDefinition<E, CX>, minSize: UInt? = null, maxSize: UInt? = null, final: Boolean = false
) = bindings.owner.nativeMap(index, required = null !is V, final = final, minSize = minSize, maxSize = maxSize,
    keyDefinition = keyDefinition, valueDefinition = valueDefinition).bind(getter, { it }, { it as V })

inline fun <D : Any, K : Comparable<K>, E : Any, CX : IsPropertyContext, reified V : Map<K, E>?>
    MappedModel<*, D>.incrementingMap(
    index: UInt, getter: KProperty1<D, V>, keyNumberDescriptor: NumberDescriptor<K>,
    valueDefinition: IsUsableInMapValue<E, CX>, minSize: UInt? = null, maxSize: UInt? = null, final: Boolean = false
) = bindings.owner.nativeIncMap(index, required = null !is V, final = final, minSize = minSize, maxSize = maxSize,
    keyNumberDescriptor = keyNumberDescriptor, valueDefinition = valueDefinition).bind(getter, { it }, { it as V })

inline fun <D : Any, E : MultiTypeEnum<out T>, T : Any, reified V : TypedValue<E, T>?>
    MappedModel<*, D>.multiType(
    index: UInt, getter: KProperty1<D, V>, typeEnum: MultiTypeEnumDefinition<E>,
    typeIsFinal: Boolean = true, final: Boolean = false, default: TypedValue<E, T>? = null
) = bindings.owner.nativeMultiType(index, required = null !is V, final = final,
    typeEnum = typeEnum, typeIsFinal = typeIsFinal, default = default).bind(getter, { it }, { it as V })

inline fun <D : Any, E : IndexedEnumComparable<E>, reified V : E?> MappedModel<*, D>.enum(
    index: UInt, getter: KProperty1<D, V>, enum: IndexedEnumDefinition<E>, final: Boolean = false,
    default: E? = null, sensitive: Boolean = false
) = bindings.owner.nativeEnum(index, enum, required = null !is V, final = final, default = default, sensitive = sensitive)
    .bind(getter, { it }, { it as V })

inline fun <D : Any, reified V : Bytes?> MappedModel<*, D>.flexBytes(
    index: UInt, getter: KProperty1<D, V>, minSize: UInt? = null, maxSize: UInt? = null,
    final: Boolean = false, default: Bytes? = null, sensitive: Boolean = false
) = bindings.owner.nativeBytes(index, required = null !is V, minSize = minSize, maxSize = maxSize,
    final = final, default = default, sensitive = sensitive)
    .bind(getter, { it }, { it as V })

inline fun <D : Any, E : Any, CX : IsPropertyContext, reified V : Set<E>?> MappedModel<*, D>.set(
    index: UInt, getter: KProperty1<D, V>, valueDefinition: IsValueDefinition<E, CX>,
    minSize: UInt? = null, maxSize: UInt? = null, final: Boolean = false
) = bindings.owner.nativeSet(index, required = null !is V, final = final, minSize = minSize,
    maxSize = maxSize, valueDefinition = valueDefinition)
    .bind(getter, { it }, { it as V })

inline fun <D : Any, reified V : LocalDateTime?> MappedModel<*, D>.dateTime(
    index: UInt, getter: KProperty1<D, V>, precision: TimePrecision = TimePrecision.SECONDS,
    minValue: LocalDateTime? = null, maxValue: LocalDateTime? = null, final: Boolean = false,
    unique: Boolean = false, default: LocalDateTime? = null, sensitive: Boolean = false
) = bindings.owner.nativeDateTime(index, required = null !is V, precision = precision, minValue = minValue,
    maxValue = maxValue, final = final, unique = unique, default = default, sensitive = sensitive)
    .bind(getter, { it }, nativeRead(null is V))

inline fun <D : Any, C : ValueDataObject, N : IsValueDataModel<C, N>, reified V : C?> MappedModel<*, D>.valueObject(
    index: UInt, getter: KProperty1<D, V>, dataModel: N, final: Boolean = false, unique: Boolean = false
) = bindings.owner.nativeValue(index, dataModel, required = null !is V, final = final, unique = unique)
    .bind(getter, { it }, { it as V })

inline fun <D : Any, reified V : LocalTime?> MappedModel<*, D>.time(
    index: UInt, getter: KProperty1<D, V>, precision: TimePrecision = TimePrecision.SECONDS,
    minValue: LocalTime? = null, maxValue: LocalTime? = null, final: Boolean = false,
    unique: Boolean = false, default: LocalTime? = null, sensitive: Boolean = false
) = bindings.owner.nativeTime(index, required = null !is V, precision = precision, minValue = minValue,
    maxValue = maxValue, final = final, unique = unique, default = default, sensitive = sensitive)
    .bind(getter, { it }, nativeRead(null is V))

inline fun <D : Any, reified V : Decimal?> MappedModel<*, D>.decimal(
    index: UInt, scale: UInt, getter: KProperty1<D, V>, minValue: Decimal? = null,
    maxValue: Decimal? = null, final: Boolean = false, unique: Boolean = false,
    default: Decimal? = null, sensitive: Boolean = false
) = bindings.owner.nativeDecimal(index, scale, required = null !is V, minValue = minValue,
    maxValue = maxValue, final = final, unique = unique, default = default, sensitive = sensitive)
    .bind(getter, { it }, nativeRead(null is V))

inline fun <D : Any, reified V : GeoPoint?> MappedModel<*, D>.geoPoint(
    index: UInt, getter: KProperty1<D, V>, final: Boolean = false, default: GeoPoint? = null,
    sensitive: Boolean = false
) = bindings.owner.nativeGeoPoint(index, required = null !is V, final = final, default = default, sensitive = sensitive)
    .bind(getter, { it }, nativeRead(null is V))

inline fun <D : Any, reified V : Bytes?> MappedModel<*, D>.fixedBytes(
    index: UInt, byteSize: Int, getter: KProperty1<D, V>, final: Boolean = false, unique: Boolean = false,
    default: Bytes? = null, sensitive: Boolean = false
) = bindings.owner.nativeFixedBytes(index, byteSize, required = null !is V, final = final, unique = unique,
    default = default, sensitive = sensitive)
    .bind(getter, { it }, { it as V })
