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
import maryk.core.properties.definitions.boolean as nativeBoolean
import maryk.core.properties.definitions.date as nativeDate
import maryk.core.properties.definitions.dateTime as nativeDateTime
import maryk.core.properties.definitions.decimal as nativeDecimal
import maryk.core.properties.definitions.embed as nativeEmbed
import maryk.core.properties.definitions.embedObject as nativeEmbedObject
import maryk.core.properties.definitions.enum as nativeEnum
import maryk.core.properties.definitions.fixedBytes as nativeFixedBytes
import maryk.core.properties.definitions.flexBytes as nativeFlexBytes
import maryk.core.properties.definitions.geoPoint as nativeGeoPoint
import maryk.core.properties.definitions.incrementingMap as nativeIncrementingMap
import maryk.core.properties.definitions.list as nativeList
import maryk.core.properties.definitions.map as nativeMap
import maryk.core.properties.definitions.multiType as nativeMultiType
import maryk.core.properties.definitions.number as nativeNumber
import maryk.core.properties.definitions.reference as nativeReference
import maryk.core.properties.definitions.set as nativeSet
import maryk.core.properties.definitions.string as nativeString
import maryk.core.properties.definitions.time as nativeTime
import maryk.core.properties.definitions.valueObject as nativeValueObject

// Leave the native required argument slot non-Boolean to avoid reinterpreting positional calls.

fun TypedValuesDataModel<*>.boolean(
    index: UInt,
    name: String? = null,
    alternativeNames: Set<String>? = null,
    final: Boolean = false,
    sensitive: Boolean = false,
    default: Boolean? = null,
) = FieldDeclaration { required ->
    nativeBoolean(index, name, required, final, sensitive, default, alternativeNames)
}

fun TypedValuesDataModel<*>.date(
    index: UInt,
    name: String? = null,
    alternativeNames: Set<String>? = null,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    minValue: LocalDate? = null,
    maxValue: LocalDate? = null,
    default: LocalDate? = null,
) = FieldDeclaration { required ->
    nativeDate(index, name, required, final, sensitive, unique, minValue, maxValue, default,
        alternativeNames)
}

fun TypedValuesDataModel<*>.dateTime(
    index: UInt,
    name: String? = null,
    alternativeNames: Set<String>? = null,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    precision: TimePrecision = TimePrecision.SECONDS,
    minValue: LocalDateTime? = null,
    maxValue: LocalDateTime? = null,
    default: LocalDateTime? = null,
) = FieldDeclaration { required ->
    nativeDateTime(index, name, required, final, sensitive, unique, precision, minValue, maxValue, default,
        alternativeNames)
}

fun TypedValuesDataModel<*>.decimal(
    index: UInt,
    scale: UInt,
    name: String? = null,
    alternativeNames: Set<String>? = null,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    minValue: Decimal? = null,
    maxValue: Decimal? = null,
    default: Decimal? = null,
    reversedStorage: Boolean? = null,
    byteSize: Int = 8,
) = FieldDeclaration { required ->
    nativeDecimal(index, scale, name, required, final, sensitive, unique, minValue, maxValue, default,
        reversedStorage, alternativeNames, byteSize)
}

fun <DM : IsValuesDataModel> TypedValuesDataModel<*>.embed(
    index: UInt,
    dataModel: () -> DM,
    name: String? = null,
    alternativeNames: Set<String>? = null,
    final: Boolean = false,
    default: Values<DM>? = null,
) = FieldDeclaration { required ->
    nativeEmbed(index, dataModel, name, required, final, default, alternativeNames)
}

fun <DO : Any, P : IsTypedObjectDataModel<DO, IsObjectDataModel<DO>, CXI, CX>, CXI : IsPropertyContext, CX : IsPropertyContext> TypedValuesDataModel<*>.embedObject(
    index: UInt,
    dataModel: () -> P,
    name: String? = null,
    alternativeNames: Set<String>? = null,
    final: Boolean = false,
    default: DO? = null,
) = FieldDeclaration { required ->
    nativeEmbedObject(index, dataModel, name, required, final, default, alternativeNames)
}

fun <E : IndexedEnumComparable<E>> TypedValuesDataModel<*>.enum(
    index: UInt,
    enum: IndexedEnumDefinition<E>,
    name: String? = null,
    alternativeNames: Set<String>? = null,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    minValue: E? = null,
    maxValue: E? = null,
    default: E? = null,
) = FieldDeclaration { required ->
    nativeEnum(index, enum, name, required, final, sensitive, unique, minValue, maxValue, default,
        alternativeNames)
}

fun TypedValuesDataModel<*>.fixedBytes(
    index: UInt,
    byteSize: Int,
    name: String? = null,
    alternativeNames: Set<String>? = null,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    minValue: Bytes? = null,
    maxValue: Bytes? = null,
    default: Bytes? = null,
) = FieldDeclaration { required ->
    nativeFixedBytes(index, byteSize, name, required, final, sensitive, unique, minValue, maxValue,
        default, alternativeNames)
}

fun TypedValuesDataModel<*>.flexBytes(
    index: UInt,
    alternativeNames: Set<String>? = null,
    name: String? = null,
    final: Boolean = false,
    unique: Boolean = false,
    minValue: Bytes? = null,
    maxValue: Bytes? = null,
    default: Bytes? = null,
    minSize: UInt? = null,
    maxSize: UInt? = null,
    sensitive: Boolean = false,
) = FieldDeclaration { required ->
    nativeFlexBytes(index, required, name, final, unique, minValue, maxValue, default, minSize, maxSize,
        alternativeNames, sensitive)
}

