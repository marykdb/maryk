package maryk.datastore.remote

import maryk.core.models.DefinitionModel
import maryk.core.models.IsObjectDataModel
import maryk.core.properties.definitions.EmbeddedObjectDefinition
import maryk.core.properties.definitions.flexBytes
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.number
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.numeric.UInt64
import maryk.core.values.ObjectValues

internal data class RemoteRetainedDeletedLifetimes(val entries: List<RemoteRetainedDeletedLifetime>) {
    companion object : DefinitionModel<RemoteRetainedDeletedLifetimes>() {
        val entries by list(1u, RemoteRetainedDeletedLifetimes::entries, default = emptyList(),
            valueDefinition = EmbeddedObjectDefinition(dataModel = { RemoteRetainedDeletedLifetime }))

        override fun invoke(values: ObjectValues<RemoteRetainedDeletedLifetimes, IsObjectDataModel<RemoteRetainedDeletedLifetimes>>) =
            RemoteRetainedDeletedLifetimes(values(entries.index))
    }
}

internal data class RemoteRetainedDeletedLifetime(val key: Bytes, val createdAt: ULong, val deletedAt: ULong) {
    companion object : DefinitionModel<RemoteRetainedDeletedLifetime>() {
        val key by flexBytes(1u, RemoteRetainedDeletedLifetime::key)
        val createdAt by number(2u, RemoteRetainedDeletedLifetime::createdAt, UInt64)
        val deletedAt by number(3u, RemoteRetainedDeletedLifetime::deletedAt, UInt64)

        override fun invoke(values: ObjectValues<RemoteRetainedDeletedLifetime, IsObjectDataModel<RemoteRetainedDeletedLifetime>>) =
            RemoteRetainedDeletedLifetime(values(key.index), values(createdAt.index), values(deletedAt.index))
    }
}
