package maryk.datastore.indexeddb

import kotlinx.coroutines.delay
import kotlin.text.CharacterCodingException
import kotlin.uuid.Uuid
import maryk.core.extensions.bytes.initUInt
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.IsValuesDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.migration.MigrationConfiguration
import maryk.core.models.migration.MigrationContext
import maryk.core.models.migration.MigrationException
import maryk.core.models.migration.MigrationOutcome
import maryk.core.models.migration.MigrationPhase
import maryk.core.models.migration.MigrationState
import maryk.core.models.migration.MigrationStateStatus
import maryk.core.models.migration.MigrationStatus
import maryk.core.models.migration.StorageFormat
import maryk.core.models.migration.VersionUpdateHandler
import maryk.core.models.migration.nextRuntimePhaseOrNull
import maryk.core.properties.definitions.EmbeddedValuesDefinition
import maryk.core.properties.definitions.IsComparableDefinition
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.definitions.wrapper.IsSensitiveValueDefinitionWrapper
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.IsIndexablePropertyReference
import maryk.core.query.DefinitionsConversionContext
import maryk.datastore.shared.isPersistableModelName
import maryk.datastore.shared.migration.StorageFormatMetadataKey
import maryk.datastore.shared.migration.StorageFormatUpgradeStateKey
import maryk.datastore.shared.migration.decodeStorageFormat
import maryk.datastore.shared.StoredModelDefinitionBytes
import maryk.datastore.shared.StoredModelDefinitionsContext
import maryk.datastore.shared.encodeStoredModelDefinition
import maryk.datastore.shared.loadStoredModelDefinitions
import maryk.datastore.shared.retiredSecondaryIndexesFrom
import maryk.datastore.shared.migration.migrationTargetIdentity
import maryk.datastore.shared.migration.requireMigrationTargetIdentity

private const val IndexedDbStoreSchemaVersion = 3
private const val StartupMetadataBatchSize = 32
internal val OptionsMetadataKey = byteArrayOf(1)
private val ModelsMetadataKey = byteArrayOf(2)
private val ModelDefinitionMetadataPrefix = byteArrayOf(3)
private val ModelDependentsMetadataPrefix = byteArrayOf(4)
private val MigrationStateMetadataPrefix = byteArrayOf(5)
private val InitializationMetadataPrefix = byteArrayOf(6)
private val IndexRebuildMetadataPrefix = byteArrayOf(7)
private val SecondaryIndexCoveragePrefix = byteArrayOf(8)

private val SourceSchemaFormatMetadataPrefix = "maryk.storage/source-schema-format:".encodeToByteArray()
private val DeferredLegacyPublicationPrefix = "maryk.storage/deferred-legacy-publication:".encodeToByteArray()

internal fun deferredLegacyPublicationKey(modelId: UInt) =
    DeferredLegacyPublicationPrefix + modelId.toString().encodeToByteArray()

internal fun isSchemaMetadataKey(key: ByteArray): Boolean =
    key.contentEquals(OptionsMetadataKey) || key.contentEquals(StorageFormatMetadataKey) ||
        key.contentEquals(StorageFormatUpgradeStateKey) ||
        key.size == 5 && (key[0] == ModelDefinitionMetadataPrefix[0] ||
            key[0] == ModelDependentsMetadataPrefix[0] || key[0] == MigrationStateMetadataPrefix[0] ||
            key[0] == InitializationMetadataPrefix[0] || key[0] == IndexRebuildMetadataPrefix[0]) ||
        key.size >= SourceSchemaFormatMetadataPrefix.size && SourceSchemaFormatMetadataPrefix.indices.all {
            key[it] == SourceSchemaFormatMetadataPrefix[it]
        }

/** Successful-open baseline. Native revision changes trigger full metadata validation. */
internal class IndexedDbSchemaSnapshot(
    definitionKeys: List<ByteArray>,
    private val definitions: List<ByteArray?>,
    migrationStateKeys: List<ByteArray>,
    private val tracksRevision: Boolean = false,
    private var revision: ByteArray? = null,
) {
    private val metadataKeyCount = definitionKeys.size + migrationStateKeys.size
    private val keys = definitionKeys + migrationStateKeys +
        if (tracksRevision) listOf(SchemaRevisionMetadataKey) else emptyList()

    val validatedReadRevision: ByteArray? get() = revision

    /** Multi-read requests must finish in the generation validated before their first read. */
    suspend fun matchesReadRevision(store: IndexedDbByteStore, startingRevision: ByteArray?): Boolean =
        if (tracksRevision) {
            startingRevision != null && startingRevision.contentEquals(store.get("meta", SchemaRevisionMetadataKey))
        } else matches(store)

    suspend fun matches(store: IndexedDbByteStore): Boolean {
        return checkSnapshot(store, if (tracksRevision) store.get("meta", SchemaRevisionMetadataKey) else null, false)
    }

    /** Validate the generation co-read with record heads, rather than a later generation. */
    suspend fun matches(store: IndexedDbByteStore, observedRevision: ByteArray?): Boolean =
        checkSnapshot(store, observedRevision, true)

    private suspend fun checkSnapshot(
        store: IndexedDbByteStore, observedRevision: ByteArray?, requireStableRevision: Boolean,
    ): Boolean {
        if (tracksRevision && revision != null && observedRevision.contentEquals(revision)) return true
        val current = store.getBatch("meta", keys)
        val matches = definitions.indices.all { current[it].contentEquals(definitions[it]) } &&
            (definitions.size until metadataKeyCount).all { current[it] == null }
        // Large registries span native batches. Even matching bytes cannot
        // validate a mixed-generation collection: an earlier batch may already
        // have changed again by the time the revision is read.
        if (matches && tracksRevision && observedRevision.contentEquals(current.last())) {
            revision = current.last()?.copyOf()
        }
        return matches && (!tracksRevision || observedRevision.contentEquals(current.last())) &&
            (!requireStableRevision || observedRevision != null)
    }
}

