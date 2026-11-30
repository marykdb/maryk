package maryk.generator.proto3

import maryk.core.models.IsStorableDataModel
import maryk.core.properties.definitions.EmbeddedObjectDefinition
import maryk.core.properties.definitions.EmbeddedValuesDefinition
import maryk.core.properties.definitions.IsCollectionDefinition
import maryk.core.properties.definitions.IsMapDefinition
import maryk.core.properties.definitions.IsSerializablePropertyDefinition
import maryk.core.properties.definitions.MultiTypeDefinition
import maryk.generator.kotlin.GenerationContext

/**
 * Returns one complete schema when any model needs a different embedded message.
 * A common file supports recursive message references and avoids cyclic file imports.
 */
fun Iterable<IsStorableDataModel<*>>.generateProto3BundleIfRequired(packageName: String): String? {
    val pending = toMutableList()
    val visited = mutableListOf<IsStorableDataModel<*>>()
    var needsBundle = false
    var index = 0
    while (index < pending.size) {
        val model = pending[index++]
        if (visited.any { it === model }) continue
        visited += model
        for (property in model) {
            property.definition.collectEmbeddedModels { embedded ->
                if (embedded !== model) {
                    needsBundle = true
                    pending += embedded
                }
            }
        }
    }
    if (!needsBundle) return null

    val declarations = mutableMapOf<String, String>()
    val context = GenerationContext().also { it.qualifiedProtoMessageNames = true }
    for (model in visited) {
        val name = model.Meta.name
        val declaration = buildString { model.generateProto3Schema(context, ::append) }
        val previous = declarations.put(name, declaration)
        require(previous == null || previous == declaration) { "Conflicting Proto3 message definitions for $name" }
    }
    return buildString {
        generateProto3FileHeader(packageName) { append(it) }
        append(declarations.entries.sortedBy { it.key }.joinToString("\n\n") { it.value })
    }
}

private fun IsSerializablePropertyDefinition<*, *>.collectEmbeddedModels(
    emit: (IsStorableDataModel<*>) -> Unit,
) {
    when (this) {
        is EmbeddedValuesDefinition<*> -> emit(dataModel)
        is EmbeddedObjectDefinition<*, *, *, *> -> emit(dataModel as IsStorableDataModel<*>)
        is IsCollectionDefinition<*, *, *, *> -> valueDefinition.collectEmbeddedModels(emit)
        is IsMapDefinition<*, *, *> -> valueDefinition.collectEmbeddedModels(emit)
        is MultiTypeDefinition<*, *> -> typeEnum.cases().forEach { it.definition?.collectEmbeddedModels(emit) }
    }
}
