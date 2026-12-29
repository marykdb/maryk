package maryk.refs.dsl

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import maryk.core.models.*
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.*
import maryk.core.properties.enum.*
import maryk.core.properties.types.*
import maryk.core.properties.types.numeric.NumberDescriptor
import maryk.core.values.Values

// Keep the native argument order, including positional Booleans. A runtime flag
// controls schema validation but cannot refine the Kotlin result type.
private const val REQUIRED_HINT =
    "Use .optional() instead of required = false. For required = true, omit required. " +
        "For a variable, use .requiredIf(flag)."

@Deprecated(REQUIRED_HINT, ReplaceWith("boolean(index, name, alternativeNames, final, sensitive, default).requiredIf(required)", "maryk.refs.dsl.boolean"))
fun TypedValuesDataModel<*>.boolean(
    index: UInt,
    name: String? = null,
    required: Boolean,
    final: Boolean = false,
    sensitive: Boolean = false,
    default: Boolean? = null,
    alternativeNames: Set<String>? = null,
) = boolean(index, name, alternativeNames, final, sensitive, default).requiredIf(required)

@Deprecated(REQUIRED_HINT, ReplaceWith("date(index, name, alternativeNames, final, sensitive, unique, minValue, maxValue, default).requiredIf(required)", "maryk.refs.dsl.date"))
fun TypedValuesDataModel<*>.date(
    index: UInt,
    name: String? = null,
    required: Boolean,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    minValue: LocalDate? = null,
    maxValue: LocalDate? = null,
    default: LocalDate? = null,
    alternativeNames: Set<String>? = null,
) = date(
    index, name, alternativeNames, final, sensitive, unique, minValue, maxValue,
    default
).requiredIf(required)

@Deprecated(REQUIRED_HINT, ReplaceWith("dateTime(index, name, alternativeNames, final, sensitive, unique, precision, minValue, maxValue, default).requiredIf(required)", "maryk.refs.dsl.dateTime"))
fun TypedValuesDataModel<*>.dateTime(
    index: UInt,
    name: String? = null,
    required: Boolean,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    precision: TimePrecision = TimePrecision.SECONDS,
    minValue: LocalDateTime? = null,
    maxValue: LocalDateTime? = null,
    default: LocalDateTime? = null,
    alternativeNames: Set<String>? = null,
) = dateTime(
    index, name, alternativeNames, final, sensitive, unique, precision, minValue,
    maxValue, default
).requiredIf(required)

@Deprecated(REQUIRED_HINT, ReplaceWith("decimal(index, scale, name, alternativeNames, final, sensitive, unique, minValue, maxValue, default, reversedStorage, byteSize).requiredIf(required)", "maryk.refs.dsl.decimal"))
fun TypedValuesDataModel<*>.decimal(
    index: UInt,
    scale: UInt,
    name: String? = null,
    required: Boolean,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    minValue: Decimal? = null,
    maxValue: Decimal? = null,
    default: Decimal? = null,
    reversedStorage: Boolean? = null,
    alternativeNames: Set<String>? = null,
    byteSize: Int = 8,
) = decimal(
    index, scale, name, alternativeNames, final, sensitive, unique, minValue, maxValue,
    default, reversedStorage, byteSize
).requiredIf(required)

@Deprecated(REQUIRED_HINT, ReplaceWith("embed(index, dataModel, name, alternativeNames, final, default).requiredIf(required)", "maryk.refs.dsl.embed"))
fun <DM : IsValuesDataModel> TypedValuesDataModel<*>.embed(
    index: UInt,
    dataModel: () -> DM,
    name: String? = null,
    required: Boolean,
    final: Boolean = false,
    default: Values<DM>? = null,
    alternativeNames: Set<String>? = null,
) = embed(index, dataModel, name, alternativeNames, final, default).requiredIf(required)

@Deprecated(REQUIRED_HINT, ReplaceWith("embedObject(index, dataModel, name, alternativeNames, final, default).requiredIf(required)", "maryk.refs.dsl.embedObject"))
fun <DO : Any, P : IsTypedObjectDataModel<DO, IsObjectDataModel<DO>, CXI, CX>, CXI : IsPropertyContext, CX : IsPropertyContext> TypedValuesDataModel<*>.embedObject(
    index: UInt,
    dataModel: () -> P,
    name: String? = null,
    required: Boolean,
    final: Boolean = false,
    default: DO? = null,
    alternativeNames: Set<String>? = null,
) = embedObject(index, dataModel, name, alternativeNames, final, default).requiredIf(required)

@Deprecated(REQUIRED_HINT, ReplaceWith("enum(index, enum, name, alternativeNames, final, sensitive, unique, minValue, maxValue, default).requiredIf(required)", "maryk.refs.dsl.enum"))
fun <E : IndexedEnumComparable<E>> TypedValuesDataModel<*>.enum(
    index: UInt,
    enum: IndexedEnumDefinition<E>,
    name: String? = null,
    required: Boolean,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    minValue: E? = null,
    maxValue: E? = null,
    default: E? = null,
    alternativeNames: Set<String>? = null,
) = enum(
    index, enum, name, alternativeNames, final, sensitive, unique, minValue, maxValue,
    default
).requiredIf(required)