internal suspend fun IndexedDbByteStore.captureSchemaSnapshot(modelIds: Set<UInt>): IndexedDbSchemaSnapshot {
    val definitionKeys = listOf(OptionsMetadataKey, StorageFormatMetadataKey) + modelIds.flatMap { modelId ->
        listOf(modelDefinitionMetadataKey(modelId), modelDependentsMetadataKey(modelId), sourceSchemaFormatMetadataKey(modelId))
    }
    val migrationKeys = listOf(StorageFormatUpgradeStateKey) + modelIds.flatMap { modelId ->
        listOf(migrationStateMetadataKey(modelId), initializationMetadataKey(modelId), indexRebuildMetadataKey(modelId))
    }
    val tracksRevision = this is SchemaRevisionAwareIndexedDbStore
    var revisionBefore = if (tracksRevision) get("meta", SchemaRevisionMetadataKey) else null
    if (tracksRevision && revisionBefore == null) {
        revisionBefore = Uuid.random().toByteArray()
        put("meta", SchemaRevisionMetadataKey, revisionBefore)
    }
    val current = getBatch("meta", definitionKeys + migrationKeys +
        if (tracksRevision) listOf(SchemaRevisionMetadataKey) else emptyList())
    if (tracksRevision && !revisionBefore.contentEquals(current.last())) {
        throw RequestException("IndexedDB schema changed while capturing its baseline; reopen this datastore")
    }
    val noPendingMigration = (definitionKeys.size until definitionKeys.size + migrationKeys.size).all { current[it] == null }
    return IndexedDbSchemaSnapshot(
        definitionKeys,
        current.take(definitionKeys.size).map { it?.copyOf() },
        migrationKeys,
        tracksRevision,
        if (tracksRevision && noPendingMigration) current.last()?.copyOf() else null,
    )
}

/** Returns the unregistered legacy model IDs whose object stores were verified empty. */
internal suspend fun IndexedDbByteStore.checkLegacyModelInventory(): Set<UInt> {
    val stamp = get("meta", StorageFormatMetadataKey)
    val checkpoint = get("meta", StorageFormatUpgradeStateKey)
    if (decodeStorageFormat(stamp, checkpoint) == StorageFormat.CURRENT) return emptySet()

    val stores = retainedStoresByModelId()
    val ids = stores.keys.toList()
    val definitions = getBatch("meta", ids.map(::modelDefinitionMetadataKey))
    val unknown = ids.filterIndexed { index, _ -> definitions[index] == null }.associateWith(stores::getValue)
    firstModelWithRetainedRows(unknown)?.let { id ->
        throw MigrationException("Legacy IndexedDB model $id has retained data without its source schema. Recover that schema before opening.")
    }
    return unknown.keys
}

private suspend fun IndexedDbByteStore.firstModelWithRetainedRows(stores: Map<UInt, List<String>>): UInt? {
    for (batch in stores.entries.chunked(StartupMetadataBatchSize)) {
        if (hasAnyKeyInRange(batch.flatMap { it.value }, null, null)) {
            return batch.first { hasAnyKeyInRange(it.value, null, null) }.key
        }
    }
    return null
}

private fun IndexedDbByteStore.retainedStoresByModelId(): Map<UInt, List<String>> {
    val prefixes = setOf("k", "t", "i", "u", "c", "hd", "ht", "hi", "hu", "hik", "huk", "uh", "hdk")
    return dataObjectStoreNames()
        .filter { it.substringBefore(':') in prefixes }
        .map { name ->
            val suffix = name.substringAfter(':', "")
            val id = suffix.toUIntOrNull()
            if (id == null || id == 0u || id.toString() != suffix) {
                throw MigrationException("Invalid IndexedDB model object store name: $name")
            }
            id to name
        }
        .groupBy({ it.first }, { it.second })
}

private suspend fun IndexedDbByteStore.validateModelInventory(
    storedModels: Map<UInt, IsRootDataModel>,
    configuredModels: Map<UInt, IsRootDataModel>,
    verifiedEmptyModelIds: Set<UInt>,
): Map<UInt, ByteArray> {
    val initializations = scan("meta", startKey = InitializationMetadataPrefix,
        endKey = IndexRebuildMetadataPrefix, includeEnd = false).associate { (key, value) ->
        val id = key.readModelMetadataId()
        if (id in storedModels || value.size <= InitializationDigestSize) {
            throw MigrationException("Invalid IndexedDB initialization metadata for model $id")
        }
        id to value
    }
    val namesById = storedModels.mapValues { (_, model) -> model.Meta.name } +
        initializations.mapValues { (id, bytes) ->
            try {
                bytes.decodeToString(endIndex = bytes.size - InitializationDigestSize, throwOnInvalidSequence = true)
            } catch (_: CharacterCodingException) {
                throw MigrationException("Invalid UTF-8 in IndexedDB initialization name for model $id")
            }
        }
    validateIndexedDbModelNames(namesById, configuredModels)
    firstModelWithRetainedRows(retainedStoresByModelId().filterKeys { it !in namesById && it !in verifiedEmptyModelIds })?.let { id ->
        throw MigrationException("IndexedDB model $id has retained data without a published schema or initialization identity. Recover its writing schema before opening.")
    }
    return initializations
}

