package maryk.core.properties.definitions

import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import maryk.core.exceptions.ContextNotFoundException
import maryk.core.extensions.bytes.calculateVarByteLength
import maryk.core.extensions.bytes.initIntByVar
import maryk.core.extensions.bytes.initLongByVar
import maryk.core.extensions.bytes.writeVarBytes
import maryk.core.models.ContextualDataModel
import maryk.core.models.IsObjectDataModel
import maryk.core.models.IsValuesDataModel
import maryk.core.models.serializers.ObjectDataModelSerializer
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.contextual.ContextualValueDefinition
import maryk.core.properties.definitions.wrapper.DefinitionWrapperDelegateLoader
import maryk.core.properties.definitions.wrapper.FixedBytesDefinitionWrapper
import maryk.core.properties.definitions.wrapper.ObjectDefinitionWrapperDelegateLoader
import maryk.core.properties.definitions.wrapper.contextual
import maryk.core.properties.types.TimePrecision
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.types.byteSize
import maryk.core.properties.types.fromByteReader
import maryk.core.properties.types.timeFromUnitsOfDay
import maryk.core.properties.types.writeBytes
import maryk.core.properties.types.quantizedNanosecond
import maryk.core.protobuf.WireType.VAR_INT
import maryk.core.protobuf.WriteCacheReader
import maryk.core.query.ContainsDefinitionsContext
import maryk.core.values.ObjectValues
import maryk.json.IsJsonLikeReader
import maryk.lib.exceptions.ParseException
import kotlin.time.Clock

