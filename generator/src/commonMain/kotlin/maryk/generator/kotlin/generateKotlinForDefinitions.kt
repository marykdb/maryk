package maryk.generator.kotlin

import maryk.core.definitions.Definitions
import maryk.core.exceptions.TypeException
import maryk.core.models.DataModel
import maryk.core.models.IsRootDataModel
import maryk.core.models.IsValueDataModel
import maryk.core.properties.enum.IndexedEnumDefinition
import maryk.core.properties.enum.IsIndexedEnumDefinition
import maryk.core.properties.enum.MultiTypeEnumDefinition

fun Definitions.generateKotlin(
    packageName: String,
    writerConstructor: (String) -> ((String) -> Unit)
) = generateKotlin(packageName, outputName = { it }, writerConstructor = writerConstructor)

/** Generate sources using output names supplied by the caller, while preserving the Kotlin declaration names. */
fun Definitions.generateKotlin(
    packageName: String,
    outputName: (definitionName: String) -> String,
    writerConstructor: (outputName: String) -> ((String) -> Unit),
) {
    val definitionNames = definitions.map { it.Meta.name }
    definitionNames.groupBy { it }
        .entries
        .firstOrNull { it.value.size > 1 }
        ?.let { (name) ->
            throw IllegalArgumentException("Kotlin definitions generate duplicate output name $name")
        }
    val outputNames = definitionNames.associateWith(outputName)
    outputNames.values.groupBy { it.lowercase() }
        .values
        .firstOrNull { it.size > 1 }
        ?.let { names ->
            throw IllegalArgumentException(
                "Kotlin definitions output names ${names.distinct().joinToString()} collide after case normalization",
            )
        }

    fun writerFor(name: String) = writerConstructor(outputNames.getValue(name))

    val kotlinGenerationContext = GenerationContext(
        enums = definitions.filterIsInstance<IsIndexedEnumDefinition<*>>().toMutableList(),
    )

    for (obj in this.definitions) {
        when (obj) {
            is IndexedEnumDefinition<*> -> {
                val writer = writerFor(obj.name)
                obj.generateKotlin(packageName, writer)
                kotlinGenerationContext.enums.add(obj)
            }
            is MultiTypeEnumDefinition<*> -> {
                val writer = writerFor(obj.name)
                obj.generateKotlin(packageName, writer)
                kotlinGenerationContext.enums.add(obj)
            }
            is IsValueDataModel<*, *> -> {
                val writer = writerFor(obj.Meta.name)
                obj.generateKotlin(
                    packageName,
                    kotlinGenerationContext,
                    writer
                )
            }
            is IsRootDataModel -> {
                val writer = writerFor(obj.Meta.name)
                obj.generateKotlin(
                    packageName,
                    kotlinGenerationContext,
                    writer
                )
            }
            is DataModel<*> -> {
                val writer = writerFor(obj.Meta.name)
                obj.generateKotlin(packageName, kotlinGenerationContext, writer)
            }
            else -> throw TypeException("Unknown Maryk Primitive $obj")
        }
    }
}
