package maryk.datastore.shared

import maryk.core.definitions.Definitions
import maryk.core.exceptions.RequestException
import maryk.core.exceptions.StorageException
import maryk.core.models.migration.MigrationException
import maryk.core.models.migration.StorageFormat
import maryk.core.protobuf.WriteCache
import maryk.core.query.StorageDefinitionsConversionContext
import maryk.core.models.DataModel
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.definitions.DataModelDefinition
import maryk.core.properties.definitions.boolean
import maryk.core.properties.definitions.embed
import maryk.core.properties.definitions.string
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private object RegistryModel : RootDataModel<RegistryModel>(name = "RegistryModel")
private object SameNameRegistryModel : RootDataModel<SameNameRegistryModel>(name = "RegistryModel")
private object DuplicateRegistryModelA : RootDataModel<DuplicateRegistryModelA>(name = "DuplicateRegistryModel")
private object DuplicateRegistryModelB : RootDataModel<DuplicateRegistryModelB>(name = "DuplicateRegistryModel")
private object BlankRegistryModel : RootDataModel<BlankRegistryModel>(name = "")
// Kotlin/JS incremental compilation can replace a lone surrogate in a string literal with '?'.
private object BrokenRegistryModel : RootDataModel<BrokenRegistryModel>(
    name = "broken" + charArrayOf(Char.MIN_HIGH_SURROGATE).concatToString()
)
private object MultilineRegistryModel : RootDataModel<MultilineRegistryModel>(name = "first\nsecond")
private object AddedRegistryModel : RootDataModel<AddedRegistryModel>(name = "AddedRegistryModel")
private object StringDependency : DataModel<StringDependency>({ DataModelDefinition(name = "SharedFields") }) {
    val value by string(1u)
}
private object BooleanDependency : DataModel<BooleanDependency>({ DataModelDefinition(name = "SharedFields") }) {
    val value by boolean(1u)
}
private object AmbiguousRegistryModel : RootDataModel<AmbiguousRegistryModel>() {
    val first by embed(1u, dataModel = { StringDependency })
    val second by embed(2u, dataModel = { BooleanDependency })
}
private object StringRegistryModel : RootDataModel<StringRegistryModel>() {
    val child by embed(1u, dataModel = { StringDependency })
}
private object BooleanRegistryModel : RootDataModel<BooleanRegistryModel>() {
    val child by embed(1u, dataModel = { BooleanDependency })
}
private object ReservedIndexRegistryModel : RootDataModel<ReservedIndexRegistryModel>(
    name = "ReservedIndexRegistryModel",
    reservedIndices = listOf(1u),
) {
    val value by string(index = 1u)
}
private object ReservedNameRegistryModel : RootDataModel<ReservedNameRegistryModel>(
    name = "ReservedNameRegistryModel",
    reservedNames = listOf("value"),
) {
    val value by string(index = 1u)
}
private object ReservedAlternativeNameRegistryModel : RootDataModel<ReservedAlternativeNameRegistryModel>(
    name = "ReservedAlternativeNameRegistryModel",
    reservedNames = listOf("oldValue"),
) {
    val value by string(index = 1u, alternativeNames = setOf("oldValue"))
}

class DataModelRegistryTest {
    @Test
    fun rejectsSameNameModelWithDifferentDefinition() {
        val registry = validatedDataModelRegistry(mapOf(1u to RegistryModel))

        assertFailsWith<StorageException> {
            registry.getDataModelId(SameNameRegistryModel)
        }
    }

    @Test
    fun rejectsReservedPropertiesWithoutManualModelCheck() {
        assertFailsWith<IllegalArgumentException> {
            validatedDataModelRegistry(mapOf(1u to ReservedIndexRegistryModel))
        }
        assertFailsWith<IllegalArgumentException> {
            validatedDataModelRegistry(mapOf(1u to ReservedNameRegistryModel))
        }
        assertFailsWith<IllegalArgumentException> {
            validatedDataModelRegistry(mapOf(1u to ReservedAlternativeNameRegistryModel))
        }
    }

    @Test
    fun rejectsConflictingNamesWithinOnePersistedDependencyBundle() {
        val exception = assertFailsWith<StorageException> {
            validatedDataModelRegistry(mapOf(1u to AmbiguousRegistryModel))
        }
        assertTrue(exception.message.orEmpty().contains("SharedFields"))
        // Each root is saved with its own dependency bundle.
        assertEquals(2, validatedDataModelRegistry(mapOf(1u to StringRegistryModel, 2u to BooleanRegistryModel)).dataModelsById.size)
    }