/** Definition for Time properties */
data class TimeDefinition(
    override val required: Boolean = true,
    override val final: Boolean = false,
    override val unique: Boolean = false,
    override val minValue: LocalTime? = null,
    override val maxValue: LocalTime? = null,
    override val default: LocalTime? = null,
    override val precision: TimePrecision = TimePrecision.SECONDS
) :
    IsTimeDefinition<LocalTime>,
    IsTransportablePropertyDefinitionType<LocalTime>,
    HasDefaultValueDefinition<LocalTime> {
    override val propertyDefinitionType = PropertyDefinitionType.Time
    override val wireType = VAR_INT
    override val byteSize = TimeDefinition.byteSize(precision)

    init {
        require(minValue == minValue?.atPrecision(precision)) { "Time minimum must be representable at $precision precision" }
        require(maxValue == maxValue?.atPrecision(precision)) { "Time maximum must be representable at $precision precision" }
    }

    override fun validateWithRef(
        previousValue: LocalTime?,
        newValue: LocalTime?,
        refGetter: () -> IsPropertyReference<LocalTime, IsPropertyDefinition<LocalTime>, *>?,
    ) {
        super<IsTimeDefinition>.validateWithRef(previousValue?.atPrecision(precision), newValue?.atPrecision(precision), refGetter)
    }

    override fun readStorageBytes(length: Int, reader: () -> Byte): LocalTime {
        if (length != byteSize) {
            throw ParseException("Invalid storage byte length for Time: $length != $byteSize")
        }
        return LocalTime.fromByteReader(length, reader)
    }

    override fun writeStorageBytes(value: LocalTime, writer: (byte: Byte) -> Unit) =
        value.atPrecision(precision).writeBytes(precision, writer)

    override fun readTransportBytes(
        length: Int,
        reader: () -> Byte,
        context: IsPropertyContext?,
        earlierValue: LocalTime?
    ): LocalTime {
        val units = when (precision) {
            TimePrecision.SECONDS, TimePrecision.MILLIS -> initIntByVar(reader).toLong()
            TimePrecision.NANOS -> initLongByVar(reader)
        }
        return precision.timeFromUnitsOfDay(units)
    }

    override fun calculateTransportByteLength(value: LocalTime) = when (this.precision) {
        TimePrecision.SECONDS -> value.atPrecision(precision).toSecondOfDay().calculateVarByteLength()
        TimePrecision.MILLIS -> value.atPrecision(precision).toMillisecondOfDay().calculateVarByteLength()
        TimePrecision.NANOS -> value.atPrecision(precision).toNanosecondOfDay().calculateVarByteLength()
    }

    override fun writeTransportBytes(
        value: LocalTime,
        cacheGetter: WriteCacheReader,
        writer: (byte: Byte) -> Unit,
        context: IsPropertyContext?
    ) {
        val normalized = value.atPrecision(precision)
        when (this.precision) {
            TimePrecision.SECONDS -> normalized.toSecondOfDay().writeVarBytes(writer)
            TimePrecision.MILLIS -> normalized.toMillisecondOfDay().writeVarBytes(writer)
            TimePrecision.NANOS -> normalized.toNanosecondOfDay().writeVarBytes(writer)
        }
    }

    override fun asString(value: LocalTime) = value.atPrecision(precision).toString()

    override fun fromString(string: String) = try {
        LocalTime.parse(string).atPrecision(precision)
    } catch (e: IllegalArgumentException) {
        throw ParseException(e.message ?: "Issue with parsing time: $string")
    }

    override fun fromNativeType(value: Any) = when (value) {
        is Long -> value.takeIf { it in 0L..86399L }?.let { LocalTime.fromSecondOfDay(it.toInt()) }
        // JS represents Int and Double with the same runtime Number type.
        is Int -> value.takeIf { it in 0..86399 && it.toDouble() % 1.0 == 0.0 }?.let(LocalTime::fromSecondOfDay)
        is LocalTime -> value.atPrecision(precision)
        else -> null
    }

    object Model : ContextualDataModel<TimeDefinition, Model, ContainsDefinitionsContext, TimeDefinitionContext>(
        contextTransformer = { TimeDefinitionContext() },
    ) {
        override val Serializer = object : ObjectDataModelSerializer<TimeDefinition, Model, ContainsDefinitionsContext, TimeDefinitionContext>(this) {
            override fun readJson(reader: IsJsonLikeReader, context: TimeDefinitionContext?): ObjectValues<TimeDefinition, Model> {
                val actualContext = context ?: TimeDefinitionContext()
                val wasReadingJson = actualContext.readingJson
                actualContext.readingJson = true
                return try {
                    super.readJson(reader, actualContext)
                } finally {
                    actualContext.readingJson = wasReadingJson
                }
            }
        }

        val required by boolean(1u, TimeDefinition::required, default = true)
        val final by boolean(2u, TimeDefinition::final, default = false)
        val unique by boolean(3u, TimeDefinition::unique, default = false)
        val precision by enum(4u,
            TimeDefinition::precision,
            enum = TimePrecision,
            default = TimePrecision.SECONDS,
            capturer = { context: TimePrecisionContext, timePrecision ->
                context.precision = timePrecision
            }
        )
        val minValue by contextual(
            index = 5u,
            getter = TimeDefinition::minValue,
            definition = ContextualValueDefinition(
                contextualResolver = { context: TimeDefinitionContext? ->
                    context?.timeDefinition ?: throw ContextNotFoundException()
                }
            )
        )
        val maxValue by contextual(
            index = 6u,
            getter = TimeDefinition::maxValue,
            definition = ContextualValueDefinition(
                contextualResolver = { context: TimeDefinitionContext? ->
                    context?.timeDefinition ?: throw ContextNotFoundException()
                }
            )
        )
        val default by contextual(
            index = 7u,
            getter = TimeDefinition::default,
            definition = ContextualValueDefinition(
                contextualResolver = { context: TimeDefinitionContext? ->
                    context?.timeDefinition ?: throw ContextNotFoundException()
                }
            )
        )

        override fun invoke(values: ObjectValues<TimeDefinition, Model>): TimeDefinition {
            val resolvedPrecision: TimePrecision = values(precision.index)
            return TimeDefinition(
                required = values(required.index),
                final = values(final.index),
                unique = values(unique.index),
                precision = resolvedPrecision,
                minValue = values<LocalTime?>(minValue.index),
                maxValue = values<LocalTime?>(maxValue.index),
                default = values<LocalTime?>(default.index)?.atPrecision(resolvedPrecision)
            )
        }
    }

    companion object {
        val MIN = LocalTime(0, 0)
        val MAX_IN_SECONDS = LocalTime(23, 59, 59)
        val MAX_IN_MILLIS = LocalTime(23, 59, 59, 999_000_000)
        val MAX_IN_NANOS = LocalTime(23, 59, 59, 999_999_999)

        fun nowUTC() = Clock.System.now().toLocalDateTime(TimeZone.UTC).time
    }
}

