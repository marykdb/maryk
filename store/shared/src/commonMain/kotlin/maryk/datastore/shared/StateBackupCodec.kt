package maryk.datastore.shared

import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.migration.MigrationStatus
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.properties.definitions.contextual.IsDataModelReference
import maryk.core.protobuf.WriteCache
import maryk.core.query.DefinitionsContext
import maryk.core.query.RequestContext
import maryk.core.query.ValuesWithMetaData

internal fun IsRootDataModel.requireCompatibleStateSource(source: IsRootDataModel) {
    if (this !== source && isMigrationNeeded(source) is MigrationStatus.NeedsMigration) {
        throw RequestException("State backup uses an incompatible definition for `${Meta.name}`")
    }
}

/** The state format uses the existing contextual, portable record encoding. */
internal class StateBackupCodec(private val models: Map<String, IsRootDataModel>) {
    private val references: Map<String, IsDataModelReference<*>> = models.mapValues { DataModelReference(it.value) }
    private val acceptedSources = mutableMapOf<String, IsRootDataModel>()

    private fun context(name: String, model: IsRootDataModel = models.getValue(name)) = RequestContext(
        DefinitionsContext(references.toMutableMap().also {
            if (model !== models.getValue(name)) it[name] = DataModelReference(model)
        }), model,
    ).also { it.rejectUnknownProtoBufFields = true }

    fun encode(name: String, record: ValuesWithMetaData<IsRootDataModel>, remaining: Int): ByteArray =
        serialize(name, record, remaining).also { bytes ->
            if (record.values.dataModel !== models.getValue(name)) decodeFrom(name, record.values.dataModel, bytes)
        }

    /** A single decode both validates the source and detaches mutable record values. */
    fun detach(name: String, record: ValuesWithMetaData<IsRootDataModel>, remaining: Int): Pair<ByteArray, ValuesWithMetaData<IsRootDataModel>> {
        val bytes = serialize(name, record, remaining)
        return bytes to decodeFrom(name, record.values.dataModel, bytes)
    }

    private fun serialize(name: String, record: ValuesWithMetaData<IsRootDataModel>, remaining: Int): ByteArray {
        val model = models.getValue(name)
        if (record.key.size != model.Meta.keyByteSize || record.values.dataModel.Meta.name != name ||
            record.values.dataModel.Meta.version.major != model.Meta.version.major
        ) {
            throw RequestException("State backup record does not match its declared model")
        }
        // Values can originate from independently decoded remote definitions. Their enum objects
        // belong to that schema instance; encode through it, then validate against the recipient.
        val context = context(name, record.values.dataModel)
        val cache = WriteCache()
        val size = ValuesWithMetaData.Serializer.calculateObjectProtoBufLength(record, cache, context)
        if (size < 0 || size > remaining) throw RequestException("Serialized state backup exceeds chunk byte limit")
        var index = 0
        return ByteArray(size).also { bytes ->
            ValuesWithMetaData.Serializer.writeObjectProtoBuf(record, cache, { bytes[index++] = it }, context)
        }
    }

    private fun decodeFrom(name: String, source: IsRootDataModel, bytes: ByteArray): ValuesWithMetaData<IsRootDataModel> {
        val record = decode(name, bytes)
        val model = models.getValue(name)
        if (source !== model && acceptedSources[name] !== source) {
            model.requireCompatibleStateSource(source)
            acceptedSources[name] = source
        }
        return record
    }

    fun decode(name: String, bytes: ByteArray): ValuesWithMetaData<IsRootDataModel> = decode(name, bytes, 0, bytes.size)

    @Suppress("UNCHECKED_CAST")
    fun decode(name: String, bytes: ByteArray, offset: Int, length: Int): ValuesWithMetaData<IsRootDataModel> {
        var index = offset
        val end = offset + length
        val record = ValuesWithMetaData.Serializer.readProtoBuf(length, {
            if (index >= end) throw RequestException("Truncated state backup record")
            bytes[index++]
        }, context(name)).toDataObject() as ValuesWithMetaData<IsRootDataModel>
        if (index != end) throw RequestException("State backup record contains trailing bytes")
        val model = models.getValue(name)
        if (record.key.size != model.Meta.keyByteSize || record.values.dataModel !== model) {
            throw RequestException("Decoded state backup record does not match its declared model")
        }
        return record
    }
}
