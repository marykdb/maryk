package maryk.core.models.migration

import maryk.core.models.DataModel
import maryk.core.models.RootDataModel
import maryk.core.models.definitions.DataModelDefinition
import maryk.core.models.migration.MigrationStatus.NeedsMigration
import maryk.core.models.migration.MigrationStatus.NewIndicesOnExistingProperties
import maryk.core.models.migration.MigrationStatus.OnlySafeAdds
import maryk.core.models.migration.MigrationStatus.UpToDate
import maryk.core.properties.definitions.boolean
import maryk.core.properties.definitions.embed
import maryk.core.properties.definitions.index.UUIDv4Key
import maryk.core.properties.references.IsFixedBytesPropertyReference
import maryk.core.properties.definitions.string
import maryk.test.models.ModelMissingProperty
import maryk.test.models.ModelV1
import maryk.test.models.ModelV1_1
import maryk.test.models.ModelV1_1WrongKey
import maryk.test.models.ModelV2
import maryk.test.models.ModelV2ExtraIndex
import maryk.test.models.ModelV2ReservedNamesAndIndices
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

private object StoredDeclarationOrderModel : RootDataModel<StoredDeclarationOrderModel>(name = "DeclarationOrderModel") {
    val first by string(index = 1u)
    val second by boolean(index = 2u)
}

private object ReorderedDeclarationOrderModel : RootDataModel<ReorderedDeclarationOrderModel>(name = "DeclarationOrderModel") {
    val second by boolean(index = 2u)
    val first by string(index = 1u)
}

private object ReorderedChangedDeclarationOrderModel : RootDataModel<ReorderedChangedDeclarationOrderModel>(name = "DeclarationOrderModel") {
    val second by boolean(index = 2u)
    val first by boolean(index = 1u)
}

private class IdentityEqualityKey : IsFixedBytesPropertyReference<Uuid> by UUIDv4Key

private object StoredIdentityEqualityKeyModel : RootDataModel<StoredIdentityEqualityKeyModel>(
    name = "IdentityEqualityKeyModel",
    keyDefinition = { IdentityEqualityKey() },
)

private object CurrentIdentityEqualityKeyModel : RootDataModel<CurrentIdentityEqualityKeyModel>(
    name = "IdentityEqualityKeyModel",
    keyDefinition = { IdentityEqualityKey() },
)

private object BeforePropertyRetirement : RootDataModel<BeforePropertyRetirement>(name = "PropertyRetirement") {
    val retained by string(1u)
    val retired by string(2u, alternativeNames = setOf("legacyName"))
}

private object WithRetiredProperty : RootDataModel<WithRetiredProperty>(
    name = "PropertyRetirement",
    reservedIndices = listOf(2u),
    reservedNames = listOf("retired", "legacyName"),
) {
    val retained by string(1u)
}

private object MissingPropertyReservations : RootDataModel<MissingPropertyReservations>(name = "PropertyRetirement") {
    val retained by string(1u)
}

private object ReusesPropertyIndex : RootDataModel<ReusesPropertyIndex>(
    name = "PropertyRetirement",
    reservedNames = listOf("retired", "legacyName"),
) {
    val retained by string(1u)
    val replacement by string(2u, required = false)
}

private object ReusesPropertyAlias : RootDataModel<ReusesPropertyAlias>(
    name = "PropertyRetirement",
    reservedIndices = listOf(2u),
    reservedNames = listOf("retired"),
) {
    val retained by string(1u)
    val replacement by string(3u, required = false, alternativeNames = setOf("legacyName"))
}

private object BeforeLeafRetirement : DataModel<BeforeLeafRetirement>({ DataModelDefinition("EmbeddedRetirementLeaf") }) {
    val retained by string(1u)
    val retired by string(2u)
}

private object AfterLeafRetirement : DataModel<AfterLeafRetirement>({
    DataModelDefinition("EmbeddedRetirementLeaf", reservedIndices = listOf(2u), reservedNames = listOf("retired"))
}) {
    val retained by string(1u)
}