internal fun LocalTime.atPrecision(precision: TimePrecision): LocalTime {
    val nanos = precision.quantizedNanosecond(nanosecond)
    return if (nanos == nanosecond) this else LocalTime(hour, minute, second, nanos)
}

class TimeDefinitionContext : TimePrecisionContext() {
    val timeDefinition get() = TimeDefinition(
        // Text fields can precede precision. Normalize after the complete definition has been read.
        precision = if (readingJson) TimePrecision.NANOS else precision ?: throw ContextNotFoundException()
    )
}

fun IsValuesDataModel.time(
    index: UInt,
    name: String? = null,
    required: Boolean = true,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    minValue: LocalTime? = null,
    maxValue: LocalTime? = null,
    default: LocalTime? = null,
    precision: TimePrecision = TimePrecision.SECONDS,
    alternativeNames: Set<String>? = null,
) = DefinitionWrapperDelegateLoader(this) { propName ->
    FixedBytesDefinitionWrapper<LocalTime, LocalTime, IsPropertyContext, TimeDefinition, Any>(
        index,
        name ?: propName,
        TimeDefinition(required, final, unique, minValue, maxValue, default, precision),
        alternativeNames,
        sensitive,
    )
}

fun <TO: Any, DO: Any> IsObjectDataModel<DO>.time(
    index: UInt,
    getter: (DO) -> TO?,
    name: String? = null,
    required: Boolean = true,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    minValue: LocalTime? = null,
    maxValue: LocalTime? = null,
    default: LocalTime? = null,
    precision: TimePrecision = TimePrecision.SECONDS,
    alternativeNames: Set<String>? = null,
): ObjectDefinitionWrapperDelegateLoader<FixedBytesDefinitionWrapper<LocalTime, TO, IsPropertyContext, TimeDefinition, DO>, DO, IsPropertyContext> =
    time(index, getter, name, required, final, sensitive,  unique, minValue, maxValue, default, precision, alternativeNames, toSerializable = null)

fun <TO: Any, DO: Any, CX: IsPropertyContext> IsObjectDataModel<DO>.time(
    index: UInt,
    getter: (DO) -> TO?,
    name: String? = null,
    required: Boolean = true,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    minValue: LocalTime? = null,
    maxValue: LocalTime? = null,
    default: LocalTime? = null,
    precision: TimePrecision = TimePrecision.SECONDS,
    alternativeNames: Set<String>? = null,
    toSerializable: ((TO?, CX?) -> LocalTime?)? = null,
    fromSerializable: ((LocalTime?) -> TO?)? = null,
    shouldSerialize: ((Any) -> Boolean)? = null,
    capturer: ((CX, LocalTime) -> Unit)? = null,
) = ObjectDefinitionWrapperDelegateLoader(this) { propName ->
    FixedBytesDefinitionWrapper(
        index,
        name ?: propName,
        TimeDefinition(required, final, unique, minValue, maxValue, default, precision),
        alternativeNames,
        sensitive,
        getter = getter,
        capturer = capturer,
        toSerializable = toSerializable,
        fromSerializable = fromSerializable,
        shouldSerialize = shouldSerialize
    )
}
