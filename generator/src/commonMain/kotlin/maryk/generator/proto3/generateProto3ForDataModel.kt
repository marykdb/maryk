package maryk.generator.proto3

import maryk.core.exceptions.TypeException
import maryk.core.models.IsStorableDataModel
import maryk.core.models.definitions.IsValuesDataModelDefinition
import maryk.core.properties.definitions.BooleanDefinition
import maryk.core.properties.definitions.DateDefinition
import maryk.core.properties.definitions.DateTimeDefinition
import maryk.core.properties.definitions.DecimalDefinition
import maryk.core.properties.definitions.EmbeddedObjectDefinition
import maryk.core.properties.definitions.EmbeddedValuesDefinition
import maryk.core.properties.definitions.EnumDefinition
import maryk.core.properties.definitions.FixedBytesDefinition
import maryk.core.properties.definitions.FlexBytesDefinition
import maryk.core.properties.definitions.GeoPointDefinition
import maryk.core.properties.definitions.IsCollectionDefinition
import maryk.core.properties.definitions.IsMapDefinition
import maryk.core.properties.definitions.IsSerializablePropertyDefinition
import maryk.core.properties.definitions.IsSimpleValueDefinition
import maryk.core.properties.definitions.IsSubDefinition
import maryk.core.properties.definitions.ListDefinition
import maryk.core.properties.definitions.MultiTypeDefinition
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.definitions.ReferenceDefinition
import maryk.core.properties.definitions.SetDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.TimeDefinition
import maryk.core.properties.definitions.ValueObjectDefinition
import maryk.core.properties.types.TimePrecision.NANOS
import maryk.core.properties.types.numeric.NumberType.Float32Type
import maryk.core.properties.types.numeric.NumberType.Float64Type
import maryk.core.properties.types.numeric.NumberType.SInt16Type
import maryk.core.properties.types.numeric.NumberType.SInt32Type
import maryk.core.properties.types.numeric.NumberType.SInt64Type
import maryk.core.properties.types.numeric.NumberType.SInt8Type
import maryk.core.properties.types.numeric.NumberType.UInt16Type
import maryk.core.properties.types.numeric.NumberType.UInt32Type
import maryk.core.properties.types.numeric.NumberType.UInt64Type
import maryk.core.properties.types.numeric.NumberType.UInt8Type
import maryk.generator.kotlin.GenerationContext

internal const val proto3EmptyCollectionOffset = 32768u

fun <DM : IsStorableDataModel<*>> DM.generateProto3Schema(
    generationContext: GenerationContext,
    writer: (String) -> Unit
) {
    val modelName = Meta.name.requireProto3Identifier()
    val previousModelName = generationContext.containingProtoMessageName
    val schema = try {
        generationContext.containingProtoMessageName = modelName
        generateModelProto3Schema(modelName, generationContext)
    } finally {
        generationContext.containingProtoMessageName = previousModelName
    }
    writer(schema)
}

private fun IsStorableDataModel<*>.generateModelProto3Schema(
    modelName: String,
    generationContext: GenerationContext,
): String {
    val occupiedNames = validateProto3GeneratedNames(modelName, generationContext)
    val subMessages = linkedSetOf<String>()
    val messageAdder: (String) -> Unit = { subMessages.add(it) }

    val meta = Meta
    val reservations = buildString {
        if (meta is IsValuesDataModelDefinition) {
            meta.reservedIndices?.let { indexes ->
                append("reserved ${indexes.joinToString(", ")};\n      ")
            }
            meta.reservedNames?.let { names ->
                append("reserved ${names.joinToString { "\"${it.proto3StringLiteral()}\"" }};\n      ")
            }
        }
    }

    val properties = this.generateSchemaForProperties(generationContext, occupiedNames, messageAdder)

    val precedingMessages = if (subMessages.isNotEmpty()) {
        subMessages.joinToString("\n").plus("\n")
            .prependIndent().prependIndent("  ").trimStart().plus("  ")
    } else ""

    return """
    message $modelName {
      $reservations$precedingMessages${properties.prependIndent().prependIndent("  ").trimStart()}
    }
    """.trimIndent()

}

