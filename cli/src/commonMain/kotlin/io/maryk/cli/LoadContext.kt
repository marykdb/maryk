package io.maryk.cli

import maryk.core.query.createRequestContext
import kotlinx.coroutines.runBlocking
import maryk.core.models.IsRootDataModel
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.IsSimpleValueDefinition
import maryk.core.properties.definitions.IsSerializablePropertyDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.wrapper.IsValueDefinitionWrapper
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.references.IsPropertyReferenceWithParent
import maryk.core.properties.references.TypedValueReference
import maryk.core.properties.types.Key
import maryk.core.properties.types.TypedValue
import maryk.core.query.RequestContext
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.Change
import maryk.core.query.changes.IsChange
import maryk.core.query.changes.change
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DoesNotExist
import maryk.core.query.responses.statuses.ServerFail
import maryk.core.query.responses.statuses.ValidationFail
import maryk.core.values.Values
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.rethrowIfFatal
import maryk.datastore.shared.runCatchingNonFatal

data class ApplyResult(
    val message: String,
    val success: Boolean,
)

sealed class RefreshResult {
    data class Success(
        val lines: List<String>,
        val saveContext: SaveContext,
    ) : RefreshResult()

    data class Error(
        val message: String,
    ) : RefreshResult()
}

data class LoadContext(
    val label: String,
    val dataModel: IsRootDataModel,
    val key: Key<IsRootDataModel>,
    val dataStore: IsDataStore,
    val includeDeleted: Boolean = false,
) {
    private var displayedVersion: ULong? = null
    private var displayedExport: RecordExport? = null
    internal val canSaveDisplayedRecord: Boolean get() = displayedExport != null

    internal fun withDisplayedVersion(version: ULong): LoadContext = apply {
        displayedVersion = version
    }

    internal fun displayRecord(
        values: ValuesWithMetaData<IsRootDataModel>,
        keyToken: String = key.toString(),
        toVersion: ULong? = null,
    ): List<String> {
        val export = RecordExport(dataModel, values)
        val lines = export.displayLines(keyToken, toVersion, preview = true)
        displayedVersion = values.lastVersion
        displayedExport = export
        return lines
    }

    internal fun refreshDisplayedRecord(toVersion: ULong? = null): Result<List<String>> = runCatchingNonFatal {
        displayedExport = null
        val record = readRecord(toVersion) ?: error(missingRecordMessage())
        displayRecord(record, toVersion = toVersion)
    }

    internal fun saveDisplayedRecord(options: SaveOptions, toVersion: ULong?): String {
        val export = checkNotNull(displayedExport) { "Record export is unavailable. Reopen the record to save it." }
        return export.save(exportFileStem(toVersion), options)
    }

    internal fun deleteContext() = DeleteContext(label) { hardDelete -> delete(hardDelete) }

    internal fun delete(hardDelete: Boolean, ifVersion: ULong? = null): DeleteResult {
        val request = dataModel.delete(key, hardDelete = hardDelete, lastVersion = ifVersion ?: displayedVersion)
        val response = runBlocking { dataStore.execute(request) }
        return formatDeleteResult(response, label, hardDelete)
    }

    fun load(
        path: String,
        format: SaveFormat,
        ifVersion: ULong? = null,
        useMeta: Boolean = false,
    ): String {
        return loadResult(path, format, ifVersion, useMeta).message
    }

    fun loadResult(
        path: String,
        format: SaveFormat,
        ifVersion: ULong? = null,
        useMeta: Boolean = false,
    ): ApplyResult = loadResult(path, format, ifVersion, useMeta, legacyProtoSchemaPath = null)

    internal fun loadResult(
        path: String,
        format: SaveFormat,
        ifVersion: ULong?,
        useMeta: Boolean,
        legacyProtoSchemaPath: String?,
    ): ApplyResult {
        if (format == SaveFormat.KOTLIN) {
            return ApplyResult("Kotlin input is not supported.", success = false)
        }

        val loaded = try {
            readRecordValues(dataModel, path, format, useMeta, legacyProtoSchemaPath, rejectNullJsonFields = true)
        } catch (e: Throwable) {
            e.rethrowIfFatal()
            return ApplyResult(
                "Load failed: ${e.message ?: e::class.simpleName}",
                success = false,
            )
        }

        val meta = loaded.meta
        if (meta != null && meta.key != key) {
            return ApplyResult(
                "Load failed: metadata key does not match current record.",
                success = false,
            )
        }

        var guardVersion = ifVersion ?: meta?.lastVersion ?: displayedVersion
        val values = loaded.values
        var changes = values.toChanges().toList()
        if (changes.isEmpty()) {
            return ApplyResult("No data loaded from $path.", success = false)
        }

        if (changes.any { change ->
                change is Change && change.referenceValuePairs.any {
                    (it.reference as? IsPropertyReferenceWithParent<*, *, *, *>)?.parentReference != null
                }
            }
        ) {
            val current = readRecord(toVersion = null)
                ?: return ApplyResult("Load failed: ${missingRecordMessage()}", success = false)
            if (guardVersion != null && guardVersion != current.lastVersion) {
                return ApplyResult(
                    "Load failed: $label changed since it was read (expected version $guardVersion, current version ${current.lastVersion}).",
                    success = false,
                )
            }
            // The parents chosen for this patch must still exist in the same revision when it is applied.
            guardVersion = current.lastVersion
            changes = changes.map { if (it is Change) it.prepareNestedLoad(values, current.values) else it }
        }

        return applyChangesResult(
            changes = changes,
            ifVersion = guardVersion,
            action = "Loaded",
            target = path,
        )
    }

    fun resolveReference(path: String): IsPropertyReference<*, IsPropertyDefinition<*>, *> {
        val context = createRequestContext()
        return dataModel.getPropertyReferenceByName(path, context)
    }

    fun parseValueForReference(
        reference: IsPropertyReference<*, IsPropertyDefinition<*>, *>,
        rawValue: String,
    ): Any {
        return parseValueForDefinition(reference.propertyDefinition, rawValue, reference)
    }

    fun parseValueForDefinition(
        definition: IsPropertyDefinition<*>,
        rawValue: String,
        reference: IsPropertyReference<*, IsPropertyDefinition<*>, *>? = null,
    ): Any {
        val baseDefinition = when (definition) {
            is IsValueDefinitionWrapper<*, *, *, *> -> definition.definition
            else -> definition
        }
        if (baseDefinition is StringDefinition) {
            return rawValue
        }

        @Suppress("UNCHECKED_CAST")
        val serializable = definition as? IsSerializablePropertyDefinition<Any, IsPropertyContext>
            ?: throw IllegalArgumentException("Property is not a serializable value.")

        val context = createRequestContext(reference).also { it.requireKnownJsonFields = true }
        val trimmed = rawValue.trim()
        val allowSimpleFallback = baseDefinition is IsSimpleValueDefinition<*, *> &&
            trimmed.isNotEmpty() &&
            trimmed.first() != '{' &&
            trimmed.first() != '['

        return parseStructuredInput {
            val reader = singleYamlDocumentReader(rawValue, "value")
            val value = try {
                reader.nextToken()
                serializable.readJson(reader, context)
            } catch (e: Throwable) {
                e.rethrowIfFatal()
                if (allowSimpleFallback) {
                    @Suppress("UNCHECKED_CAST")
                    val simple = baseDefinition as IsSimpleValueDefinition<Any, IsPropertyContext>
                    return@parseStructuredInput simple.fromString(rawValue, context)
                }
                throw e
            }
            ensureJsonInputEnded(reader)
            value
        }
    }

    fun applyChangesResult(
        changes: List<IsChange>,
        ifVersion: ULong? = null,
        action: String = "Updated",
        target: String? = null,
    ): ApplyResult {
        if (changes.isEmpty()) {
            return ApplyResult("No changes to apply.", success = false)
        }

        val request = dataModel.change(key.change(*changes.toTypedArray(), lastVersion = ifVersion ?: displayedVersion))
        val response = runBlocking { dataStore.execute(request) }
        return formatStatus(action, target, response)
    }

    internal fun readRecord(toVersion: ULong?): ValuesWithMetaData<IsRootDataModel>? = runBlocking {
        dataStore.execute(dataModel.get(key, toVersion = toVersion, filterSoftDeleted = !includeDeleted))
    }.values.firstOrNull()

    fun refreshView(): RefreshResult {
        val valuesWithMetaData = try {
            readRecord(toVersion = null)
        } catch (e: Throwable) {
            e.rethrowIfFatal()
            return RefreshResult.Error("View refresh failed: ${e.message ?: e::class.simpleName}")
        } ?: return RefreshResult.Error(missingRecordMessage())

        val keyToken = key.toString()
        val export = RecordExport(dataModel, valuesWithMetaData)
        val saveContext = export.saveContext(keyToken)
        val lines = export.displayLines(
            keyToken = keyToken,
            yaml = saveContext.dataYaml,
        )

        displayedVersion = valuesWithMetaData.lastVersion
        displayedExport = export
        return RefreshResult.Success(lines, saveContext)
    }

    private fun missingRecordMessage() = "No data found for key $key in ${dataModel.Meta.name}."

    private fun createRequestContext(
        reference: IsPropertyReference<*, IsPropertyDefinition<*>, *>? = null,
    ): RequestContext {
        return dataModel.createRequestContext().also {
            @Suppress("UNCHECKED_CAST")
            it.reference = reference as? IsPropertyReference<*, IsSerializablePropertyDefinition<*, *>, *>
        }
    }

    private fun formatStatus(
        action: String,
        target: String?,
        response: ChangeResponse<IsRootDataModel>,
    ): ApplyResult {
        val failureAction = when (action) {
            "Loaded" -> "Load"
            "Restored" -> "Restore"
            "Updated" -> "Update"
            else -> action
        }
        val status = response.statuses.firstOrNull()
            ?: return ApplyResult("$failureAction failed: no response status for $label.", success = false)
        val targetLabel = target?.let { " from $it" }.orEmpty()
        return when (status) {
            is ChangeSuccess -> ApplyResult(
                "$action $label$targetLabel (version ${status.version}).",
                success = true,
            )
            is DoesNotExist -> ApplyResult(
                "$failureAction failed: $label does not exist.",
                success = false,
            )
            is ValidationFail -> {
                val details = status.exceptions.joinToString(separator = "; ") { exception ->
                    exception.message ?: exception.toString()
                }
                ApplyResult("$failureAction failed: $details", success = false)
            }
            is ServerFail -> ApplyResult("$failureAction failed: ${status.reason}", success = false)
            else -> ApplyResult("$failureAction failed: ${status.statusType}", success = false)
        }
    }
}

private fun Change.prepareNestedLoad(incoming: Values<IsRootDataModel>, current: Values<IsRootDataModel>): Change {
    val pairs = referenceValuePairs.map { pair ->
        // A whole typed branch is written through its multi type property, including scalar branches.
        val typedParent = (pair.reference as? TypedValueReference<*, *, *>)?.parentReference
        val path = pair.reference.unwrap()
        for (index in 0 until path.lastIndex) {
            val parent = path[index]
            val newValue = incoming[parent] ?: continue
            val oldValue = current[parent]
            val switchesType = newValue is TypedValue<*, *> && oldValue is TypedValue<*, *> && newValue.type != oldValue.type
            if (parent == typedParent || oldValue == null || switchesType) {
                return@map createReferencePair(parent, newValue)
            }
        }
        pair
    }.distinctBy { it.reference }
    return Change(*pairs.toTypedArray())
}
