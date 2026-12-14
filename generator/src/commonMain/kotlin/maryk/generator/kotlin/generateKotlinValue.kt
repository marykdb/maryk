package maryk.generator.kotlin

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.number
import maryk.core.exceptions.TypeException
import maryk.core.models.IsDataModel
import maryk.core.models.IsValueDataModel
import maryk.core.models.IsValuesDataModel
import maryk.core.models.definitions.ValueDataModelDefinition
import maryk.core.properties.definitions.EmbeddedValuesDefinition
import maryk.core.properties.definitions.EnumDefinition
import maryk.core.properties.definitions.IsCollectionDefinition
import maryk.core.properties.definitions.IsMapDefinition
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.IsTransportablePropertyDefinitionType
import maryk.core.properties.definitions.MultiTypeDefinition
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.definitions.ValueObjectDefinition
import maryk.core.properties.definitions.contextual.ContextualModelReferenceDefinition
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.properties.definitions.contextual.IsDataModelReference
import maryk.core.properties.definitions.wrapper.AnyDefinitionWrapper
import maryk.core.properties.enum.IndexedEnum
import maryk.core.properties.enum.IsIndexedEnumDefinition
import maryk.core.properties.enum.MultiTypeEnum
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Decimal
import maryk.core.properties.types.GeoPoint
import maryk.core.properties.types.Key
import maryk.core.properties.types.TimePrecision
import maryk.core.properties.types.TypedValue
import maryk.core.properties.types.numeric.Float32
import maryk.core.properties.types.numeric.Float64
import maryk.core.properties.types.numeric.NumberDescriptor
import maryk.core.properties.types.numeric.NumberType
import maryk.core.properties.types.numeric.SInt64
import maryk.core.properties.types.numeric.UInt8
import maryk.core.properties.types.numeric.UInt16
import maryk.core.properties.types.numeric.UInt32
import maryk.core.properties.types.numeric.UInt64
import maryk.core.values.ValuesImpl