internal fun validateIndexedDbModelNames(
    namesById: Map<UInt, String>,
    configuredModels: Map<UInt, IsRootDataModel>,
) {
    val idsByName = mutableMapOf<String, UInt>()
    for ((id, name) in namesById) {
        if (id == 0u || !name.isPersistableModelName()) {
            throw MigrationException("Invalid stored IndexedDB model identity for ID $id")
        }
        val previousId = idsByName.put(name, id)
        if (previousId != null && previousId != id) {
            throw MigrationException("IndexedDB model $name is stored under IDs $previousId and $id. Reconcile those stores before opening.")
        }
    }
    for ((id, model) in configuredModels) {
        val name = model.Meta.name
        val previousId = idsByName[name]
        if (previousId != null && previousId != id) {
            throw MigrationException("IndexedDB model $name is stored under ID $previousId and cannot be opened under ID $id")
        }
        val storedName = namesById[id]
        if (storedName != null && storedName != name) {
            throw RequestException("IndexedDB model ID $id is bound to $storedName and cannot be opened as $name")
        }
    }
}

/** Validate before any upgrade work can replace the original catalog. */
internal suspend fun IndexedDbByteStore.readLegacyModelSignatures(): Map<UInt, String> {
    val bytes = get("meta", ModelsMetadataKey) ?: return emptyMap()
    val text = try {
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        throw RequestException("Invalid UTF-8 in IndexedDB model metadata")
    }
    return buildMap {
        for (line in text.lineSequence()) {
            if (line.isBlank()) continue
            val id = line.substringBefore('=').toUIntOrNull()
            val signature = line.substringAfter('=', "")
            if (id == null || id == 0u || signature.isBlank() || put(id, signature) != null) {
                throw RequestException("Invalid or duplicate IndexedDB model metadata entry")
            }
        }
    }
}

internal suspend fun IndexedDbByteStore.migrateStoreMetadata(
    legacySignatures: Map<UInt, String>,
    dataStore: IndexedDbDataStore,
    keepAllVersions: Boolean,
    keepUpdateHistoryIndex: Boolean,
    dataModelsById: Map<UInt, IsRootDataModel>,
    migrationConfiguration: MigrationConfiguration<IndexedDbDataStore>,
    versionUpdateHandler: VersionUpdateHandler<IndexedDbDataStore>?,
    verifiedEmptyModelIds: Set<UInt>,
    resumeLegacyPublication: suspend (Map<UInt, IsRootDataModel>) -> Unit,
) {
    val optionsSummary = indexedDbOptionsSummary(keepAllVersions, keepUpdateHistoryIndex)
    val modelSummary = dataModelsById.entries
        .sortedBy { it.key }
        .joinToString(separator = "\n") { (modelId, model) -> "$modelId=${model.toIndexedDbModelSignature()}" }

    get("meta", OptionsMetadataKey)?.decodeToString()?.let { existing ->
        if (existing != optionsSummary) {
            throw RequestException(
                "IndexedDB store options differ from existing database. Existing: ${existing.compactMetadata()} Requested: ${optionsSummary.compactMetadata()}"
            )
        }
    }
    migrateIndexedDbModelDefinitions(
        legacySignatures, dataStore, dataModelsById, migrationConfiguration, versionUpdateHandler, verifiedEmptyModelIds, resumeLegacyPublication,
    )
    writeBatch(listOf(
        IndexedDbWriteOperation.Put("meta", OptionsMetadataKey, optionsSummary.encodeToByteArray()),
        IndexedDbWriteOperation.Put("meta", ModelsMetadataKey, modelSummary.encodeToByteArray()),
    ))
}

internal fun indexedDbOptionsSummary(keepAllVersions: Boolean, keepUpdateHistoryIndex: Boolean) = buildString {
        append("schemaVersion=")
        append(IndexedDbStoreSchemaVersion)
        append('\n')
        append("keepAllVersions=")
        append(keepAllVersions)
        append('\n')
        append("keepUpdateHistoryIndex=")
        append(keepUpdateHistoryIndex)
        append('\n')
}