private fun IsStorableDataModel<*>.generateSchemaForProperties(
    generationContext: GenerationContext,
    occupiedNames: MutableSet<String>,
    messageAdder: (String) -> Unit
): String {
    return buildString {
        for (property in this@generateSchemaForProperties) {
            val name = property.name.requireProto3Identifier()
            val index = property.index.requireProto3FieldNumber()
            val type = property.definition.toProto3FieldType(name, generationContext, messageAdder)
            append(type).append(' ').append(name).append(" = ").append(index).append(";\n")
            if (property.definition.isProto3Collection()) {
                append(proto3EmptyCollectionField(proto3EmptyCollectionOffset + index, occupiedNames)).append('\n')
            }
        }
    }.trimEnd()
}

private fun IsSerializablePropertyDefinition<*, *>.toProtoBufType(
    name: String,
    generationContext: GenerationContext,
    messageAdder: (String) -> Unit
): String {
    return when (this) {
        is StringDefinition -> "string"
        is DecimalDefinition -> "string"
        is BooleanDefinition -> "bool"
        is FixedBytesDefinition,
        is FlexBytesDefinition,
        is ValueObjectDefinition<*, *>,
        is ReferenceDefinition<*> -> "bytes"
        is TimeDefinition -> if (precision == NANOS) "uint64" else "uint32"
        is DateDefinition -> "sint32"
        is DateTimeDefinition -> if (precision == NANOS) {
            val messageName = "${name.replaceFirstChar { it.uppercase() }}NanosDateTime".requireProto3Identifier()
            messageAdder("message $messageName {\n  int64 seconds = 1;\n  uint32 nanos = 2;\n}")
            messageName
        } else "int64"
        is GeoPointDefinition -> "fixed64"
        is NumberDefinition<*> -> when (this.type.type) {
            SInt8Type,
            SInt16Type,
            SInt32Type -> "sint32"
            SInt64Type -> "sint64"
            UInt8Type,
            UInt16Type,
            UInt32Type -> "uint64"
            UInt64Type -> "uint64"
            Float32Type -> "float"
            Float64Type -> "double"
        }
        is EnumDefinition<*> -> {
            val enumName = this.enum.name.requireProto3Identifier()
            if (!generationContext.hasMatchingProto3Enum(this.enum)) {
                val enumSchema = buildString {
                    this@toProtoBufType.enum.generateProto3Schema(::append)
                }

                messageAdder(enumSchema)
            }
            enumName
        }
        is SetDefinition<*, *> -> "repeated ${this.valueDefinition.toProtoBufType(
            name,
            generationContext,
            messageAdder
        )}"
        is ListDefinition<*, *> -> "repeated ${this.valueDefinition.toProtoBufType(
            name,
            generationContext,
            messageAdder
        )}"
        is IsMapDefinition<*, *, *> -> {
            if (requiresEmbeddedProto3MapEntry()) return createEmbeddedMapModel(
                name,
                keyDefinition,
                valueDefinition,
                generationContext,
                messageAdder
            )

            // Separate object
            "map<${this.keyDefinition.toProtoBufType(name, generationContext, messageAdder)}, ${this.valueDefinition.toProtoBufType(name, generationContext, messageAdder)}>"
        }
        is EmbeddedValuesDefinition<*> -> generationContext.proto3MessageName(this.dataModel.Meta.name)
        is EmbeddedObjectDefinition<*, *, *, *> -> generationContext.proto3MessageName((this.dataModel as IsStorableDataModel<*>).Meta.name)
        is MultiTypeDefinition<*, *> -> {
            val multiTypeName = "${name.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }}Type"

            val multiTypes = mutableListOf<String>()
            val occupiedNames = this.typeEnum.cases().mapTo(mutableSetOf()) { it.name.replaceFirstChar { c -> c.lowercase() } }
            val canBeAOneOf = this.typeEnum.cases().firstOrNull {
                it.definition is IsCollectionDefinition<*, *, *, *> || it.definition is IsMapDefinition<*, *, *>
            } == null

            for (typeCase in this.typeEnum.cases()) {
                val typeCaseName = typeCase.name.requireProto3Identifier()
                val typeCaseIndex = typeCase.index.requireProto3FieldNumber()
                val definition = typeCase.definition!!
                val type = if (canBeAOneOf) definition.toProtoBufType(typeCaseName, generationContext, messageAdder)
                else definition.toProto3FieldType(typeCaseName, generationContext, messageAdder)
                multiTypes += "$type ${typeCaseName.replaceFirstChar { it.lowercase() }} = $typeCaseIndex;"
                if (definition.isProto3Collection()) {
                    multiTypes += proto3EmptyCollectionField(65536u + typeCaseIndex, occupiedNames)
                }
            }

            val properties = multiTypes.joinToString(separator = "\n    ").prependIndent().prependIndent().prependIndent()

            if (canBeAOneOf) {
                messageAdder(
                """
                message $multiTypeName {
                  oneof ${name.requireProto3Identifier()} {
                    ${properties.prependIndent().trimStart()}
                  }
                }
                """.trimIndent()
                )
            } else {
                messageAdder(
                """
                // Only one of the properties can be set. Is not a `oneof` because of a repeated type or map
                message $multiTypeName {
                  ${properties.prependIndent("  ").trimStart()}
                }
                """.trimIndent()
                )
            }

            multiTypeName
        }
        else -> throw TypeException("Unknown type $this")
    }
}

