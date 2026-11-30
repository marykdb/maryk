package maryk.core.models

import maryk.core.models.definitions.IsDataModelDefinition
import maryk.core.models.migration.MigrationStatus
import maryk.core.models.migration.checkProperties

/**
 * Interface for any DataModel which can be stored.
 * Can be validated against a stored model to check if migration is needed.
 */
interface IsStorableDataModel<DO: Any>: IsTypedDataModel<DO> {
    val Meta: IsDataModelDefinition

    /**
     * Checks if a migration is needed between [storedDataModel] and current model and returns a status
     * indicating if the models are compatible.
     * Pass a [migrationReasons] if this method is overridden
     */
    fun isMigrationNeeded(
        storedDataModel: IsStorableDataModel<*>,
        checkedDataModelNames: MutableList<String>? = mutableListOf(),
        migrationReasons: MutableList<String> = mutableListOf(),
    ): MigrationStatus {
        val sameModelName = storedDataModel.Meta.name == this.Meta.name
        if (!sameModelName) {
            migrationReasons += "Names of models did not match: ${storedDataModel.Meta.name} -> ${this.Meta.name}"
        }

        if (checkedDataModelNames?.contains(this.Meta.name) == true) {
            // A visited target only stops recursion for the same model identity.
            return if (sameModelName) MigrationStatus.AlreadyProcessed else {
                MigrationStatus.NeedsMigration(storedDataModel, migrationReasons, null)
            }
        }
        // A direct property compatibility check can reach a recursive model without a traversal.
        val checks = if (checkedDataModelNames is MigrationModelChecks) checkedDataModelNames
        else MigrationModelChecks(checkedDataModelNames ?: mutableListOf())
        checks.add(this.Meta.name)

        val publicationCount = checks.publicationCount
        val changedLocally = this.checkProperties(storedDataModel, checks) {
            migrationReasons += it
        }
        if (changedLocally) checks.publicationCount++

        return when {
            migrationReasons.isNotEmpty() -> MigrationStatus.NeedsMigration(storedDataModel, migrationReasons, null)
            changedLocally || checks.publicationCount != publicationCount -> MigrationStatus.OnlySafeAdds(storedDataModel)
            else -> MigrationStatus.UpToDate
        }
    }
}

/** Carry publication evidence through the same traversal used for compatibility checks. */
private class MigrationModelChecks(visited: MutableList<String>) : MutableList<String> by visited {
    var publicationCount = 0
}
