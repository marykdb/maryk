package maryk.datastore.remote

import maryk.core.query.requests.TransactionCapabilities
import maryk.core.query.requests.AtomicCapabilities
import maryk.core.query.ContainsDefinitionsContext
import maryk.core.definitions.Definitions
import maryk.core.models.DefinitionModel
import maryk.core.models.IsObjectDataModel
import maryk.core.properties.definitions.EmbeddedObjectDefinition
import maryk.core.properties.definitions.boolean
import maryk.core.properties.definitions.embedObject
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.string
import maryk.core.properties.types.numeric.UInt32
import maryk.core.values.ObjectValues

internal data class RemoteStoreModelId(
    val id: UInt,
    val name: String,
) {
    companion object : DefinitionModel<RemoteStoreModelId>() {
        val id by number(index = 1u, getter = RemoteStoreModelId::id, type = UInt32)
        val name by string(index = 2u, getter = RemoteStoreModelId::name)

        override fun invoke(values: ObjectValues<RemoteStoreModelId, IsObjectDataModel<RemoteStoreModelId>>) = RemoteStoreModelId(
            id = values(id.index),
            name = values(name.index),
        )
    }
}

internal data class RemoteStoreInfo(
    val definitions: Definitions,
    val modelIds: List<RemoteStoreModelId>,
    val keepAllVersions: Boolean,
    val supportsFuzzyQualifierFiltering: Boolean,
    val supportsSubReferenceFiltering: Boolean,
    val keepUpdateHistoryIndex: Boolean = false,
    val supportsSnapshotVersion: Boolean = false,
    val supportsAtomicRequests: Boolean = false,
    val atomicCapabilities: AtomicCapabilities? = null,
    val transactionCapabilities: TransactionCapabilities? = null,
    val supportsVersionedRestore: Boolean = false,
    val valueStorageFormat: UInt = 1u,
    val supportsStateBackup: Boolean = false,
    val supportsHistoryAllocations: Boolean = false,
    val supportsHistoryBackupCoverage: Boolean = false,
    val supportsRestoreTargetAbsence: Boolean = false,
    val supportsRestoreTargetEmptiness: Boolean = false,
    val supportsRestoreTargetCreation: Boolean = false,
    val supportsRetainedDeletedLifetimes: Boolean? = null,
    val supportsMapValueGraphs: Boolean = false,
    val supportsScanPages: Boolean = false,
) {
    init {
        require(!supportsAtomicRequests || atomicCapabilities != null) { "Atomic support requires capability metadata" }
    }

    companion object : DefinitionModel<RemoteStoreInfo>() {
        val definitions by embedObject(
            index = 1u,
            getter = RemoteStoreInfo::definitions,
            dataModel = { Definitions },
        )
        val modelIds by list(
            index = 2u,
            getter = RemoteStoreInfo::modelIds,
            valueDefinition = EmbeddedObjectDefinition(dataModel = { RemoteStoreModelId }),
        )
        val keepAllVersions by boolean(index = 3u, getter = RemoteStoreInfo::keepAllVersions)
        val supportsFuzzyQualifierFiltering by boolean(
            index = 4u,
            getter = RemoteStoreInfo::supportsFuzzyQualifierFiltering,
        )
        val supportsSubReferenceFiltering by boolean(
            index = 5u,
            getter = RemoteStoreInfo::supportsSubReferenceFiltering,
        )
        val keepUpdateHistoryIndex by boolean(
            index = 6u,
            getter = RemoteStoreInfo::keepUpdateHistoryIndex,
            default = false
        )
        val supportsSnapshotVersion by boolean(
            index = 7u,
            getter = RemoteStoreInfo::supportsSnapshotVersion,
            default = false,
        )

        val supportsAtomicRequests by boolean(
            8u, RemoteStoreInfo::supportsAtomicRequests, default = false,
            toSerializable = { value: Boolean?, _: ContainsDefinitionsContext? -> value?.takeIf { it } },
        )

        val atomicCapabilities by embedObject(9u, RemoteStoreInfo::atomicCapabilities, dataModel = { AtomicCapabilities }, required = false)

        val transactionCapabilities by embedObject(10u, RemoteStoreInfo::transactionCapabilities, dataModel = { TransactionCapabilities }, required = false)

        val supportsVersionedRestore by boolean(
            11u, RemoteStoreInfo::supportsVersionedRestore, default = false,
            toSerializable = { value: Boolean?, _: ContainsDefinitionsContext? -> value?.takeIf { it } },
        )

        val valueStorageFormat by number(
            12u, RemoteStoreInfo::valueStorageFormat, type = UInt32, default = 1u,
            toSerializable = { value: UInt?, _: ContainsDefinitionsContext? -> value?.takeIf { it != 1u } },
        )

        val supportsStateBackup by boolean(
            13u, RemoteStoreInfo::supportsStateBackup, default = false,
            toSerializable = { value: Boolean?, _: ContainsDefinitionsContext? -> value?.takeIf { it } },
        )

        val supportsHistoryAllocations by boolean(
            14u, RemoteStoreInfo::supportsHistoryAllocations, default = false,
            toSerializable = { value: Boolean?, _: ContainsDefinitionsContext? -> value?.takeIf { it } },
        )

        val supportsHistoryBackupCoverage by boolean(
            15u, RemoteStoreInfo::supportsHistoryBackupCoverage, default = false,
            toSerializable = { value: Boolean?, _: ContainsDefinitionsContext? -> value?.takeIf { it } },
        )

        val supportsRestoreTargetAbsence by boolean(
            16u, RemoteStoreInfo::supportsRestoreTargetAbsence, default = false,
            toSerializable = { value: Boolean?, _: ContainsDefinitionsContext? -> value?.takeIf { it } },
        )

        val supportsRestoreTargetEmptiness by boolean(
            17u, RemoteStoreInfo::supportsRestoreTargetEmptiness, default = false,
            toSerializable = { value: Boolean?, _: ContainsDefinitionsContext? -> value?.takeIf { it } },
        )

        val supportsRestoreTargetCreation by boolean(
            18u, RemoteStoreInfo::supportsRestoreTargetCreation, default = false,
            toSerializable = { value: Boolean?, _: ContainsDefinitionsContext? -> value?.takeIf { it } },
        )

        val supportsRetainedDeletedLifetimes by boolean(
            19u, RemoteStoreInfo::supportsRetainedDeletedLifetimes, required = false,
        )

        val supportsMapValueGraphs by boolean(
            20u, RemoteStoreInfo::supportsMapValueGraphs, default = false,
            toSerializable = { value: Boolean?, _: ContainsDefinitionsContext? -> value?.takeIf { it } },
        )
        val supportsScanPages by boolean(
            21u, RemoteStoreInfo::supportsScanPages, default = false,
            toSerializable = { value: Boolean?, _: ContainsDefinitionsContext? -> value?.takeIf { it } },
        )

        override fun invoke(values: ObjectValues<RemoteStoreInfo, IsObjectDataModel<RemoteStoreInfo>>) = RemoteStoreInfo(
            definitions = values(definitions.index),
            modelIds = values(modelIds.index),
            keepAllVersions = values(keepAllVersions.index),
            supportsFuzzyQualifierFiltering = values(supportsFuzzyQualifierFiltering.index),
            supportsSubReferenceFiltering = values(supportsSubReferenceFiltering.index),
            keepUpdateHistoryIndex = values(keepUpdateHistoryIndex.index),
            supportsSnapshotVersion = values(supportsSnapshotVersion.index),
            supportsAtomicRequests = values(supportsAtomicRequests.index),
            atomicCapabilities = values(atomicCapabilities.index),
            transactionCapabilities = values(transactionCapabilities.index),
            supportsVersionedRestore = values(supportsVersionedRestore.index),
            valueStorageFormat = values(valueStorageFormat.index),
            supportsStateBackup = values(supportsStateBackup.index),
            supportsHistoryAllocations = values(supportsHistoryAllocations.index),
            supportsHistoryBackupCoverage = values(supportsHistoryBackupCoverage.index),
            supportsRestoreTargetAbsence = values(supportsRestoreTargetAbsence.index),
            supportsRestoreTargetEmptiness = values(supportsRestoreTargetEmptiness.index),
            supportsRestoreTargetCreation = values(supportsRestoreTargetCreation.index),
            supportsRetainedDeletedLifetimes = values(supportsRetainedDeletedLifetimes.index),
            supportsMapValueGraphs = values(supportsMapValueGraphs.index),
            supportsScanPages = values(supportsScanPages.index),
        )
    }
}