@Suppress("UNCHECKED_CAST")
internal fun generateKotlinValue(
    definition: IsPropertyDefinition<out Any>,
    value: Any,
    addImport: (String) -> Unit,
    addGenerics: Boolean = false
): String = when (value) {
    is String -> value.kotlinStringLiteral()
    is TimePrecision -> {
        addImport("maryk.core.properties.types.TimePrecision")
        "TimePrecision.${value.name}"
    }
    is NumberType -> {
        value.name
    }
    is IndexedEnum -> {
        val enum = (definition as EnumDefinition<*>).enum
        val owner = enum.name.kotlinIdentifier()
        if (enum.cases().any { it.index == value.index && it.name == value.name }) {
            "$owner.${value.name.kotlinIdentifier()}"
        } else {
            // Bounds and open-enum defaults can name a value outside the declared cases.
            val unknown = "Unknown${enum.name}".kotlinIdentifier()
            "$owner.$unknown(${value.index}u, ${value.name.kotlinStringLiteral()})"
        }
    }
    is UByte -> {
        "${value.toInt()}.toUByte()"
    }
    is UShort -> {
        "${value.toInt()}.toUShort()"
    }
    is UInt -> {
        "${value.toLong()}u"
    }
    is ULong -> {
        "${value}uL"
    }
    is Long -> if (value == Long.MIN_VALUE) "Long.MIN_VALUE" else value.toString()
    is Float -> value.kotlinLiteral()
    is Double -> value.kotlinLiteral()
    is LocalTime -> {
        addImport("kotlinx.datetime.LocalTime")
        when {
            value.nanosecond != 0 -> "LocalTime(${value.hour}, ${value.minute}, ${value.second}, ${value.nanosecond})"
            value.second != 0 -> "LocalTime(${value.hour}, ${value.minute}, ${value.second})"
            else -> "LocalTime(${value.hour}, ${value.minute})"
        }
    }
    is LocalDateTime -> {
        addImport("kotlinx.datetime.LocalDateTime")
        when {
            value.nanosecond != 0 -> "LocalDateTime(${value.year}, ${value.month.number}, ${value.day}, ${value.hour}, ${value.minute}, ${value.second}, ${value.nanosecond})"
            value.second != 0 -> "LocalDateTime(${value.year}, ${value.month.number}, ${value.day}, ${value.hour}, ${value.minute}, ${value.second})"
            else -> "LocalDateTime(${value.year}, ${value.month.number}, ${value.day}, ${value.hour}, ${value.minute})"
        }
    }
    is LocalDate -> {
        addImport("kotlinx.datetime.LocalDate")
        "LocalDate(${value.year}, ${value.month.number}, ${value.day})"
    }
    is IsIndexedEnumDefinition<*> -> value.name.kotlinIdentifier()
    is ValueDataModelDefinition -> value.name.kotlinIdentifier()
    is Key<*> -> {
        addImport("maryk.core.properties.types.Key")
        """Key("$value")"""
    }
    is Bytes -> {
        addImport("maryk.core.properties.types.Bytes")
        """Bytes("$value")"""
    }
    is Decimal -> {
        addImport("maryk.core.properties.types.Decimal")
        """Decimal.parse("$value")"""
    }
    is IsTransportablePropertyDefinitionType<*> -> {
        val kotlinDescriptor = value.getKotlinDescriptor()

        addImport("maryk.core.properties.definitions.${kotlinDescriptor.className}")
        for (import in kotlinDescriptor.getImports(value)) {
            addImport(import)
        }

        kotlinDescriptor.definitionToKotlin(value, addImport).trimStart()
    }
    is Set<*> -> {
        val setValues = value as Set<Any>
        val valueDefinition = (definition as IsCollectionDefinition<*, *, *, *>).valueDefinition
        val kotlinStringValues = mutableSetOf<String>()

        for (v in setValues) {
            kotlinStringValues.add(
                generateKotlinDefinitionValue(valueDefinition, v, addImport)
            )
        }

        "setOf(${kotlinStringValues.joinToString(", ")})"
    }
    is List<*> -> {
        val listValues = value as List<Any>
        val valueDefinition = (definition as IsCollectionDefinition<*, *, *, *>).valueDefinition
        val kotlinStringValues = mutableListOf<String>()

        for (v in listValues) {
            kotlinStringValues.add(
                generateKotlinDefinitionValue(valueDefinition, v, addImport)
            )
        }

        "listOf(${kotlinStringValues.joinToString(", ")})"
    }
    is Map<*, *> -> {
        val mapValues = value as Map<Any, Any>
        val kotlinStringValues = mutableListOf<String>()
        val mapDefinition = definition as IsMapDefinition<Any, Any, *>

        for (v in mapValues) {
            kotlinStringValues.add(
                "${generateKotlinDefinitionValue(mapDefinition.keyDefinition, v.key, addImport)} to ${generateKotlinDefinitionValue(
                    mapDefinition.valueDefinition,
                    v.value,
                    addImport
                )}"
            )
        }

        // Add types for enum since they are difficult sealed classes
        val type = if (addGenerics && (mapDefinition.keyDefinition is EnumDefinition<*> || mapDefinition.valueDefinition is EnumDefinition<*>)) {
            val keyType = (mapDefinition.keyDefinition as IsTransportablePropertyDefinitionType<*>).let {
                it.getKotlinDescriptor().kotlinTypeName(it)
            }
            val valueType = (mapDefinition.valueDefinition as IsTransportablePropertyDefinitionType<*>).let {
                it.getKotlinDescriptor().kotlinTypeName(it)
            }
            "<$keyType, $valueType>"
        } else ""

        "mapOf$type(${kotlinStringValues.joinToString(", ")})"
    }
    is TypedValue<*, *> -> {
        addImport("maryk.core.properties.types.invoke")

        val multiTypeDefinition = definition as MultiTypeDefinition<MultiTypeEnum<*>, *>
        val valueDefinition = (value.type as MultiTypeEnum<Any>).definition

        val valueAsString = generateKotlinDefinitionValue(valueDefinition as IsPropertyDefinition<Any>, value.value, addImport)
        "${multiTypeDefinition.typeEnum.name.kotlinIdentifier()}.${value.type.name.kotlinIdentifier()}($valueAsString)"
    }
    is NumberDescriptor<*> -> {
        value.type.name
    }
    is GeoPoint -> {
        addImport("maryk.core.properties.types.GeoPoint")
        "GeoPoint(${value.latitude}, ${value.longitude})"
    }
    else -> {
        when (definition) {
            is ContextualModelReferenceDefinition<*, *, *> -> {
                when (val model =
                    (value as? IsValueDataModel<*, *>) ?:
                    (value as? IsDataModelReference<*>)?.get?.invoke() ?:
                    (value as? () -> Any)?.invoke()?.let {
                        // Fix for JS comparison issue
                        if (it is IsDataModelReference<*>)  {
                            it.get.invoke()
                        } else it
                    } ?:
                    (value as? () -> DataModelReference<IsDataModel>)?.invoke()?.get?.invoke()
                ) {
                    is IsValuesDataModel ->
                        """{ ${model.Meta.name.kotlinIdentifier()} }"""
                    is IsValueDataModel<*, *> ->
                        model.Meta.name.kotlinIdentifier()
                    else ->
                        throw TypeException("NamedDataModel $model has to be a function which returns a DataModelReference or IsValuesDataModel or IsValueDataModel")
                }
            }
            is EmbeddedValuesDefinition<*> ->
                definition.dataModel.generateKotlinValue(value as ValuesImpl, addImport)
            is ValueObjectDefinition<*, *> -> definition.dataModel.let {
                return it.generateKotlinValue(value, addImport)
            }
            else -> "$value"
        }
    }
}