private fun GenerationContext.proto3MessageName(name: String): String =
    name.requireProto3Identifier().let { if (qualifiedProtoMessageNames) ".$it" else it }

private fun IsSerializablePropertyDefinition<*, *>.toProto3FieldType(
    name: String,
    generationContext: GenerationContext,
    messageAdder: (String) -> Unit,
): String {
    val type = toProtoBufType(name, generationContext, messageAdder)
    // Proto3 implicit scalars omit defaults when re-encoded. Maryk distinguishes a
    // missing field from an explicit zero, false or empty scalar.
    return if (this is IsSimpleValueDefinition<*, *> && (this !is DateTimeDefinition || precision != NANOS)) {
        "optional $type"
    } else type
}

private fun createEmbeddedMapModel(
    name: String,
    keyDefinition: IsSimpleValueDefinition<*, *>,
    valueDefinition: IsSubDefinition<out Any, Nothing>,
    generationContext: GenerationContext,
    messageAdder: (String) -> Unit
): String {
    val keyType = keyDefinition.toProto3FieldType(name, generationContext, messageAdder)
    val valueType = valueDefinition.toProto3FieldType(valueDefinition.proto3MapValueName(name), generationContext, messageAdder)
    val entryObjectName = generationContext.proto3MapEntryName(name)
    messageAdder(buildString {
        appendLine("message $entryObjectName {")
        appendLine("  $keyType key = 1;")
        appendLine("  $valueType value = 2;")
        if (valueDefinition.isProto3Collection()) {
            appendLine("  ${proto3EmptyCollectionField(proto3EmptyCollectionOffset + 2u, mutableSetOf())}")
        }
        append('}')
    })
    return "repeated $entryObjectName"
}

internal fun IsSerializablePropertyDefinition<*, *>.isProto3Collection(): Boolean =
    this is IsCollectionDefinition<*, *, *, *> || this is IsMapDefinition<*, *, *>

private fun proto3EmptyCollectionField(index: UInt, occupiedNames: MutableSet<String>): String {
    var name = "maryk_empty_$index"
    while (!occupiedNames.add(name)) name += '_'
    return "optional bytes $name = $index;"
}
