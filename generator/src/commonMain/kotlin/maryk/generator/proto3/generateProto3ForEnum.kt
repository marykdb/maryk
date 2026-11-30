package maryk.generator.proto3

import maryk.core.properties.enum.IsIndexedEnumDefinition
import maryk.generator.kotlin.GenerationContext

internal data class Proto3EnumSignature(val name: String, val cases: List<Pair<UInt, String>>)

internal fun IsIndexedEnumDefinition<*>.proto3Signature(): Proto3EnumSignature =
    Proto3EnumSignature(name, cases().map { it.index to it.name })

internal fun GenerationContext.hasMatchingProto3Enum(enum: IsIndexedEnumDefinition<*>): Boolean {
    val declarations = enums.filter { it.name == enum.name }
    if (declarations.isEmpty()) return false
    val expected = enum.proto3Signature()
    require(declarations.all { it.proto3Signature() == expected }) {
        "Conflicting Proto3 declarations for enum ${enum.name}"
    }
    return true
}

/** Generates ProtoBuf schema string for IndexedEnumDefinition */
fun IsIndexedEnumDefinition<*>.generateProto3Schema(writer: (String) -> Unit) {
    val enumName = this.name.requireProto3Identifier()
    val generatedUnknownName = "UNKNOWN_${enumName.uppercase()}"
    val values = mutableListOf<String>()
    for (value in this.cases()) {
        val valueName = value.name.requireProto3Identifier()
        require(valueName != generatedUnknownName) {
            "Proto3 enum $enumName case $valueName collides with generated zero value $generatedUnknownName"
        }
        require(value.index > 0u) {
            "Proto3 enum index must be greater than zero: ${value.index}"
        }
        require(value.index <= Int.MAX_VALUE.toUInt()) {
            "Proto3 enum index must fit in Int32: ${value.index}"
        }
        values.add("$valueName = ${value.index};")
    }

    val schema = """
    enum $enumName {
      $generatedUnknownName = 0;
      ${values.joinToString("\n").prependIndent().prependIndent("  ").trimStart()}
    }
    """.trimIndent()

    writer(schema)
}
