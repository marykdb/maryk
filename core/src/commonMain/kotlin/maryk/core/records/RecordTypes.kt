package maryk.core.records

import maryk.core.properties.definitions.EnumDefinition
import maryk.core.properties.definitions.IsUsableInMultiType
import maryk.core.properties.definitions.MultiTypeDefinition
import maryk.core.properties.enum.IndexedEnumDefinition
import maryk.core.properties.enum.IndexedEnumImpl
import maryk.core.properties.enum.MultiTypeEnum
import maryk.core.properties.enum.MultiTypeEnumDefinition

/** Stable storage indices are explicit and independent of declaration order. */
class RecordOption internal constructor(index: UInt, override val name: String) : IndexedEnumImpl<RecordOption>(index)

fun indexedOptions(name: String, options: Map<UInt, String>): EnumDefinition<RecordOption> {
    require(options.isNotEmpty()) { "Enum $name needs at least one option" }
    val cases = options.map { (index, label) -> RecordOption(index, label) }.sortedBy { it.index }
    val definition = IndexedEnumDefinition(name, { cases })
    definition.check()
    return EnumDefinition(enum = definition)
}

class VariantDefinition(val index: UInt, val name: String, val payload: IsUsableInMultiType<out Any, *>)

fun variantType(
    name: String,
    variants: List<VariantDefinition>,
    required: Boolean = true,
    typeIsFinal: Boolean = true
): MultiTypeDefinition<MultiTypeEnum<Any>, Any> {
    require(variants.isNotEmpty())
    val cases = variants.sortedBy { it.index }.map { MultiTypeEnum(it.index, it.name, it.payload) }
    val types = MultiTypeEnumDefinition(name, { cases })
    types.check()
    return MultiTypeDefinition(required = required, typeEnum = types, typeIsFinal = typeIsFinal)
}