private suspend fun IndexedDbByteStore.migrateIndexedDbModelDefinitions(
    legacySignatures: Map<UInt, String>,
    dataStore: IndexedDbDataStore,
    dataModelsById: Map<UInt, IsRootDataModel>,
    migrationConfiguration: MigrationConfiguration<IndexedDbDataStore>,
    versionUpdateHandler: VersionUpdateHandler<IndexedDbDataStore>?,
    verifiedEmptyModelIds: Set<UInt>,
    resumeLegacyPublication: suspend (Map<UInt, IsRootDataModel>) -> Unit,
) {
    val conversionContext = StoredModelDefinitionsContext()
    // The native key-range API includes its upper bound.
    val sourceIds = getAllKeys("meta", startKey = ModelDefinitionMetadataPrefix, endKey = ModelDependentsMetadataPrefix)
        .filterNot { it.contentEquals(ModelDependentsMetadataPrefix) }
        .map { it.readModelMetadataId() }
    readStartupModelDefinitions((sourceIds + dataModelsById.keys).toSet(), conversionContext)
        .let { storedModels ->
            val initializations = validateModelInventory(storedModels, dataModelsById, verifiedEmptyModelIds)
            val statuses = dataModelsById.mapNotNull { (id, model) ->
                storedModels[id]?.let { id to model.isMigrationNeeded(it) }
            }.toMap()
            val pendingIndexTargets = mutableSetOf<UInt>()
            // Check every pending target before any callback can write through the startup bypass.
            for (batch in dataModelsById.entries.chunked(StartupMetadataBatchSize)) {
                val metadata = getBatch("meta", batch.flatMap { (id, _) ->
                    listOf(indexRebuildMetadataKey(id), migrationStateMetadataKey(id), migrationTargetMetadataKey(id))
                })
                for ((index, entry) in batch.withIndex()) {
                    val (modelId, dataModel) = entry
                    initializations[modelId]?.let { pending ->
                        if (!pending.contentEquals(initializationIdentity(dataModel))) {
                            throw MigrationException("Pending initialization schema changed for ${dataModel.Meta.name}")
                        }
                        if (versionUpdateHandler == null) {
                            throw MigrationException("Resume initialization of ${dataModel.Meta.name} with its original version update handler")
                        }
                    }
                    metadata[index * 3]?.let {
                        requireMigrationTargetIdentity(it, dataModel)
                        pendingIndexTargets += modelId
                    }
                    val state = metadata[index * 3 + 1]?.let { MigrationState.requireFromPersistedBytes(it) } ?: continue
                    val storedModel = storedModels[modelId]
                    if (storedModel == null ||
                        storedModel.Meta.name != dataModel.Meta.name ||
                        state.fromVersion != storedModel.Meta.version.toString() ||
                        state.toVersion != dataModel.Meta.version.toString() ||
                        state.migrationId != "${dataModel.Meta.name}:${storedModel.Meta.version}->${dataModel.Meta.version}" ||
                        statuses[modelId] !is MigrationStatus.NeedsMigration
                    ) {
                        throw RequestException(
                            "IndexedDB model ${dataModel.Meta.name} has pending migration ${state.migrationId}; " +
                                "reopen with its target schema to resume before writing"
                        )
                    }
                    requireMigrationTargetIdentity(metadata[index * 3 + 2], dataModel)
                }
            }
            // A callback receives the whole datastore. Reserve every new model and
            // every writable compatible target before running any startup callback.
            val hasMigrationCallbacks = migrationConfiguration.migrationExpandHandler != null ||
                migrationConfiguration.migrationHandler != null || migrationConfiguration.migrationVerifyHandler != null ||
                migrationConfiguration.migrationContractHandler != null
            val hasStartupCallbacks = versionUpdateHandler != null || hasMigrationCallbacks
            val publishedBeforeCallbacks = mutableSetOf<UInt>()
            val reservations = mutableListOf<IndexedDbWriteOperation>()
            for ((id, model) in dataModelsById) {
                if (id !in storedModels) {
                    val legacy = legacySignatures[id]
                    if (legacy != null && legacy != model.toIndexedDbModelSignature()) {
                        throw RequestException(
                            "IndexedDB model $id changed but existing metadata has no stored model definition to migrate from"
                        )
                    }
                    if (versionUpdateHandler != null && id !in initializations) {
                        reservations += IndexedDbWriteOperation.Put("meta", initializationMetadataKey(id), initializationIdentity(model))
                    } else if (versionUpdateHandler == null && (hasMigrationCallbacks || storedModels.isEmpty())) {
                        publishedBeforeCallbacks += id
                    }
                } else if (hasStartupCallbacks && id !in pendingIndexTargets &&
                    (statuses[id] is MigrationStatus.OnlySafeAdds || statuses[id] is MigrationStatus.NewIndicesOnExistingProperties)
                ) {
                    reservations += IndexedDbWriteOperation.Put("meta", indexRebuildMetadataKey(id), migrationTargetIdentity(model))
                    pendingIndexTargets += id
                }
            }
            val deferredKeys = dataModelsById.keys.map(::deferredLegacyPublicationKey)
            val deferred = getBatch("meta", deferredKeys)
            val deferredSources = dataModelsById.keys.zip(deferred).filter { (_, marker) -> marker != null }
                .associate { (modelId, _) ->
                    modelId to (storedModels[modelId]
                        ?: throw MigrationException("Missing source schema for deferred IndexedDB upgrade of model $modelId"))
                }
            if (reservations.isNotEmpty()) writeBatch(reservations)
            for (batch in publishedBeforeCallbacks.chunked(StartupMetadataBatchSize)) {
                writeBatch(batch.flatMap { id ->
                    modelDefinitionPublication(id, dataModelsById.getValue(id), indexesRebuilt = true)
                })
            }
            dataStore.pendingStartupSchemaMigrations += statuses.filterValues { it is MigrationStatus.NeedsMigration }.keys
            if (deferredSources.isNotEmpty()) {
                resumeLegacyPublication(deferredSources)
                writeBatch(deferredSources.keys.map { IndexedDbWriteOperation.Delete("meta", deferredLegacyPublicationKey(it)) })
            }
            val configuredModels = dataModelsById.entries.toList()
            var coverage = emptyMap<UInt, ByteArray?>()
            for ((index, entry) in configuredModels.withIndex()) {
                val (modelId, dataModel) = entry
                val storedModel = storedModels[modelId]
                if (storedModel == null) {
                    if (modelId !in publishedBeforeCallbacks) {
                        initializeModelDefinition(dataStore, modelId, dataModel, versionUpdateHandler)
                    }
                    coverage = emptyMap()
                    continue
                }

                val indexes = dataModel.Meta.indexes.orEmpty()
                if (modelId !in coverage) {
                    val ids = configuredModels.subList(index, minOf(index + StartupMetadataBatchSize, configuredModels.size))
                        .map { it.key }.filter(storedModels::containsKey)
                    coverage = ids.zip(getBatch("meta", ids.map(::secondaryIndexCoverageKey))).toMap()
                }
                val needsIndexRepair = coverage[modelId]?.singleOrNull() != 1.toByte()
                suspend fun rebuildIndexes(
                    added: List<IsIndexable> = emptyList(),
                    retired: List<IsIndexable> = emptyList(),
                ): Boolean {
                    val rebuild = if (needsIndexRepair) indexes else added
                    if (!needsIndexRepair && rebuild.isEmpty() && retired.isEmpty()) return false
                    if (pendingIndexTargets.add(modelId)) {
                        put("meta", indexRebuildMetadataKey(modelId), migrationTargetIdentity(dataModel))
                    }
                    dataStore.backfillIndexRows(dataModel, rebuild, retired, replaceAll = needsIndexRepair)
                    return true
                }

                val status = statuses.getValue(modelId)
                if (!needsIndexRepair && (status == MigrationStatus.AlreadyProcessed || status == MigrationStatus.UpToDate)) continue
                // Migration, initialization and repair can publish metadata before the next model is processed.
                coverage = emptyMap()
                when (status) {
                    MigrationStatus.NewModel -> {
                        throw MigrationException("IndexedDB model ${dataModel.Meta.name} does not match its stored schema")
                    }
                    MigrationStatus.AlreadyProcessed,
                    MigrationStatus.UpToDate -> if (rebuildIndexes()) {
                        writeBatch(indexPublicationOperations(modelId))
                    }
                    is MigrationStatus.OnlySafeAdds -> {
                        val rebuilt = rebuildIndexes(retired = dataModel.retiredSecondaryIndexesFrom(storedModel))
                        versionUpdateHandler?.invoke(dataStore, storedModel, dataModel)
                        storeModelDefinition(modelId, dataModel, indexesRebuilt = rebuilt || modelId in pendingIndexTargets)
                    }
                    is MigrationStatus.NewIndicesOnExistingProperties -> {
                        val rebuilt = rebuildIndexes(status.indexesToIndex, dataModel.retiredSecondaryIndexesFrom(storedModel))
                        versionUpdateHandler?.invoke(dataStore, storedModel, dataModel)
                        storeModelDefinition(modelId, dataModel, indexesRebuilt = rebuilt || modelId in pendingIndexTargets)
                    }
                    is MigrationStatus.NeedsMigration -> {
                        dataStore.pendingStartupSchemaMigrations.remove(modelId)
                        runMigration(
                            dataStore = dataStore,
                            modelId = modelId,
                            storedModel = storedModel,
                            dataModel = dataModel,
                            status = status,
                            migrationConfiguration = migrationConfiguration,
                        )
                        val rebuilt = rebuildIndexes(status.indexesToIndex.orEmpty(), dataModel.retiredSecondaryIndexesFrom(storedModel))
                        versionUpdateHandler?.invoke(dataStore, storedModel, dataModel)
                        storeModelDefinition(modelId, dataModel, completeMigration = true, indexesRebuilt = rebuilt)
                    }
                }
            }
        }

}

