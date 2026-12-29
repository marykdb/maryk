package maryk.core.records

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import maryk.core.models.DataModel
import maryk.core.models.MappedModel
import maryk.core.models.ModelBindings
import maryk.core.models.MappedCodec
import maryk.core.models.definitions.DataModelDefinition
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.HasDefaultValueDefinition
import maryk.core.properties.definitions.IsTransportablePropertyDefinitionType
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.TimeDefinition
import maryk.core.properties.definitions.boolean
import maryk.core.properties.definitions.date
import maryk.core.properties.definitions.embed
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.map
import maryk.core.properties.definitions.mapOfPropertyDefWrappers
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.string
import maryk.core.properties.definitions.validateValueWithRef
import maryk.core.properties.exceptions.InvalidValueException
import maryk.core.properties.exceptions.ValidationException
import maryk.core.properties.exceptions.createValidationUmbrellaException
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.types.TimePrecision
import maryk.core.properties.types.numeric.Float64
import maryk.core.properties.types.numeric.SInt32
import maryk.core.values.MutableValueItems
import maryk.core.values.Values

/** M is the application type, carried through model, field and value access. */
typealias RecordValues<M> = Values<FieldLayout<M>>

data class RecordIssue(val path: String, val code: String)

class InvalidRecord(val issues: List<RecordIssue>) : IllegalArgumentException(issues.joinToString())

sealed class Field<M : Any, T : Any>(
    val index: UInt,
    val name: String,
    val required: Boolean
) {
    class Text<M : Any>(
        index: UInt, name: String, required: Boolean = true, val max: Int = Int.MAX_VALUE,
        choices: Set<String>? = null, val pattern: String? = null, val min: Int? = null
    ) :
        Field<M, String>(index, name, required) {
        val choices = choices?.toSet()
        internal val expression = pattern?.let { Regex(it) }
        init { require(max >= 0 && (min == null || min in 0..max) && choices?.isEmpty() != true) }
    }

    class Number<M : Any>(index: UInt, name: String, required: Boolean = true, val min: Double? = null, val max: Double? = null) :
        Field<M, Double>(index, name, required) {
        init {
            require(min?.isFinite() != false && max?.isFinite() != false)
            require(min == null || max == null || min <= max)
        }
    }

    class Flag<M : Any>(index: UInt, name: String, required: Boolean) : Field<M, Boolean>(index, name, required)
    class Count<M : Any>(index: UInt, name: String, required: Boolean, val min: Int? = null, val max: Int? = null) :
        Field<M, Int>(index, name, required) {
        init { require(min == null || max == null || min <= max) }
    }

    class Date<M : Any>(index: UInt, name: String, required: Boolean) : Field<M, LocalDate>(index, name, required)

    sealed class Items<M : Any, E : Any>(index: UInt, name: String, required: Boolean, val max: Int) :
        Field<M, List<E>>(index, name, required) {
        init { require(max >= 0) }
    }

    class Labels<M : Any>(index: UInt, name: String, required: Boolean, max: Int, choices: Set<String>? = null) :
        Items<M, String>(index, name, required, max) {
        val choices = choices?.toSet()
    }

    class Counts<M : Any>(index: UInt, name: String, required: Boolean, max: Int) :
        Items<M, Int>(index, name, required, max)

    class Times<M : Any>(index: UInt, name: String, required: Boolean, max: Int) :
        Items<M, LocalTime>(index, name, required, max)

    class Dictionary<M : Any>(index: UInt, name: String, required: Boolean, val max: Int, keys: Set<String>? = null) :
        Field<M, Map<String, String>>(index, name, required) {
        val keys = keys?.toSet()
        init { require(max >= 0) }
    }

    class Embedded<M : Any, C : Any>(index: UInt, name: String, val child: FieldLayout<C>, required: Boolean = true) :
        Field<M, RecordValues<C>>(index, name, required)

    /** Retains the exact type and storage settings of any transportable Maryk definition. */
    open class Native<M : Any, T : Any>(
        index: UInt, name: String, val definition: IsTransportablePropertyDefinitionType<T>,
        val alternativeNames: Set<String>? = null, val sensitive: Boolean = false
    ) : Field<M, T>(index, name, definition.required) {
        val requiredDefault get() = if (required) (definition as? HasDefaultValueDefinition<*>)?.default else null
    }
}

