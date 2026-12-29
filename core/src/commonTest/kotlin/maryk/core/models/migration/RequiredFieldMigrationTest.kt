package maryk.core.models.migration

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import maryk.core.models.RootDataModel
import maryk.core.models.migration.MigrationStatus.NeedsMigration
import maryk.core.models.migration.MigrationStatus.OnlySafeAdds
import maryk.core.models.migration.MigrationStatus.UpToDate
import maryk.core.properties.definitions.embed
import maryk.core.properties.definitions.string

class RequiredFieldMigrationTest {
    private object Original : RootDataModel<Original>(name = "Item") {
        val name by string(1u)
    }

    private object Required : RootDataModel<Required>(name = "Item") {
        val name by string(1u)
        val label by string(2u)
    }

    private object Optional : RootDataModel<Optional>(name = "Item") {
        val name by string(1u)
        val label by string(2u, required = false)
    }

    private object WithDefault : RootDataModel<WithDefault>(name = "Item") {
        val name by string(1u)
        val label by string(2u, default = "unknown")
    }

    private object Before : RootDataModel<Before>(name = "Container") {
        val item by embed(1u, { Required })
    }

    private object After : RootDataModel<After>(name = "Container") {
        val item by embed(1u, { Optional })
    }

    @Test
    fun relaxingPublishesOnceAndTighteningRequiresMigration() {
        val change = assertIs<OnlySafeAdds>(Optional.isMigrationNeeded(Required))
        assertSame(Required, change.storedDataModel)
        assertSame(UpToDate, Optional.isMigrationNeeded(Optional))
        val reverse = assertIs<NeedsMigration>(Required.isMigrationNeeded(Optional))
        assertTrue(reverse.migrationReasons.any { "made required" in it })
    }

    @Test
    fun nestedRelaxationAlsoPublishesTheDependentSchema() {
        assertIs<OnlySafeAdds>(After.isMigrationNeeded(Before))
        assertIs<NeedsMigration>(Before.isMigrationNeeded(After))
    }

    @Test
    fun addingRequiredFieldsNeedsMigrationEvenWithADefault() {
        assertIs<OnlySafeAdds>(Optional.isMigrationNeeded(Original))
        for (target in listOf(Required, WithDefault)) {
            val result = assertIs<NeedsMigration>(target.isMigrationNeeded(Original))
            assertEquals(listOf("Required property 2:label"), result.migrationReasons)
        }
    }
}