private suspend fun IndexedDbByteStore.initializeModelDefinition(
    dataStore: IndexedDbDataStore,
    modelId: UInt,
    model: IsRootDataModel,
    handler: VersionUpdateHandler<IndexedDbDataStore>?,
) {
    handler?.invoke(dataStore, null, model)
    storeModelDefinition(modelId, model, completeInitialization = handler != null, indexesRebuilt = true)
}

private const val InitializationDigestSize = 32

private suspend fun initializationIdentity(model: IsRootDataModel) =
    model.Meta.name.encodeToByteArray(throwOnInvalidSequence = true) + migrationTargetIdentity(model)

private fun ByteArray.readModelMetadataId(): UInt {
    if (size != 5) throw MigrationException("Invalid IndexedDB model metadata key")
    var offset = 1
    return initUInt(reader = { this[offset++] })
}

private suspend fun IndexedDbByteStore.runMigration(
    dataStore: IndexedDbDataStore,
    modelId: UInt,
    storedModel: IsRootDataModel,
    dataModel: IsRootDataModel,
    status: MigrationStatus.NeedsMigration,
    migrationConfiguration: MigrationConfiguration<IndexedDbDataStore>,
) {
    if (
        migrationConfiguration.migrationExpandHandler == null &&
        migrationConfiguration.migrationHandler == null &&
        migrationConfiguration.migrationVerifyHandler == null &&
        migrationConfiguration.migrationContractHandler == null
    ) {
        throw RequestException(
            "IndexedDB model ${dataModel.Meta.name} needs migration: ${status.migrationReasons.joinToString()}"
        )
    }

    val phases = listOf(
        MigrationPhase.Expand to migrationConfiguration.migrationExpandHandler,
        MigrationPhase.Backfill to migrationConfiguration.migrationHandler,
        MigrationPhase.Verify to migrationConfiguration.migrationVerifyHandler,
        MigrationPhase.Contract to migrationConfiguration.migrationContractHandler,
    )
    val migrationId = "${dataModel.Meta.name}:${storedModel.Meta.version}->${dataModel.Meta.version}"
    val targetIdentity = migrationTargetIdentity(dataModel)
    suspend fun persistProgress(state: MigrationState) {
        writeMigrationState(modelId, state, targetIdentity)
    }
    val resumedState = readMigrationState(modelId)
    if (resumedState != null) requireMigrationTargetIdentity(get("meta", migrationTargetMetadataKey(modelId)), dataModel)
    if (resumedState != null && resumedState.migrationId != migrationId) {
        throw RequestException(
            "IndexedDB migration state for ${dataModel.Meta.name} belongs to ${resumedState.migrationId}, expected $migrationId"
        )
    }
    val startPhaseIndex = resumedState?.phase?.let { phase ->
        phases.indexOfFirst { it.first == phase }
    }?.takeIf { it >= 0 } ?: 0

    for (phaseIndex in startPhaseIndex until phases.size) {
        val (phase, handler) = phases[phaseIndex]
        var previousState = resumedState?.takeIf { it.phase == phase }
        var attempt = previousState?.attempt?.let { previousAttempt ->
            if (previousAttempt == UInt.MAX_VALUE) {
                throw RequestException(
                    "IndexedDB migration ${phase.name} for ${dataModel.Meta.name} exhausted its attempt counter"
                )
            }
            previousAttempt + 1u
        } ?: 1u
        var retryOutcomes = previousState
            ?.takeIf { it.status == MigrationStateStatus.Retry }
            ?.attempt
            ?: 0u

        while (true) {
            val maxAttempts = migrationConfiguration.migrationRetryPolicy.maxAttempts
            if (maxAttempts != null && attempt > maxAttempts) {
                throw RequestException(
                    "IndexedDB migration ${phase.name} for ${dataModel.Meta.name} exceeded max attempts"
                )
            }
            persistProgress(
                MigrationState(
                    migrationId = migrationId,
                    phase = phase,
                    status = MigrationStateStatus.Running,
                    attempt = attempt,
                    fromVersion = storedModel.Meta.version.toString(),
                    toVersion = dataModel.Meta.version.toString(),
                    cursor = previousState?.cursor,
                )
            )
            val outcome = handler?.invoke(
                MigrationContext(
                    store = dataStore,
                    storedDataModel = storedModel,
                    newDataModel = dataModel,
                    migrationStatus = status,
                    previousState = previousState,
                    attempt = attempt,
                )
            ) ?: MigrationOutcome.Success

            when (outcome) {
                MigrationOutcome.Success -> {
                    val nextPhase = phase.nextRuntimePhaseOrNull()
                    if (nextPhase != null) {
                        MigrationState(
                            migrationId = migrationId,
                            phase = nextPhase,
                            status = MigrationStateStatus.Running,
                            attempt = 0u,
                            fromVersion = storedModel.Meta.version.toString(),
                            toVersion = dataModel.Meta.version.toString(),
                        ).also { persistProgress(it) }
                    }
                    break
                }
                is MigrationOutcome.Fatal -> {
                    persistProgress(
                        MigrationState(
                            migrationId = migrationId,
                            phase = phase,
                            status = MigrationStateStatus.Failed,
                            attempt = attempt,
                            fromVersion = storedModel.Meta.version.toString(),
                            toVersion = dataModel.Meta.version.toString(),
                            cursor = previousState?.cursor,
                            message = outcome.reason,
                        )
                    )
                    throw RequestException(
                        "IndexedDB migration ${phase.name} failed for ${dataModel.Meta.name}: ${outcome.reason}"
                    )
                }
                is MigrationOutcome.Partial -> {
                    persistProgress(
                        MigrationState(
                            migrationId = migrationId,
                            phase = phase,
                            status = MigrationStateStatus.Partial,
                            attempt = attempt,
                            fromVersion = storedModel.Meta.version.toString(),
                            toVersion = dataModel.Meta.version.toString(),
                            cursor = outcome.nextCursor,
                            message = outcome.message,
                        )
                    )
                    throw RequestException(
                        "IndexedDB migration ${phase.name} for ${dataModel.Meta.name} is partial and will resume on the next open"
                    )
                }
                is MigrationOutcome.Retry -> {
                    previousState = MigrationState(
                        migrationId = migrationId,
                        phase = phase,
                        status = MigrationStateStatus.Retry,
                        attempt = attempt,
                        fromVersion = storedModel.Meta.version.toString(),
                        toVersion = dataModel.Meta.version.toString(),
                        cursor = outcome.nextCursor,
                        message = outcome.message,
                    ).also { persistProgress(it) }
                    if (
                        migrationConfiguration.migrationRetryPolicy.maxRetryOutcomes == null &&
                        migrationConfiguration.migrationRetryPolicy.maxAttempts == null
                    ) {
                        throw RequestException(
                            "IndexedDB migration ${phase.name} for ${dataModel.Meta.name} returned Retry; configure a bounded retry policy or retry in a later open"
                        )
                    }
                    if (retryOutcomes == UInt.MAX_VALUE) {
                        throw RequestException(
                            "IndexedDB migration ${phase.name} for ${dataModel.Meta.name} exhausted its retry counter"
                        )
                    }
                    retryOutcomes++
                    val maxRetryOutcomes = migrationConfiguration.migrationRetryPolicy.maxRetryOutcomes
                    if (maxRetryOutcomes != null && retryOutcomes > maxRetryOutcomes) {
                        throw RequestException(
                            "IndexedDB migration ${phase.name} for ${dataModel.Meta.name} exceeded max retry outcomes"
                        )
                    }
                    if (attempt == UInt.MAX_VALUE) {
                        throw RequestException(
                            "IndexedDB migration ${phase.name} for ${dataModel.Meta.name} exhausted its attempt counter"
                        )
                    }
                    attempt++
                    outcome.retryAfterMs?.takeIf { it > 0 }?.let { delay(it) }
                }
            }
        }
    }
}