@Deprecated(REQUIRED_HINT, ReplaceWith("fixedBytes(index, byteSize, name, alternativeNames, final, sensitive, unique, minValue, maxValue, default).requiredIf(required)", "maryk.refs.dsl.fixedBytes"))
fun TypedValuesDataModel<*>.fixedBytes(
    index: UInt,
    byteSize: Int,
    name: String? = null,
    required: Boolean,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    minValue: Bytes? = null,
    maxValue: Bytes? = null,
    default: Bytes? = null,
    alternativeNames: Set<String>? = null,
) = fixedBytes(
    index, byteSize, name, alternativeNames, final, sensitive, unique, minValue,
    maxValue, default
).requiredIf(required)

@Deprecated(REQUIRED_HINT, ReplaceWith("flexBytes(index, alternativeNames, name, final, unique, minValue, maxValue, default, minSize, maxSize, sensitive).requiredIf(required)", "maryk.refs.dsl.flexBytes"))
fun TypedValuesDataModel<*>.flexBytes(
    index: UInt,
    required: Boolean,
    name: String? = null,
    final: Boolean = false,
    unique: Boolean = false,
    minValue: Bytes? = null,
    maxValue: Bytes? = null,
    default: Bytes? = null,
    minSize: UInt? = null,
    maxSize: UInt? = null,
    alternativeNames: Set<String>? = null,
    sensitive: Boolean = false,
) = flexBytes(
    index, alternativeNames, name, final, unique, minValue, maxValue, default, minSize,
    maxSize, sensitive
).requiredIf(required)

@Deprecated(REQUIRED_HINT, ReplaceWith("geoPoint(index, name, alternativeNames, final, sensitive, default).requiredIf(required)", "maryk.refs.dsl.geoPoint"))
fun TypedValuesDataModel<*>.geoPoint(
    index: UInt,
    name: String? = null,
    required: Boolean,
    final: Boolean = false,
    sensitive: Boolean = false,
    default: GeoPoint? = null,
    alternativeNames: Set<String>? = null,
) = geoPoint(index, name, alternativeNames, final, sensitive, default).requiredIf(required)

@Deprecated(REQUIRED_HINT, ReplaceWith("incrementingMap(index, name, alternativeNames, final, minSize, maxSize, keyNumberDescriptor, valueDefinition).requiredIf(required)", "maryk.refs.dsl.incrementingMap"))
fun <K : Comparable<K>, V : Any, CX : IsPropertyContext> TypedValuesDataModel<*>.incrementingMap(
    index: UInt,
    name: String? = null,
    required: Boolean,
    final: Boolean = false,
    minSize: UInt? = null,
    maxSize: UInt? = null,
    keyNumberDescriptor: NumberDescriptor<K>,
    valueDefinition: IsUsableInMapValue<V, CX>,
    alternativeNames: Set<String>? = null,
) = incrementingMap(
    index, name, alternativeNames, final, minSize, maxSize, keyNumberDescriptor,
    valueDefinition
).requiredIf(required)

@Deprecated(REQUIRED_HINT, ReplaceWith("list(index, name, alternativeNames, final, minSize, maxSize, valueDefinition, default).requiredIf(required)", "maryk.refs.dsl.list"))
fun <T : Any, CX : IsPropertyContext> TypedValuesDataModel<*>.list(
    index: UInt,
    name: String? = null,
    required: Boolean,
    final: Boolean = false,
    minSize: UInt? = null,
    maxSize: UInt? = null,
    valueDefinition: IsValueDefinition<T, CX>,
    default: List<T>? = null,
    alternativeNames: Set<String>? = null,
) = list(
    index, name, alternativeNames, final, minSize, maxSize, valueDefinition,
    default
).requiredIf(required)

@Deprecated(REQUIRED_HINT, ReplaceWith("map(index, name, alternativeNames, final, minSize, maxSize, keyDefinition, valueDefinition, default).requiredIf(required)", "maryk.refs.dsl.map"))
fun <K : Any, V : Any, CX : IsPropertyContext> TypedValuesDataModel<*>.map(
    index: UInt,
    name: String? = null,
    required: Boolean,
    final: Boolean = false,
    minSize: UInt? = null,
    maxSize: UInt? = null,
    keyDefinition: IsSimpleValueDefinition<K, CX>,
    valueDefinition: IsSubDefinition<V, CX>,
    default: Map<K, V>? = null,
    alternativeNames: Set<String>? = null,
) = map(
    index, name, alternativeNames, final, minSize, maxSize, keyDefinition,
    valueDefinition, default
).requiredIf(required)