private object BeforeEmbeddedRetirement : RootDataModel<BeforeEmbeddedRetirement>(name = "EmbeddedRetirementRoot") {
    val child by embed(1u, dataModel = { BeforeLeafRetirement })
}

private object AfterEmbeddedRetirement : RootDataModel<AfterEmbeddedRetirement>(name = "EmbeddedRetirementRoot") {
    val child by embed(1u, dataModel = { AfterLeafRetirement })
}

class IsMigrationNeededTest {
    @Test
    fun embeddedRetirementRequiresPublishingItsRootBundle() {
        assertIs<OnlySafeAdds>(AfterEmbeddedRetirement.isMigrationNeeded(BeforeEmbeddedRetirement))
        assertEquals(UpToDate, AfterEmbeddedRetirement.isMigrationNeeded(AfterEmbeddedRetirement))
        assertIs<NeedsMigration>(BeforeEmbeddedRetirement.isMigrationNeeded(AfterEmbeddedRetirement))
    }
    @Test
    fun removalWithReservationsRequiresSchemaPublication() {
        assertIs<OnlySafeAdds>(WithRetiredProperty.isMigrationNeeded(BeforePropertyRetirement))
        assertIs<OnlySafeAdds>(WithRetiredProperty.isMigrationNeeded(MissingPropertyReservations))
    }

    @Test
    fun laterSchemasCannotAutomaticallyDropOrReusePropertyReservations() {
        assertIs<NeedsMigration>(MissingPropertyReservations.isMigrationNeeded(WithRetiredProperty))
        assertIs<NeedsMigration>(ReusesPropertyIndex.isMigrationNeeded(WithRetiredProperty))
        assertIs<NeedsMigration>(ReusesPropertyAlias.isMigrationNeeded(WithRetiredProperty))
    }

    @Test
    fun migrationIsNotNeeded() {
        assertEquals(
            UpToDate,
            ModelV1.isMigrationNeeded(ModelV1)
        )
    }

    @Test
    fun reorderingPropertiesWithStableIndicesDoesNotNeedMigration() {
        assertEquals(
            UpToDate,
            ReorderedDeclarationOrderModel.isMigrationNeeded(StoredDeclarationOrderModel)
        )
    }

    @Test
    fun reorderingPropertiesWithChangedDefinitionNeedsMigration() {
        assertIs<NeedsMigration>(
            ReorderedChangedDeclarationOrderModel.isMigrationNeeded(StoredDeclarationOrderModel)
        )
    }

    @Test
    fun migrationIsNeededWithVersion() {
        assertIs<NeedsMigration>(ModelV2.isMigrationNeeded(ModelV1))
    }

    @Test
    fun migrationIsNeededForWrongKey() {
        assertIs<NeedsMigration>(ModelV1_1WrongKey.isMigrationNeeded(ModelV1))
    }

    @Test
    fun equalKeyEncodingsDoNotNeedMigrationWhenKeyObjectsDiffer() {
        assertEquals(
            UpToDate,
            CurrentIdentityEqualityKeyModel.isMigrationNeeded(StoredIdentityEqualityKeyModel)
        )
    }

    @Test
    fun missingProperty() {
        assertIs<NeedsMigration>(ModelMissingProperty.isMigrationNeeded(ModelV1))
    }

    @Test
    fun reservedIndexAndName() {
        assertIs<OnlySafeAdds>(ModelV2ReservedNamesAndIndices.isMigrationNeeded(ModelV1))
    }

    @Test
    fun onlySafeAdditions() {
        assertIs<OnlySafeAdds>(ModelV1_1.isMigrationNeeded(ModelV1))
    }

    @Test
    fun newIndexAddedOnExistingProperties() {
        assertIs<NewIndicesOnExistingProperties>(ModelV2ExtraIndex.isMigrationNeeded(ModelV2)).apply {
            assertTrue(indexesToIndex.containsAll(listOf(ModelV2ExtraIndex.ref { newNumber })))
        }
    }

    @Test
    fun noNewIndexAddedOnExistingProperties() {
        assertIs<NeedsMigration>(ModelV2ExtraIndex.isMigrationNeeded(ModelV1)).apply {
            assertNull(indexesToIndex)
        }
    }
}