internal suspend fun IndexedDbByteStore.readStoredModelDefinition(
    modelId: UInt,
    conversionContext: DefinitionsConversionContext,
    storeFormat: Int = StorageFormat.CURRENT,
): RootDataModel<*>? {
    val (modelBytes, dependentBytes, schemaStamp) = getBatch("meta", modelDefinitionKeys(modelId))
    modelBytes ?: return null
    return StoredModelDefinitionBytes(modelBytes, dependentBytes).decode(conversionContext, schemaStamp, storeFormat)
}

private fun modelDefinitionKeys(modelId: UInt) =
    listOf(modelDefinitionMetadataKey(modelId), modelDependentsMetadataKey(modelId), sourceSchemaFormatMetadataKey(modelId))

private suspend fun IndexedDbByteStore.readStartupModelDefinitions(
    modelIds: Set<UInt>,
    context: StoredModelDefinitionsContext,
): Map<UInt, RootDataModel<*>> {
    val batches = modelIds.chunked(StartupMetadataBatchSize).iterator()
    val readIds = mutableSetOf<UInt>()
    var prefetched = emptyMap<UInt, List<ByteArray?>>()
    return loadStoredModelDefinitions(modelIds) { id ->
        if (!readIds.add(id)) {
            readStoredModelDefinition(id, context)
        } else {
            if (id !in prefetched) {
                val batch = batches.next()
                prefetched = batch.zip(getBatch("meta", batch.flatMap(::modelDefinitionKeys)).chunked(3)).toMap()
            }
            val (model, dependents, stamp) = prefetched.getValue(id)
            model?.let { StoredModelDefinitionBytes(it, dependents).decode(context, stamp, StorageFormat.CURRENT) }
        }
    }
}