    @Test
    fun storedSchemaEncoderCannotBypassDependencyValidation() {
        assertFailsWith<StorageException> { encodeStoredModelDefinition(AmbiguousRegistryModel) }
    }

    @Test
    fun persistedConflictingDependenciesAreRejectedBeforePublishingSourceDefinitions() {
        val valid = encodeStoredModelDefinition(StringRegistryModel)
        val ambiguous = valid.copy(dependents = encodeDependencies(Definitions(StringDependency, BooleanDependency)))
        val source = StoredModelDefinitionsContext()
        val error = assertFailsWith<MigrationException> {
            ambiguous.decode(source, StorageFormat.CURRENT.toString().encodeToByteArray())
        }
        assertTrue(error.message.orEmpty().contains("SharedFields"))
        assertTrue(source.dataModels.isEmpty())
    }

    @Test
    fun equivalentPersistedDependenciesCanShareAName() {
        val valid = encodeStoredModelDefinition(StringRegistryModel)
        val repeated = valid.copy(dependents = encodeDependencies(Definitions(StringDependency, StringDependency)))
        val stamp = StorageFormat.CURRENT.toString().encodeToByteArray()
        val restored = repeated.decode(StoredModelDefinitionsContext(), stamp)
        assertEquals(StringRegistryModel.Meta.name, restored.Meta.name)
    }

    private fun encodeDependencies(definitions: Definitions): ByteArray {
        val context = StorageDefinitionsConversionContext()
        val cache = WriteCache()
        val size = Definitions.Serializer.calculateObjectProtoBufLength(definitions, cache, context)
        var offset = 0
        return ByteArray(size).also { bytes ->
            Definitions.Serializer.writeObjectProtoBuf(definitions, cache, { bytes[offset++] = it }, context)
        }
    }

    @Test
    fun rejectsReservedModelId() {
        val exception = assertFailsWith<StorageException> {
            validatedDataModelRegistry(mapOf(0u to RegistryModel))
        }

        assertTrue(exception.message.orEmpty().contains("Model ID 0"))
    }

    @Test
    fun rejectsNamesThatCannotRoundTripThroughStoreMetadata() {
        for (model in listOf(BrokenRegistryModel, MultilineRegistryModel)) {
            assertFailsWith<StorageException> { validatedDataModelRegistry(mapOf(1u to model)) }
            assertFailsWith<RequestException> { archiveModelsByName(mapOf(1u to model)) }
        }
    }

    @Test
    fun rejectsBlankModelName() {
        val exception = assertFailsWith<StorageException> {
            validatedDataModelRegistry(mapOf(1u to BlankRegistryModel))
        }

        assertTrue(exception.message.orEmpty().contains("blank name"))
        assertTrue(exception.message.orEmpty().contains("1"))
    }

    @Test
    fun rejectsDuplicateModelNames() {
        val exception = assertFailsWith<StorageException> {
            validatedDataModelRegistry(
                mapOf(
                    1u to DuplicateRegistryModelA,
                    2u to DuplicateRegistryModelB,
                )
            )
        }

        assertTrue(exception.message.orEmpty().contains("DuplicateRegistryModel"))
        assertTrue(exception.message.orEmpty().contains("1"))
        assertTrue(exception.message.orEmpty().contains("2"))
    }

    @Test
    fun publishedRegistryCannotBeChangedThroughMutableMapViews() {
        val registry = validatedDataModelRegistry(mapOf(1u to RegistryModel, 2u to AddedRegistryModel))
        assertFails { (registry.dataModelsById as MutableMap).clear() }
        assertFails { (registry.dataModelIdsByString as MutableMap).clear() }
        assertEquals(1u, registry.getDataModelId(RegistryModel))
    }

    @Test
    fun snapshotsCallerOwnedMap() {
        val callerModels = mutableMapOf<UInt, IsRootDataModel>(1u to RegistryModel)
        val registry = validatedDataModelRegistry(callerModels)

        callerModels.clear()
        callerModels[2u] = AddedRegistryModel

        assertEquals(mapOf(1u to RegistryModel), registry.dataModelsById)
        assertEquals(mapOf("RegistryModel" to 1u), registry.dataModelIdsByString)
        assertFalse(registry.dataModelsById.containsKey(2u))
        assertFalse(registry.dataModelIdsByString.containsKey("AddedRegistryModel"))
    }
}
