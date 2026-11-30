package maryk.core.properties.definitions

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone.Companion.UTC
import kotlinx.datetime.atTime
import kotlinx.datetime.toInstant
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
import maryk.core.models.migration.writesReleasedTransportForFingerprint
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.contextual.ContextualValueDefinition
import maryk.core.properties.definitions.wrapper.DefinitionWrapperDelegateLoader
import maryk.core.properties.definitions.wrapper.FixedBytesDefinitionWrapper
import maryk.core.properties.definitions.wrapper.ObjectDefinitionWrapperDelegateLoader
import maryk.core.properties.definitions.wrapper.contextual
import maryk.core.properties.exceptions.OutOfRangeException
import maryk.core.properties.types.TimePrecision
import maryk.core.properties.types.byteSize
import maryk.core.properties.types.fromByteReader
import maryk.core.properties.types.localDateTimeFromEpochSeconds
import maryk.core.properties.types.quantizedNanosecond
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.types.writeBytes
import maryk.core.protobuf.BoundedProtoBufReader
import maryk.core.protobuf.WireType.VAR_INT
import maryk.core.protobuf.WireType.LENGTH_DELIMITED
import maryk.core.protobuf.ProtoBuf
import maryk.core.query.RequestContext
import maryk.core.protobuf.WriteCacheReader
import maryk.core.protobuf.WriteCacheWriter
import maryk.core.query.ContainsDefinitionsContext
import maryk.core.values.ObjectValues
import maryk.json.IsJsonLikeReader
import maryk.json.IsJsonLikeWriter
import maryk.yaml.YamlWriter
import maryk.lib.exceptions.ParseException
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Definition for DateTime properties
 */
