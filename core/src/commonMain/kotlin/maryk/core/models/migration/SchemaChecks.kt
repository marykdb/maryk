package maryk.core.models.migration

import maryk.core.models.IsRootDataModel
import maryk.core.models.IsStorableDataModel
import maryk.core.models.IsValuesDataModel
import maryk.core.properties.definitions.*
import maryk.core.properties.exceptions.ValidationException

/** Validate the evaluated definitions, including embedded models, without opening a store. */
fun Iterable<IsStorableDataModel<*>>.validateSchema() {
    indexedModels().values.validateDefinitions()
}

private typealias Model = IsStorableDataModel<*>
private typealias Visited = MutableList<Pair<Model, Model?>>

private fun Collection<Model>.validateDefinitions(baseline: Map<String, Model> = emptyMap()) {
    val visited: Visited = mutableListOf()
    forEach { it.validateModel(visited, baseline[it.Meta.name]) }
}

private fun Iterable<IsStorableDataModel<*>>.indexedModels() = buildMap {
    for (model in this@indexedModels) {
        val name = model.Meta.name
        require(name.isNotBlank()) { "Blank model name" }
        require(put(name, model) == null) { "Duplicate model name $name" }
    }
}

private fun Model.validateModel(visited: Visited, prior: Model?) {
    if (visited.any { it.first === this && it.second === prior }) return
    visited.add(this to prior)
    val name = Meta.name
    if (this is IsValuesDataModel) {
        checkModel()
        val numbers = Meta.reservedIndices.orEmpty()
        val names = Meta.reservedNames.orEmpty()
        require(numbers.distinct().size == numbers.size && numbers.all { it in 1u..32767u }) {
            "$name has duplicate or invalid reserved numbers"
        }
        require(names.distinct().size == names.size && names.none { it.isBlank() }) {
            "$name has duplicate or blank reserved names"
        }
    }
    if (this is IsRootDataModel) {
        require(Meta.keyDefinition.isCompatibleWithModel(this)) { "Invalid key for $name" }
        val indexes = Meta.indexes.orEmpty()
        require(indexes.distinctBy { it.referenceStorageByteArray }.size == indexes.size) { "Duplicate index in $name" }
        indexes.forEach { require(it.isCompatibleWithModel(this)) { "Invalid index $it for $name" } }
    }
    for (field in this) {
        val path = "$name.${field.name} (#${field.index})"
        field.definition.checkDefinition(path, visited, prior?.get(field.index)?.definition, checkDefault = false)
    }
}

private fun <T : Comparable<T>> IsComparableDefinition<T, *>.checkBounds(path: String) {
    val min = minValue
    val max = maxValue
    require(min == null || max == null || min <= max) { "Reversed bounds at $path" }
}

private fun IsPropertyDefinition<*>.checkDefinition(
    path: String, visited: Visited, prior: IsPropertyDefinition<*>?, checkDefault: Boolean = true
) {
    if (prior != null) {
        if (this is HasSizeDefinition && prior is HasSizeDefinition) {
            require(minSize == prior.minSize && maxSize == prior.maxSize) { "Size bounds changed at $path" }
        }
        if (this is IsComparableDefinition<*, *> && prior is IsComparableDefinition<*, *>) {
            require(minValue == prior.minValue && maxValue == prior.maxValue) { "Value bounds changed at $path" }
        }
        if (this is StringDefinition && prior is StringDefinition) {
            require(regEx == prior.regEx) { "Pattern changed at $path" }
        }
    }
    if (this is HasSizeDefinition) {
        require((minSize ?: 0u) <= (maxSize ?: UInt.MAX_VALUE)) { "Reversed size bounds at $path" }
    }
    if (this is IsComparableDefinition<*, *>) checkBounds(path)
    if (this is StringDefinition) regEx?.let {
        try {
            val _ = Regex(it)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid pattern at $path", e)
        }
    }
    when (this) {
        is IsEmbeddedDefinition<*> -> (dataModel as? Model)?.validateModel(
            visited, (prior as? IsEmbeddedDefinition<*>)?.dataModel as? Model
        )
        is IsCollectionDefinition<*, *, *, *> -> valueDefinition.checkDefinition(
            "$path[]", visited, (prior as? IsCollectionDefinition<*, *, *, *>)?.valueDefinition
        )
        is IsMapDefinition<*, *, *> -> {
            val old = prior as? IsMapDefinition<*, *, *>
            keyDefinition.checkDefinition("$path.key", visited, old?.keyDefinition)
            valueDefinition.checkDefinition("$path.value", visited, old?.valueDefinition)
        }
        is IsMultiTypeDefinition<*, *, *> -> for (case in typeEnum.cases()) {
            definition(case.index)?.checkDefinition(
                "$path<${case.name}>", visited, (prior as? IsMultiTypeDefinition<*, *, *>)?.definition(case.index)
            )
        }
    }
    // BaseDataModel already validates defaults on registered properties. Check inner definitions here.
    if (checkDefault && this is HasDefaultValueDefinition<*>) default?.let { value ->
        try {
            // The default belongs to this exact definition, even when visited through a star projection.
            @Suppress("UNCHECKED_CAST")
            (this as IsPropertyDefinition<Any>).validateWithRef(newValue = value)
        } catch (e: ValidationException) {
            throw IllegalArgumentException("Invalid default at $path", e)
        }
    }
}

/** Compare a complete set by storage name. Safe changes and index rebuilds retain their migration status. */
fun Iterable<IsStorableDataModel<*>>.checkCompatibility(
    previous: Iterable<IsStorableDataModel<*>>,
    requireUnchangedConstraints: Boolean = false
): Map<String, MigrationStatus> {
    val current = indexedModels()
    val old = previous.indexedModels()
    current.values.validateDefinitions(if (requireUnchangedConstraints) old else emptyMap())
    val errors = (old.keys - current.keys).mapTo(mutableListOf()) { "Removed model $it" }
    val statuses = current.mapValues { (name, model) ->
        val prior = old[name] ?: return@mapValues MigrationStatus.NewModel
        val status = model.isMigrationNeeded(prior)
        if ((model is IsRootDataModel) != (prior is IsRootDataModel)) errors.add("$name changed root status")
        if (status is MigrationStatus.NeedsMigration) {
            errors.add("$name: " + status.migrationReasons.joinToString().ifEmpty { "migration required" })
        }
        status
    }
    require(errors.isEmpty()) { errors.joinToString("\n") }
    return statuses
}

/** Use the actual store registration map to also guard against swapped, removed or reassigned IDs. */
fun Map<UInt, IsRootDataModel>.checkCompatibility(
    previous: Map<UInt, IsRootDataModel>,
    requireUnchangedConstraints: Boolean = false
): Map<String, MigrationStatus> {
    for ((id, old) in previous) {
        val next = this[id]
        require(next?.Meta?.name == old.Meta.name) {
            "Model ID $id changed from ${old.Meta.name} to ${next?.Meta?.name ?: "missing"}"
        }
    }
    return values.checkCompatibility(previous.values, requireUnchangedConstraints)
}
