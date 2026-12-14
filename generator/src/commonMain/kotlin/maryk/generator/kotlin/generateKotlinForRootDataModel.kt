package maryk.generator.kotlin

import maryk.core.exceptions.TypeException
import maryk.core.models.IsRootDataModel
import maryk.core.models.IsStorableDataModel
import maryk.core.properties.definitions.IsEmbeddedDefinition
import maryk.core.properties.definitions.IsMultiTypeDefinition
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.properties.definitions.index.LegacyNormalize
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.definitions.index.AnyOf
import maryk.core.properties.definitions.index.GeoHash
import maryk.core.properties.definitions.index.Normalize
import maryk.core.properties.definitions.index.ReferenceToMax
import maryk.core.properties.definitions.index.Reversed
import maryk.core.properties.definitions.index.Split
import maryk.core.properties.definitions.index.UUIDv4Key
import maryk.core.properties.definitions.index.UUIDv7Key
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.IsPropertyReferenceForValues
import maryk.core.properties.references.MapAnyKeyReference
import maryk.core.properties.references.SetAnyValueReference
import maryk.core.properties.references.SimpleTypedValueReference
import maryk.core.properties.references.TypeReference
import maryk.core.properties.references.ValueWithFixedBytesPropertyReference
import maryk.core.properties.references.ValueWithFlexBytesPropertyReference
import maryk.core.properties.types.Version

fun IsRootDataModel.generateKotlin(
    packageName: String,
    generationContext: GenerationContext? = null,
    writer: (String) -> Unit
) {
    validateKotlinGeneratedModelNames(Meta.name, setOf("RootDataModel"))
    val importsToAdd = mutableSetOf(
        "maryk.core.models.RootDataModel",
    )
    val addImport: (String) -> Unit = importsToAdd::add

    // Add key definitions if they are not the default UUIDv4 key
    val versionAsKotlin = if (Meta.version != Version(1)) {
        (val major, val minor, val patch) = Meta.version
        val patchValue = if (patch == UShort.MIN_VALUE) "" else ", $patch"

        addImport("maryk.core.properties.types.Version")

        "version = Version($major, $minor$patchValue)"
    } else null

    val keyDefAsKotlin = if (Meta.keyDefinition != UUIDv4Key) {
        val keyDefs = Meta.keyDefinition.generateKotlin(packageName, Meta.name, addImport)

        "keyDefinition = {\n            ${Meta.name.kotlinIdentifier()}.run {\n${keyDefs.prependIndent("                ")}\n            }\n        }"
    } else null

    // Add indexes if they are not null
    val indexesAsKotlin = Meta.indexes?.let { indexables ->
        val output = mutableListOf<String>()
        for (it in indexables) {
            output += it.generateKotlin(packageName, Meta.name, addImport)
        }
        val indexes = "listOf(\n${output.joinToString(",\n").prependIndent()}\n)"
        "indexes = {\n            ${Meta.name.kotlinIdentifier()}.run {\n${indexes.prependIndent("                ")}\n            }\n        }"
    }

    val reservedIndices = Meta.reservedIndices.let { indexes ->
        if (indexes.isNullOrEmpty()) null
        else "reservedIndices = listOf(${indexes.toKotlinUIntList()})"
    }
    val reservedNames = Meta.reservedNames.let { names ->
        if (names.isNullOrEmpty()) null
        else "reservedNames = listOf(${names.joinToString(", ") { it.kotlinStringLiteral() }})"
    }
    val minimumKeyScanByteRange = Meta.minimumKeyScanByteRange?.let {
        "minimumKeyScanByteRange = ${it}u"
    }

    val enumKotlinDefinitions = mutableSetOf<String>()
    val propertiesKotlin = generateKotlin(addImport, generationContext, enumKotlinDefinitions::add)

    val constructorParameters = arrayOf(
        versionAsKotlin,
        keyDefAsKotlin,
        indexesAsKotlin,
        reservedIndices,
        reservedNames,
        minimumKeyScanByteRange,
    )
        .filterNotNull()
        .joinToString(",\n        ")
        .let { if (it.isBlank()) "" else "\n        $it\n    " }

    val code = """
    object ${Meta.name.kotlinIdentifier()} : RootDataModel<${Meta.name.kotlinIdentifier()}>($constructorParameters) {
        ${propertiesKotlin.generateDefinitionsForProperties(addImport).trimStart()}
    }
    """.trimIndent()

    writeKotlinFile(packageName, importsToAdd, enumKotlinDefinitions, code, writer)
}

/**
 * Generate the kotlin for key definitions and adds imports with [addImport]
 */