internal fun generateKotlinNumberValue(definition: NumberDefinition<*>, value: Any): String = when (definition.type) {
    Float32 -> (value as Float).kotlinLiteral()
    Float64 -> (value as Double).kotlinLiteral()
    SInt64 -> if (value == Long.MIN_VALUE) "Long.MIN_VALUE" else "${value}L"
    UInt8 -> "${value}.toUByte()"
    UInt16 -> "${value}.toUShort()"
    UInt32 -> "${value}u"
    UInt64 -> "${value}uL"
    else -> value.toString()
}

private fun Float.kotlinLiteral() = when {
    isNaN() -> toRawBits().let { bits ->
        if (bits == Float.NaN.toRawBits()) "Float.NaN" else "Float.fromBits($bits)"
    }
    this == Float.POSITIVE_INFINITY -> "Float.POSITIVE_INFINITY"
    this == Float.NEGATIVE_INFINITY -> "Float.NEGATIVE_INFINITY"
    else -> "${this}f"
}

private fun Double.kotlinLiteral() = when {
    isNaN() -> toRawBits().let { bits ->
        if (bits == Double.NaN.toRawBits()) "Double.NaN" else "Double.fromBits(${bits}L)"
    }
    this == Double.POSITIVE_INFINITY -> "Double.POSITIVE_INFINITY"
    this == Double.NEGATIVE_INFINITY -> "Double.NEGATIVE_INFINITY"
    else -> toString()
}

private fun generateKotlinDefinitionValue(
    definition: IsPropertyDefinition<out Any>,
    value: Any,
    addImport: (String) -> Unit
) = (definition as? NumberDefinition<*>)?.let { numberDefinition ->
    generateKotlinNumberValue(numberDefinition, value)
} ?: generateKotlinValue(definition, value, addImport)

private fun IsValueDataModel<*, *>.generateKotlinValue(value: Any, addImport: (String) -> Unit): String {
    val values = mutableListOf<String>()

    for (property in this) {
        @Suppress("UNCHECKED_CAST")
        val wrapper = property as AnyDefinitionWrapper
        property.getter(value)?.let {
            val kotlinValue = generateKotlinDefinitionValue(wrapper.definition, it, addImport)
            values.add("${property.name.kotlinIdentifier()} = $kotlinValue")
        }
    }

    return if (values.isEmpty()) {
        "${this.Meta.name.kotlinIdentifier()}()"
    } else {
        "${this.Meta.name.kotlinIdentifier()}(\n${values.joinToString(",\n").prependIndent()}\n)"
    }
}

private fun IsValuesDataModel.generateKotlinValue(value: ValuesImpl, addImport: (String) -> Unit): String {
    val values = mutableListOf<String>()

    for (property in this) {
        value.original(property.index)?.let {
            values.add("${property.name.kotlinIdentifier()} with ${generateKotlinDefinitionValue(property.definition, it, addImport)}")
        }
    }

    // The source may intentionally omit optional fields that have defaults of their own.
    val create = "${Meta.name.kotlinIdentifier()}.create(setDefaults = false)"
    return if (values.isEmpty()) "$create {}" else "$create {\n${values.joinToString("\n").prependIndent()}\n}"
}