data class DateTimeDefinition(
    override val required: Boolean = true,
    override val final: Boolean = false,
    override val unique: Boolean = false,
    override val precision: TimePrecision = TimePrecision.SECONDS,
    override val minValue: LocalDateTime? = null,
    override val maxValue: LocalDateTime? = null,
    override val default: LocalDateTime? = null
) :
    IsTimeDefinition<LocalDateTime>,
    IsTransportablePropertyDefinitionType<LocalDateTime>,
    HasDefaultValueDefinition<LocalDateTime> {
    override val propertyDefinitionType = PropertyDefinitionType.DateTime
    override val wireType = if (precision == TimePrecision.NANOS) LENGTH_DELIMITED else VAR_INT
    override val byteSize = DateTimeDefinition.byteSize(precision)

    init {
        require(minValue == minValue?.atPrecision(precision)) { "DateTime minimum must be representable at $precision precision" }
        require(maxValue == maxValue?.atPrecision(precision)) { "DateTime maximum must be representable at $precision precision" }
        if (precision == TimePrecision.MILLIS) {
            require(minValue?.isInEpochMillisecondRange() != false) { "DateTime minimum exceeds the signed 64-bit epoch-millisecond range" }
            require(maxValue?.isInEpochMillisecondRange() != false) { "DateTime maximum exceeds the signed 64-bit epoch-millisecond range" }
            require(default?.atPrecision(precision)?.isInEpochMillisecondRange() != false) {
                "DateTime default exceeds the signed 64-bit epoch-millisecond range"
            }
        }
    }

    override fun validateWithRef(
        previousValue: LocalDateTime?,
        newValue: LocalDateTime?,
        refGetter: () -> IsPropertyReference<LocalDateTime, IsPropertyDefinition<LocalDateTime>, *>?,
    ) {
        val value = newValue?.atPrecision(precision)
        super<IsTimeDefinition>.validateWithRef(previousValue?.atPrecision(precision), value, refGetter)
        if (precision == TimePrecision.MILLIS && value != null && !value.isInEpochMillisecondRange()) {
            throw OutOfRangeException(
                refGetter(), value.toString(),
                Instant.fromEpochMilliseconds(Long.MIN_VALUE).toLocalDateTime(UTC).toString(),
                Instant.fromEpochMilliseconds(Long.MAX_VALUE).toLocalDateTime(UTC).toString(),
            )
        }
    }

    override fun readStorageBytes(length: Int, reader: () -> Byte): LocalDateTime {
        if (length != byteSize) {
            throw ParseException("Invalid storage byte length for DateTime: $length != $byteSize")
        }
        return LocalDateTime.fromByteReader(length, reader)
    }

    override fun writeStorageBytes(value: LocalDateTime, writer: (byte: Byte) -> Unit) =
        value.atPrecision(precision).writeBytes(precision, writer)

    override fun readTransportBytes(
        length: Int,
        reader: () -> Byte,
        context: IsPropertyContext?,
        earlierValue: LocalDateTime?
    ): LocalDateTime =
        when (this.precision) {
            TimePrecision.SECONDS -> localDateTimeFromEpochSeconds(initLongByVar(reader))
            TimePrecision.MILLIS -> Instant.fromEpochMilliseconds(initLongByVar(reader)).toLocalDateTime(UTC)
            TimePrecision.NANOS -> if (length == -1) {
                // A known scalar legacy field used a VAR_INT tag followed by two varints.
                val seconds = initLongByVar(reader)
                val nanos = initIntByVar(reader)
                requireValidNanos(nanos)
                localDateTimeFromEpochSeconds(seconds, nanos)
            } else {
                readNanosMessage(length, reader, (context as? RequestContext)?.rejectUnknownProtoBufFields == true)
            }
        }

    override fun calculateTransportByteLength(value: LocalDateTime): Int {
        val utcValue = value.atPrecision(precision).toInstant(UTC)
        return when (this.precision) {
            TimePrecision.SECONDS -> utcValue.epochSeconds.calculateVarByteLength()
            TimePrecision.MILLIS -> utcValue.toTransportMilliseconds().calculateVarByteLength()
            TimePrecision.NANOS -> 2 + utcValue.epochSeconds.calculateVarByteLength() + utcValue.nanosecondsOfSecond.calculateVarByteLength()
        }
    }

    override fun calculateTransportByteLength(value: LocalDateTime, cacher: WriteCacheWriter, context: IsPropertyContext?): Int =
        calculateTransportByteLength(value) -
            if (precision == TimePrecision.NANOS && context.writesReleasedTransportForFingerprint()) 2 else 0

    override fun writeTransportBytes(
        value: LocalDateTime,
        cacheGetter: WriteCacheReader,
        writer: (byte: Byte) -> Unit,
        context: IsPropertyContext?
    ) {
        val utcValue = value.atPrecision(precision).toInstant(UTC)
        when (this.precision) {
            TimePrecision.SECONDS -> utcValue.epochSeconds.writeVarBytes(writer)
            TimePrecision.MILLIS -> utcValue.toTransportMilliseconds().writeVarBytes(writer)
            TimePrecision.NANOS -> {
                if (!context.writesReleasedTransportForFingerprint()) ProtoBuf.writeKey(1u, VAR_INT, writer)
                utcValue.epochSeconds.writeVarBytes(writer)
                if (!context.writesReleasedTransportForFingerprint()) ProtoBuf.writeKey(2u, VAR_INT, writer)
                utcValue.nanosecondsOfSecond.writeVarBytes(writer)
            }
        }
    }

    override fun asString(value: LocalDateTime) = value.atPrecision(precision).toString()

    override fun fromString(string: String) = try {
        LocalDateTime.parse(string).atPrecision(precision)
    } catch (e: IllegalArgumentException) {
        throw ParseException(string, e)
    }

    override fun fromNativeType(value: Any) = (value as? LocalDateTime)?.atPrecision(precision)

    override fun writeJsonValue(value: LocalDateTime, writer: IsJsonLikeWriter, context: IsPropertyContext?) {
        val stringValue = this.asString(value, context)
        if (writer is YamlWriter) {
            writer.writeValue(stringValue)
        } else {
            writer.writeString(stringValue)
        }
    }

    object Model : ContextualDataModel<DateTimeDefinition, Model, ContainsDefinitionsContext, DateTimeDefinitionContext>(
        contextTransformer = { DateTimeDefinitionContext() },
    ) {
        override val Serializer = object : ObjectDataModelSerializer<DateTimeDefinition, Model, ContainsDefinitionsContext, DateTimeDefinitionContext>(this) {
            override fun readJson(reader: IsJsonLikeReader, context: DateTimeDefinitionContext?): ObjectValues<DateTimeDefinition, Model> {
                val actualContext = context ?: DateTimeDefinitionContext()
                val wasReadingJson = actualContext.readingJson
                actualContext.readingJson = true
                return try {
                    super.readJson(reader, actualContext)
                } finally {
                    actualContext.readingJson = wasReadingJson
                }
            }
        }

        val required by boolean(1u, DateTimeDefinition::required, default = true)
        val final by boolean(2u, DateTimeDefinition::final, default = false)
        val unique by boolean(3u, DateTimeDefinition::unique, default = false)
        val precision by enum(4u,
            DateTimeDefinition::precision,
            enum = TimePrecision,
            default = TimePrecision.SECONDS,
            capturer = { context: TimePrecisionContext, timePrecision ->
                context.precision = timePrecision
            }
        )
        val minValue by contextual(
            index = 5u,
            getter = DateTimeDefinition::minValue,
            definition = ContextualValueDefinition(
                contextualResolver = { context: DateTimeDefinitionContext? ->
                    context?.dateTimeDefinition ?: throw ContextNotFoundException()
                }
            )
        )
        val maxValue by contextual(
            index = 6u,
            getter = DateTimeDefinition::maxValue,
            definition = ContextualValueDefinition(
                contextualResolver = { context: DateTimeDefinitionContext? ->
                    context?.dateTimeDefinition ?: throw ContextNotFoundException()
                }
            )
        )
        val default by contextual(
            index = 7u,
            getter = DateTimeDefinition::default,
            definition = ContextualValueDefinition(
                contextualResolver = { context: DateTimeDefinitionContext? ->
                    context?.dateTimeDefinition ?: throw ContextNotFoundException()
                }
            )
        )

        override fun invoke(values: ObjectValues<DateTimeDefinition, Model>): DateTimeDefinition {
            val resolvedPrecision: TimePrecision = values(precision.index)
            return DateTimeDefinition(
                required = values(required.index),
                final = values(final.index),
                unique = values(unique.index),
                precision = resolvedPrecision,
                minValue = values<LocalDateTime?>(minValue.index),
                maxValue = values<LocalDateTime?>(maxValue.index),
                default = values<LocalDateTime?>(default.index)?.atPrecision(resolvedPrecision)
            )
        }
    }

    companion object {
        val MIN = DateDefinition.MIN.atTime(0, 0)
        val MAX_IN_SECONDS = DateDefinition.MAX.atTime(23, 59, 59)
        val MAX_IN_MILLIS = DateDefinition.MAX.atTime(23, 59, 59, 999000000)
        val MAX_IN_NANOS = DateDefinition.MAX.atTime(23, 59, 59, 999_999_999)

        fun nowUTC() = Clock.System.now().toLocalDateTime(UTC)
    }
}