private fun IsIndexable.generateKotlin(
    packageName: String,
    name: String,
    addImport: (String) -> Unit
): String = when (this) {
    is UUIDv4Key -> {
        addImport("maryk.core.properties.definitions.index.UUIDv4Key")
        "UUIDv4Key"
    }
    is UUIDv7Key -> {
        addImport("maryk.core.properties.definitions.index.UUIDv7Key")
        "UUIDv7Key"
    }
    is TypeReference<*, *, *> -> {
        val typeId = this
        val parentReference = (typeId.parentReference as IsPropertyReferenceForValues<*, *, *, *>)
        parentReference.generateRef(refFunction = "typeRef")
    }
    is Reversed<*> -> {
        addImport("maryk.core.properties.definitions.index.Reversed")
        "Reversed(${this.reference.generateRef()})"
    }
    is ReferenceToMax<*> -> {
        addImport("maryk.core.properties.definitions.index.ReferenceToMax")
        "ReferenceToMax(${this.reference.generateRef()})"
    }
    is ValueWithFixedBytesPropertyReference<*, *, *, *> -> {
        generateRef()
    }
    is ValueWithFlexBytesPropertyReference<*, *, *, *> -> {
        generateRef()
    }
    is SimpleTypedValueReference<*, *, *> -> {
        generateKotlin(name)
    }
    is SetAnyValueReference<*, *> -> parentReference.generateIndexRef(name, ".any()")
    is MapAnyKeyReference<*, *, *> -> parentReference.generateIndexRef(name, ".anyKey()")
    is Multiple -> {
        addImport("maryk.core.properties.definitions.index.Multiple")
        val output = mutableListOf<String>()

        for (it in this.references) {
            output += it.generateKotlin(packageName, name, addImport)
        }

        "Multiple(\n${output.joinToString(",\n").prependIndent()}\n)"
    }
    is Normalize -> {
        addImport("maryk.core.properties.definitions.index.Normalize")
        "Normalize(${this.reference.generateKotlin(packageName, name, addImport)})"
    }
    is LegacyNormalize -> {
        addImport("maryk.core.properties.definitions.index.LegacyNormalize")
        "LegacyNormalize(${this.reference.generateKotlin(packageName, name, addImport)})"
    }
    is Split -> {
        addImport("maryk.core.properties.definitions.index.Split")
        addImport("maryk.core.properties.definitions.index.SplitOn")
        "Split(${this.reference.generateKotlin(packageName, name, addImport)}, SplitOn.${this.on.name.kotlinIdentifier()})"
    }
    is AnyOf -> {
        addImport("maryk.core.properties.definitions.index.AnyOf")
        val values = this.references.joinToString(",\n") {
            it.generateKotlin(packageName, name, addImport)
        }
        val namedArgument = this.name?.let { "${it.kotlinStringLiteral()},\n" }.orEmpty()
        "AnyOf(\n${(namedArgument + values).prependIndent()}\n)"
    }
    is GeoHash -> {
        addImport("maryk.core.properties.definitions.index.GeoHash")
        "GeoHash(${this.reference.generateKotlin(packageName, name, addImport)}, ${this.precisionBits}u)"
    }
    else -> throw TypeException("Unknown IsIndexable type: $this")
}

/** Generate reference variable for an indexable. [refFunction] can be overridden for other reference types. */
private fun IsPropertyReferenceForValues<*, *, *, *>.generateRef(
    refFunction: String = "ref"
): String {
    val parentReference = this.parentReference as? IsPropertyReferenceForValues<*, *, *, *>
    val parent = parentReference?.generateRef().orEmpty()
    val propertyOwner = (parentReference?.propertyDefinition as? IsEmbeddedDefinition<*>)
        ?.dataModel
        ?.let { it as IsStorableDataModel<*> }
        ?.Meta
        ?.name
    val property = if (propertyOwner == null) {
        this.name.kotlinIdentifier()
    } else {
        "${propertyOwner.kotlinIdentifier()}.${this.name.kotlinIdentifier()}"
    }
    return "$property.$refFunction($parent)"
}

private fun SimpleTypedValueReference<*, *, *>.generateKotlin(
    modelName: String,
): String {
    val parentRef = this.parentReference as? IsPropertyReferenceForValues<*, *, *, *>
        ?: throw TypeException("SimpleTypedValueReference is missing a parent reference: $this")
    val multiTypeDefinition = parentRef.propertyDefinition as? IsMultiTypeDefinition<*, *, *>
        ?: throw TypeException("SimpleTypedValueReference parent is not a multi type definition: $parentRef")

    val typeEnumName = multiTypeDefinition.typeEnum.name.kotlinIdentifier()
    val typeName = this.type.name.kotlinIdentifier()
    return parentRef.generateIndexRef(modelName, " simpleAtType $typeEnumName.$typeName")
}

private fun AnyPropertyReference?.generateIndexRef(modelName: String, selector: String): String {
    var property = this as? IsPropertyReferenceForValues<*, *, *, *>
        ?: throw TypeException("Missing property for index selector $selector on $this")
    var expression = property.name.kotlinIdentifier() + selector
    while (property.parentReference != null) {
        property = property.parentReference as? IsPropertyReferenceForValues<*, *, *, *>
            ?: throw TypeException("Unsupported parent of indexed property $property")
        expression = "${property.name.kotlinIdentifier()} { $expression }"
    }
    return "${modelName.kotlinIdentifier()}.ref { $expression }"
}