/** Concrete mapped model for an ordered set of numbered fields. */
class FieldLayout<M : Any>(
    metadata: DataModelDefinition,
    definitions: Collection<Field<M, *>>,
    omittedDefaults: Set<String> = emptySet(),
    codec: MappedCodec<FieldLayout<M>, M>? = null
) : DataModel<FieldLayout<M>>({ metadata }), MappedModel<FieldLayout<M>, M> {
    override val bindings = ModelBindings(this, null, codec)
    constructor(name: String, vararg definitions: Field<M, *>) :
        this(DataModelDefinition(name = name), definitions.asList())

    val omittedDefaults = omittedDefaults.toSet()
    val fields = definitions.sortedBy { it.index }
    private val byIndex = fields.associateBy { it.index }

    init {
        val name = metadata.name
        require(name.isNotBlank())
        require(fields.size == byIndex.size) { "Duplicate field in $name" }
        for (f in fields) {
            require(metadata.reservedIndices?.contains(f.index) != true) { "Reserved index ${f.index} in $name" }
            require(metadata.reservedNames?.contains(f.name) != true) { "Reserved name ${f.name} in $name" }
            require(f.index > 0u && f.name.isNotBlank())
            require(this[f.name] == null) { "Duplicate field ${f.name} in $name" }
            when (f) {
                is Field.Native<M, *> -> {
                    val wrap = mapOfPropertyDefWrappers.getValue(f.definition.propertyDefinitionType)
                    addSingle(wrap(f.index, f.name, f.alternativeNames, f.sensitive, f.definition))
                    continue
                }
                is Field.Text -> string(f.index, required = f.required, minSize = f.min?.toUInt(), maxSize = f.max.toUInt(), regEx = f.pattern)
                is Field.Number -> number(f.index, Float64, required = f.required, minValue = f.min, maxValue = f.max)
                is Field.Count -> number(f.index, SInt32, required = f.required, minValue = f.min, maxValue = f.max)
                is Field.Date -> date(f.index, required = f.required)
                is Field.Flag -> boolean(f.index, required = f.required)
                is Field.Labels -> list(f.index, required = f.required, maxSize = f.max.toUInt(), valueDefinition = StringDefinition())
                is Field.Counts -> list(f.index, required = f.required, maxSize = f.max.toUInt(), valueDefinition = NumberDefinition(type = SInt32))
                is Field.Times -> list(f.index, required = f.required, maxSize = f.max.toUInt(),
                    valueDefinition = TimeDefinition(precision = TimePrecision.NANOS))
                is Field.Dictionary -> map(f.index, required = f.required, maxSize = f.max.toUInt(),
                    keyDefinition = StringDefinition(), valueDefinition = StringDefinition())
                is Field.Embedded<M, *> -> embed(f.index, { f.child }, required = f.required)
            }.bind(f.name)
        }
        require(this.omittedDefaults.all { field(it) != null })
    }

    fun field(name: String) = this[name]?.index?.let(::field)
    fun field(index: UInt) = byIndex[index]

    internal fun checkOwner(field: Field<M, *>) {
        require(byIndex[field.index] === field) { "Foreign field ${field.name} in ${Meta.name}" }
    }

    /** Build a complete record. The inherited create DSL also allows partial native values. */
    fun record(block: RecordBuilder<M>.() -> Unit): RecordValues<M> =
        RecordBuilder(this).apply(block).finish()

    // Enum names and finite doubles keep their original string and Float64 storage definitions.
    // Enforce the stricter application contract on the ordinary native validation path too.
    override fun validate(
        values: RecordValues<M>,
        refGetter: () -> IsPropertyReference<RecordValues<M>, IsPropertyDefinition<RecordValues<M>>, *>?,
        failOnUnknownProperties: Boolean,
        failOnMissingRequiredValues: Boolean
    ) {
        super.validate(values, refGetter, failOnUnknownProperties, failOnMissingRequiredValues)
        validateExtras(values, refGetter)
    }

    /** Check data read from a store or native serializer before passing it to application code. */
    fun checked(values: RecordValues<M>): RecordValues<M> = checked(values, mutableListOf())

    internal fun checked(values: RecordValues<M>, issues: MutableList<RecordIssue>): RecordValues<M> {
        require(values.dataModel === this) { "Foreign record for ${Meta.name}" }
        inspect(values, "", issues)
        if (issues.isNotEmpty()) throw InvalidRecord(issues)
        return values
    }

    internal fun validateExtras(values: Values<*>, refGetter: () -> AnyPropertyReference?) {
        createValidationUmbrellaException(refGetter) { report ->
            for ((index, value) in values) {
                val field = byIndex[index] ?: continue
                val code = field.extraConstraint(value) ?: continue
                report(InvalidValueException(this[index]?.ref(refGetter()), code))
            }
        }
    }

    private fun Field<M, *>.extraConstraint(value: Any): String? = when {
        this is Field.Text && choices != null && value is String && value !in choices -> "choice"
        this is Field.Labels && choices != null && value is List<*> && value.any { it !in choices } -> "choice"
        this is Field.Dictionary && keys != null && value is Map<*, *> && value.keys.any { it !in keys } -> "choice"
        this is Field.Number && value is Double && !value.isFinite() -> "finite"
        this is Field.Embedded<M, *> && value is Values<*> && value.dataModel !== child -> "wrongModel"
        else -> null
    }

    private fun inspect(values: Values<*>, prefix: String, issues: MutableList<RecordIssue>) {
        for (item in values) {
            if (item.index !in byIndex) issues += RecordIssue(prefix + item.index, "unknown")
        }
        for (field in fields) {
            val value = values.original(field.index) ?: (field as? Field.Native<*, *>)?.requiredDefault
            if (value == null) {
                if (field.required && issues.none {
                    it.path == prefix + field.name || it.path.startsWith(prefix + field.name + ".")
                }) issues += RecordIssue(prefix + field.name, "required")
                continue
            }
            val code = field.extraConstraint(value) ?: when {
                field is Field.Native<M, *> -> try {
                    field.definition.validateValueWithRef(newValue = value)
                    null
                } catch (error: ValidationException) {
                    error.validationExceptionType.name
                }
                field is Field.Text -> when {
                    value !is String -> "type"
                    field.min != null && value.length < field.min -> "minSize"
                    value.length > field.max -> "maxSize"
                    field.expression?.matches(value) == false -> "pattern"
                    else -> null
                }
                field is Field.Items<M, *> -> when {
                    value !is List<*> -> "type"
                    value.size > field.max -> "maxSize"
                    field is Field.Labels && value.any { it !is String } -> "type"
                    field is Field.Counts && value.any { it !is Int } -> "type"
                    field is Field.Times && value.any { it !is LocalTime } -> "type"
                    else -> null
                }
                field is Field.Dictionary -> when {
                    value !is Map<*, *> || value.any { it.key !is String || it.value !is String } -> "type"
                    value.size > field.max -> "maxSize"
                    else -> null
                }
                field is Field.Number -> when {
                    value !is Double -> "type"
                    field.min != null && value < field.min -> "min"
                    field.max != null && value > field.max -> "max"
                    else -> null
                }
                field is Field.Date && value !is LocalDate -> "type"
                field is Field.Count -> when {
                    value !is Int -> "type"
                    field.min != null && value < field.min -> "min"
                    field.max != null && value > field.max -> "max"
                    else -> null
                }
                field is Field.Flag && value !is Boolean -> "type"
                field is Field.Embedded<M, *> -> {
                    if (value !is Values<*>) "type"
                    else {
                        field.child.inspect(value, prefix + field.name + ".", issues)
                        null
                    }
                }
                else -> null
            }
            if (code != null) issues += RecordIssue(prefix + field.name, code)
        }
    }
}