private fun requireValidNanos(nanos: Int) {
    if (nanos !in 0..999_999_999) throw ParseException("DateTime nanoseconds must be between 0 and 999999999")
}

private fun readNanosMessage(length: Int, reader: () -> Byte, rejectUnknownFields: Boolean): LocalDateTime {
    val frame = BoundedProtoBufReader.create(reader, length, "NANOS DateTime exceeds its declared length")
    val boundedReader = frame.read
    var seconds = 0L
    var nanos = 0
    var secondsSeen = false
    var nanosSeen = false
    while (frame.remaining > 0) {
        val key = ProtoBuf.readKey(boundedReader)
        when (key.tag) {
            1u, 2u -> {
                if (key.wireType != VAR_INT) throw ParseException("Invalid NANOS DateTime field wire type")
                if (key.tag == 1u) {
                    if (rejectUnknownFields && secondsSeen) throw ParseException("Duplicate NANOS DateTime seconds")
                    seconds = initLongByVar(boundedReader)
                    secondsSeen = true
                } else {
                    if (rejectUnknownFields && nanosSeen) throw ParseException("Duplicate NANOS DateTime fraction")
                    nanos = initIntByVar(boundedReader)
                    nanosSeen = true
                }
            }
            else -> {
                if (rejectUnknownFields) throw ParseException("Unknown NANOS DateTime field ${key.tag} cannot be decoded without data loss")
                ProtoBuf.skipField(key, boundedReader)
            }
        }
    }
    requireValidNanos(nanos)
    return localDateTimeFromEpochSeconds(seconds, nanos)
}