internal suspend fun IndexedDbByteStore.storeModelDefinition(
    modelId: UInt,
    dataModel: IsRootDataModel,
    completeMigration: Boolean = false,
    completeInitialization: Boolean = false,
    indexesRebuilt: Boolean = false,
) = writeBatch(modelDefinitionPublication(modelId, dataModel, completeMigration, completeInitialization, indexesRebuilt))

private fun modelDefinitionPublication(
    modelId: UInt,
    dataModel: IsRootDataModel,
    completeMigration: Boolean = false,
    completeInitialization: Boolean = false,
    indexesRebuilt: Boolean = false,
): List<IndexedDbWriteOperation> {
    val (modelBytes, dependentsBytes) = encodeStoredModelDefinition(dataModel)
    val operations = mutableListOf<IndexedDbWriteOperation>(
        IndexedDbWriteOperation.Put("meta", modelDefinitionMetadataKey(modelId), modelBytes),
        IndexedDbWriteOperation.Put("meta", sourceSchemaFormatMetadataKey(modelId), StorageFormat.CURRENT.toString().encodeToByteArray()),
    )
    if (dependentsBytes != null) {
        operations += IndexedDbWriteOperation.Put("meta", modelDependentsMetadataKey(modelId), dependentsBytes)
    } else {
        operations += IndexedDbWriteOperation.Delete("meta", modelDependentsMetadataKey(modelId))
    }
    if (completeMigration) {
        operations += IndexedDbWriteOperation.Delete("meta", migrationStateMetadataKey(modelId))
        operations += IndexedDbWriteOperation.Delete("meta", migrationTargetMetadataKey(modelId))
    }
    if (completeInitialization) operations += IndexedDbWriteOperation.Delete("meta", initializationMetadataKey(modelId))
    if (indexesRebuilt) operations += indexPublicationOperations(modelId)
    return operations
}