class RecordBuilder<M : Any> internal constructor(private val model: FieldLayout<M>) {
    private var buffer: MutableValueItems? = MutableValueItems()
    private val issues = mutableListOf<RecordIssue>()

    /** A decoder may report malformed fields together with constraint violations. */
    fun issue(path: String, code: String) {
        checkNotNull(buffer)
        issues += RecordIssue(path, code)
    }

    operator fun <T : Any> set(field: Field<M, T>, value: T?) {
        val items = checkNotNull(buffer) { "Record already built" }
        model.checkOwner(field)
        when (value) {
            null -> items.remove(field.index)
            is List<*> -> items[field.index] = value.toList()
            is Map<*, *> -> items[field.index] = value.toMap()
            is Set<*> -> items[field.index] = value.toSet()
            else -> items[field.index] = value
        }
    }

    internal fun finish(): RecordValues<M> {
        val items = checkNotNull(buffer)
        buffer = null
        return model.checked(Values(model, items), issues)
    }
}

@Suppress("UNCHECKED_CAST")
operator fun <M : Any, T : Any> RecordValues<M>.get(field: Field<M, T>): T? {
    dataModel.checkOwner(field)
    return original(field.index) as T?
}

fun <M : Any> RecordValues<M>.select(vararg fields: Field<M, *>): Projection<M> =
    Projection(fields.associateWith { this[it] })

/** Only selected entries are retained. A projection cannot be passed to a full-record writer. */
class Projection<M : Any> internal constructor(private val items: Map<Field<M, *>, Any?>) {
    @Suppress("UNCHECKED_CAST")
    operator fun <T : Any> get(field: Field<M, T>): T? {
        require(field in items) { "Field ${field.name} was not loaded" }
        return items[field] as T?
    }
}