/** The MILLIS wire value is signed 64-bit. toEpochMilliseconds saturates beyond that range. */
private fun Instant.toTransportMilliseconds(): Long {
    val millis = toEpochMilliseconds()
    if (!isExactEpochMillisecond(millis)) {
        throw ParseException("DateTime exceeds the signed 64-bit epoch-millisecond range")
    }
    return millis
}

private fun Instant.isExactEpochMillisecond(millis: Long): Boolean =
    (millis != Long.MIN_VALUE && millis != Long.MAX_VALUE) || Instant.fromEpochMilliseconds(millis) == this

private fun LocalDateTime.isInEpochMillisecondRange(): Boolean = when (year) {
    // The UTC years containing the signed 64-bit epoch-millisecond endpoints.
    -292_275_055, 292_278_994 -> toInstant(UTC).let { it.isExactEpochMillisecond(it.toEpochMilliseconds()) }
    in -292_275_054..292_278_993 -> true
    else -> false
}

internal fun LocalDateTime.atPrecision(precision: TimePrecision): LocalDateTime {
    val nanos = precision.quantizedNanosecond(nanosecond)
    return if (nanos == nanosecond) this else LocalDateTime(date, LocalTime(hour, minute, second, nanos))
}

class DateTimeDefinitionContext : TimePrecisionContext() {
    val dateTimeDefinition get() = DateTimeDefinition(
        // Text fields can precede precision. Normalize after the complete definition has been read.
        precision = if (readingJson) TimePrecision.NANOS else precision ?: throw ContextNotFoundException()
    )
}

fun IsValuesDataModel.dateTime(
    index: UInt,
    name: String? = null,
    required: Boolean = true,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    precision: TimePrecision = TimePrecision.SECONDS,
    minValue: LocalDateTime? = null,
    maxValue: LocalDateTime? = null,
    default: LocalDateTime? = null,
    alternativeNames: Set<String>? = null,
) = DefinitionWrapperDelegateLoader(this) { propName ->
    FixedBytesDefinitionWrapper<LocalDateTime, LocalDateTime, IsPropertyContext, DateTimeDefinition, Any>(
        index,
        name ?: propName,
        DateTimeDefinition(required, final, unique, precision, minValue, maxValue, default),
        alternativeNames,
        sensitive,
    )
}

fun <TO: Any, DO: Any> IsObjectDataModel<DO>.dateTime(
    index: UInt,
    getter: (DO) -> TO?,
    name: String? = null,
    required: Boolean = true,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    precision: TimePrecision = TimePrecision.SECONDS,
    minValue: LocalDateTime? = null,
    maxValue: LocalDateTime? = null,
    default: LocalDateTime? = null,
    alternativeNames: Set<String>? = null,
): ObjectDefinitionWrapperDelegateLoader<FixedBytesDefinitionWrapper<LocalDateTime, TO, IsPropertyContext, DateTimeDefinition, DO>, DO, IsPropertyContext> =
    dateTime(index, getter, name, required, final, sensitive,  unique, precision, minValue, maxValue, default, alternativeNames, toSerializable = null)

fun <TO: Any, DO: Any, CX: IsPropertyContext> IsObjectDataModel<DO>.dateTime(
    index: UInt,
    getter: (DO) -> TO?,
    name: String? = null,
    required: Boolean = true,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    precision: TimePrecision = TimePrecision.SECONDS,
    minValue: LocalDateTime? = null,
    maxValue: LocalDateTime? = null,
    default: LocalDateTime? = null,
    alternativeNames: Set<String>? = null,
    toSerializable: ((TO?, CX?) -> LocalDateTime?)? = null,
    fromSerializable: ((LocalDateTime?) -> TO?)? = null,
    shouldSerialize: ((Any) -> Boolean)? = null,
    capturer: ((CX, LocalDateTime) -> Unit)? = null,
) = ObjectDefinitionWrapperDelegateLoader(this) { propName ->
    FixedBytesDefinitionWrapper(
        index,
        name ?: propName,
        DateTimeDefinition(required, final, unique, precision, minValue, maxValue, default),
        alternativeNames,
        sensitive,
        getter = getter,
        capturer = capturer,
        toSerializable = toSerializable,
        fromSerializable = fromSerializable,
        shouldSerialize = shouldSerialize
    )
}
