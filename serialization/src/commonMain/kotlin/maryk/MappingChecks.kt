package maryk

import maryk.core.models.ObjectDataModel
import maryk.core.models.migration.MigrationStatus
import maryk.core.models.migration.checkCompatibility
import maryk.core.models.migration.validateSchema

/** Resolve the requested storage representation and check every mapped field, without a store. */
fun <T : Any> ObjectDataModel<T, *>.validateMapping(vararg bindings: StorageBinding<*>) {
    listOf(mapping(*bindings).model).validateSchema()
}

/** Compare the actual storage layouts even when the Kotlin classes differ between releases. */
fun Mapping<*>.checkCompatibility(
    previous: Mapping<*>, requireUnchangedConstraints: Boolean = false
): MigrationStatus {
    val name = model.Meta.name
    fun Mapping<*>.presenceIndex() = model.fields.filterIsInstance<PresenceField<*>>().singleOrNull()?.index
    require(presenceIndex() == previous.presenceIndex()) { "$name changed its presence marker" }
    return listOf(model).checkCompatibility(listOf(previous.model), requireUnchangedConstraints).getValue(name)
}