fun TypedValuesDataModel<*>.geoPoint(
    index: UInt,
    name: String? = null,
    alternativeNames: Set<String>? = null,
    final: Boolean = false,
    sensitive: Boolean = false,
    default: GeoPoint? = null,
) = FieldDeclaration { required ->
    nativeGeoPoint(index, name, required, final, sensitive, default, alternativeNames)
}

fun <K : Comparable<K>, V : Any, CX : IsPropertyContext> TypedValuesDataModel<*>.incrementingMap(
    index: UInt,
    name: String? = null,
    alternativeNames: Set<String>? = null,
    final: Boolean = false,
    minSize: UInt? = null,
    maxSize: UInt? = null,
    keyNumberDescriptor: NumberDescriptor<K>,
    valueDefinition: IsUsableInMapValue<V, CX>,
) = FieldDeclaration { required ->
    nativeIncrementingMap(index, name, required, final, minSize, maxSize, keyNumberDescriptor,
        valueDefinition, alternativeNames)
}

fun <T : Any, CX : IsPropertyContext> TypedValuesDataModel<*>.list(
    index: UInt,
    name: String? = null,
    alternativeNames: Set<String>? = null,
    final: Boolean = false,
    minSize: UInt? = null,
    maxSize: UInt? = null,
    valueDefinition: IsValueDefinition<T, CX>,
    default: List<T>? = null,
) = FieldDeclaration { required ->
    nativeList(index, name, required, final, minSize, maxSize, valueDefinition, default, alternativeNames)
}

fun <K : Any, V : Any, CX : IsPropertyContext> TypedValuesDataModel<*>.map(
    index: UInt,
    name: String? = null,
    alternativeNames: Set<String>? = null,
    final: Boolean = false,
    minSize: UInt? = null,
    maxSize: UInt? = null,
    keyDefinition: IsSimpleValueDefinition<K, CX>,
    valueDefinition: IsSubDefinition<V, CX>,
    default: Map<K, V>? = null,
) = FieldDeclaration { required ->
    nativeMap(index, name, required, final, minSize, maxSize, keyDefinition, valueDefinition, default,
        alternativeNames)
}

fun <E : MultiTypeEnum<out T>, T : Any> TypedValuesDataModel<*>.multiType(
    index: UInt,
    name: String? = null,
    alternativeNames: Set<String>? = null,
    final: Boolean = false,
    typeEnum: MultiTypeEnumDefinition<E>,
    typeIsFinal: Boolean = true,
    default: TypedValue<E, T>? = null,
) = FieldDeclaration { required ->
    nativeMultiType(index, name, required, final, typeEnum, typeIsFinal, default, alternativeNames)
}

fun <T : Comparable<T>> TypedValuesDataModel<*>.number(
    index: UInt,
    type: NumberDescriptor<T>,
    name: String? = null,
    alternativeNames: Set<String>? = null,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    minValue: T? = null,
    maxValue: T? = null,
    default: T? = null,
    reversedStorage: Boolean? = null,
) = FieldDeclaration { required ->
    nativeNumber(index, type, name, required, final, sensitive, unique, minValue, maxValue, default,
        reversedStorage, alternativeNames)
}

fun <DM : IsRootDataModel> TypedValuesDataModel<*>.reference(
    index: UInt,
    name: String? = null,
    alternativeNames: Set<String>? = null,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    minValue: Key<DM>? = null,
    maxValue: Key<DM>? = null,
    default: Key<DM>? = null,
    dataModel: () -> DM,
) = FieldDeclaration { required ->
    nativeReference(index, name, required, final, sensitive, unique, minValue, maxValue, default,
        dataModel, alternativeNames)
}

fun <T : Any, CX : IsPropertyContext> TypedValuesDataModel<*>.set(
    index: UInt,
    name: String? = null,
    alternativeNames: Set<String>? = null,
    final: Boolean = false,
    minSize: UInt? = null,
    maxSize: UInt? = null,
    valueDefinition: IsValueDefinition<T, CX>,
    default: Set<T>? = null,
) = FieldDeclaration { required ->
    nativeSet(index, name, required, final, minSize, maxSize, valueDefinition, default, alternativeNames)
}

fun TypedValuesDataModel<*>.string(
    index: UInt,
    name: String? = null,
    alternativeNames: Set<String>? = null,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    minValue: String? = null,
    maxValue: String? = null,
    default: String? = null,
    minSize: UInt? = null,
    maxSize: UInt? = null,
    regEx: String? = null,
) = FieldDeclaration { required ->
    nativeString(index, name, required, final, sensitive, unique, minValue, maxValue, default, minSize,
        maxSize, regEx, alternativeNames)
}

fun TypedValuesDataModel<*>.time(
    index: UInt,
    name: String? = null,
    alternativeNames: Set<String>? = null,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    minValue: LocalTime? = null,
    maxValue: LocalTime? = null,
    default: LocalTime? = null,
    precision: TimePrecision = TimePrecision.SECONDS,
) = FieldDeclaration { required ->
    nativeTime(index, name, required, final, sensitive, unique, minValue, maxValue, default, precision,
        alternativeNames)
}

fun <DO : ValueDataObject, DM : IsValueDataModel<DO, DM>> TypedValuesDataModel<*>.valueObject(
    index: UInt,
    dataModel: DM,
    name: String? = null,
    alternativeNames: Set<String>? = null,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    minValue: DO? = null,
    maxValue: DO? = null,
    default: DO? = null,
) = FieldDeclaration { required ->
    nativeValueObject(index, dataModel, name, required, final, sensitive, unique, minValue, maxValue,
        default, alternativeNames)
}