@Deprecated(REQUIRED_HINT, ReplaceWith("multiType(index, name, alternativeNames, final, typeEnum, typeIsFinal, default).requiredIf(required)", "maryk.refs.dsl.multiType"))
fun <E : MultiTypeEnum<out T>, T : Any> TypedValuesDataModel<*>.multiType(
    index: UInt,
    name: String? = null,
    required: Boolean,
    final: Boolean = false,
    typeEnum: MultiTypeEnumDefinition<E>,
    typeIsFinal: Boolean = true,
    default: TypedValue<E, T>? = null,
    alternativeNames: Set<String>? = null,
) = multiType(
    index, name, alternativeNames, final, typeEnum, typeIsFinal, default
).requiredIf(required)

@Deprecated(REQUIRED_HINT, ReplaceWith("number(index, type, name, alternativeNames, final, sensitive, unique, minValue, maxValue, default, reversedStorage).requiredIf(required)", "maryk.refs.dsl.number"))
fun <T : Comparable<T>> TypedValuesDataModel<*>.number(
    index: UInt,
    type: NumberDescriptor<T>,
    name: String? = null,
    required: Boolean,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    minValue: T? = null,
    maxValue: T? = null,
    default: T? = null,
    reversedStorage: Boolean? = null,
    alternativeNames: Set<String>? = null,
) = number(
    index, type, name, alternativeNames, final, sensitive, unique, minValue, maxValue,
    default, reversedStorage
).requiredIf(required)

@Deprecated(REQUIRED_HINT, ReplaceWith("reference(index, name, alternativeNames, final, sensitive, unique, minValue, maxValue, default, dataModel).requiredIf(required)", "maryk.refs.dsl.reference"))
fun <DM : IsRootDataModel> TypedValuesDataModel<*>.reference(
    index: UInt,
    name: String? = null,
    required: Boolean,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    minValue: Key<DM>? = null,
    maxValue: Key<DM>? = null,
    default: Key<DM>? = null,
    dataModel: () -> DM,
    alternativeNames: Set<String>? = null,
) = reference(
    index, name, alternativeNames, final, sensitive, unique, minValue, maxValue, default,
    dataModel
).requiredIf(required)

@Deprecated(REQUIRED_HINT, ReplaceWith("set(index, name, alternativeNames, final, minSize, maxSize, valueDefinition, default).requiredIf(required)", "maryk.refs.dsl.set"))
fun <T : Any, CX : IsPropertyContext> TypedValuesDataModel<*>.set(
    index: UInt,
    name: String? = null,
    required: Boolean,
    final: Boolean = false,
    minSize: UInt? = null,
    maxSize: UInt? = null,
    valueDefinition: IsValueDefinition<T, CX>,
    default: Set<T>? = null,
    alternativeNames: Set<String>? = null,
) = set(
    index, name, alternativeNames, final, minSize, maxSize, valueDefinition,
    default
).requiredIf(required)

@Deprecated(REQUIRED_HINT, ReplaceWith("string(index, name, alternativeNames, final, sensitive, unique, minValue, maxValue, default, minSize, maxSize, regEx).requiredIf(required)", "maryk.refs.dsl.string"))
fun TypedValuesDataModel<*>.string(
    index: UInt,
    name: String? = null,
    required: Boolean,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    minValue: String? = null,
    maxValue: String? = null,
    default: String? = null,
    minSize: UInt? = null,
    maxSize: UInt? = null,
    regEx: String? = null,
    alternativeNames: Set<String>? = null,
) = string(
    index, name, alternativeNames, final, sensitive, unique, minValue, maxValue, default,
    minSize, maxSize, regEx
).requiredIf(required)

@Deprecated(REQUIRED_HINT, ReplaceWith("time(index, name, alternativeNames, final, sensitive, unique, minValue, maxValue, default, precision).requiredIf(required)", "maryk.refs.dsl.time"))
fun TypedValuesDataModel<*>.time(
    index: UInt,
    name: String? = null,
    required: Boolean,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    minValue: LocalTime? = null,
    maxValue: LocalTime? = null,
    default: LocalTime? = null,
    precision: TimePrecision = TimePrecision.SECONDS,
    alternativeNames: Set<String>? = null,
) = time(
    index, name, alternativeNames, final, sensitive, unique, minValue, maxValue, default,
    precision
).requiredIf(required)

@Deprecated(REQUIRED_HINT, ReplaceWith("valueObject(index, dataModel, name, alternativeNames, final, sensitive, unique, minValue, maxValue, default).requiredIf(required)", "maryk.refs.dsl.valueObject"))
fun <DO : ValueDataObject, DM : IsValueDataModel<DO, DM>> TypedValuesDataModel<*>.valueObject(
    index: UInt,
    dataModel: DM,
    name: String? = null,
    required: Boolean,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    minValue: DO? = null,
    maxValue: DO? = null,
    default: DO? = null,
    alternativeNames: Set<String>? = null,
) = valueObject(
    index, dataModel, name, alternativeNames, final, sensitive, unique, minValue,
    maxValue, default
).requiredIf(required)