internal fun indexPublicationOperations(modelId: UInt) = listOf(
    IndexedDbWriteOperation.Put("meta", secondaryIndexCoverageKey(modelId), byteArrayOf(1)),
    IndexedDbWriteOperation.Delete("meta", indexRebuildMetadataKey(modelId)),
)

internal fun initializationMetadataKey(modelId: UInt) = InitializationMetadataPrefix + modelId.toBigEndianBytes()
internal fun indexRebuildMetadataKey(modelId: UInt) = IndexRebuildMetadataPrefix + modelId.toBigEndianBytes()
internal fun secondaryIndexCoverageKey(modelId: UInt) = SecondaryIndexCoveragePrefix + modelId.toBigEndianBytes()

private fun String.compactMetadata() = lineSequence()
    .filter { it.isNotBlank() }
    .joinToString(separator = ", ")

private fun modelDefinitionMetadataKey(modelId: UInt): ByteArray =
    ModelDefinitionMetadataPrefix + modelId.toBigEndianBytes()

private fun modelDependentsMetadataKey(modelId: UInt): ByteArray =
    ModelDependentsMetadataPrefix + modelId.toBigEndianBytes()

internal fun sourceSchemaFormatMetadataKey(modelId: UInt): ByteArray =
    "maryk.storage/source-schema-format:$modelId".encodeToByteArray()

internal fun migrationStateMetadataKey(modelId: UInt): ByteArray =
    MigrationStateMetadataPrefix + modelId.toBigEndianBytes()

private suspend fun IndexedDbByteStore.readMigrationState(modelId: UInt): MigrationState? {
    val bytes = get("meta", migrationStateMetadataKey(modelId)) ?: return null
    return MigrationState.requireFromPersistedBytes(bytes)
}

internal fun migrationTargetMetadataKey(modelId: UInt): ByteArray =
    "maryk.migration/target-schema:$modelId".encodeToByteArray()

private suspend fun IndexedDbByteStore.writeMigrationState(modelId: UInt, state: MigrationState, identity: ByteArray) {
    writeBatch(listOf(
        IndexedDbWriteOperation.Put("meta", migrationStateMetadataKey(modelId), state.toPersistedBytes()),
        IndexedDbWriteOperation.Put("meta", migrationTargetMetadataKey(modelId), identity),
    ))
}

private fun UInt.toBigEndianBytes(): ByteArray = ByteArray(UInt.SIZE_BYTES).also { bytes ->
    bytes[0] = (this shr 24).toByte()
    bytes[1] = (this shr 16).toByte()
    bytes[2] = (this shr 8).toByte()
    bytes[3] = this.toByte()
}

private fun IsRootDataModel.toIndexedDbModelSignature(): String = buildString {
    append(Meta.name)
    append("|version=")
    append(Meta.version)
    append("|key=")
    append(Meta.keyDefinition.referenceStorageByteArray.bytes.toHex())
    append("|minKey=")
    append(Meta.minimumKeyScanByteRange ?: "")
    append("|indexes=")
    append(Meta.indexes.orEmpty().joinToString(separator = ",") { it.indexSignature() })
    append("|properties=")
    append(propertiesSignature(this@toIndexedDbModelSignature))
}

private fun propertiesSignature(dataModel: IsValuesDataModel): String {
    val parts = mutableListOf<String>()
    collectPropertiesSignature(dataModel, null, parts, mutableListOf())
    return parts.joinToString(separator = ",")
}

private fun collectPropertiesSignature(
    dataModel: IsValuesDataModel,
    parentRef: AnyPropertyReference?,
    parts: MutableList<String>,
    modelPath: MutableList<IsValuesDataModel>,
) {
    if (modelPath.any { it === dataModel }) return
    modelPath += dataModel

    try {
        dataModel.forEach { wrapper ->
            val propertyReference = wrapper.ref(parentRef)
            val definition = wrapper.definition
            val sensitive = (wrapper as? IsSensitiveValueDefinitionWrapper<*, *, *, *>)?.sensitive == true
            val unique = (definition as? IsComparableDefinition<*, *>)?.unique == true
            parts += buildString {
                append(propertyReference.toStorageByteArray().toHex())
                append(':')
                append(wrapper.name)
                append(':')
                append(definition::class.simpleName ?: definition.toString())
                append(":required=")
                append(wrapper.required)
                append(":final=")
                append(wrapper.final)
                append(":sensitive=")
                append(sensitive)
                append(":unique=")
                append(unique)
            }

            if (definition is EmbeddedValuesDefinition<*>) {
                collectPropertiesSignature(definition.dataModel, propertyReference, parts, modelPath)
            }
        }
    } finally {
        modelPath.removeAt(modelPath.lastIndex)
    }
}

private fun IsIndexable.indexSignature(): String = when (this) {
    is IsIndexablePropertyReference<*> -> referenceStorageByteArray.bytes.toHex()
    is Multiple -> references.joinToString(separator = "+") { it.referenceStorageByteArray.bytes.toHex() }
    else -> referenceStorageByteArray.bytes.toHex()
}

private fun ByteArray.toHex(): String =
    joinToString(separator = "") { byte -> (byte.toInt() and 0xff).toString(16).padStart(2, '0') }
