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
import maryk.datastore.shared.HistoryBackupAllocations

internal data class RemoteHistoryAllocations(val entries: List<RemoteHistoryAllocation>) {
    constructor(allocations: HistoryBackupAllocations) : this(allocations.flatMap { (version, maxima) ->
        maxima.map { (reference, maximum) -> RemoteHistoryAllocation(version, reference, maximum) }
    })

    companion object : DefinitionModel<RemoteHistoryAllocations>() {
        val entries by list(1u, RemoteHistoryAllocations::entries, default = emptyList(),
            valueDefinition = EmbeddedObjectDefinition(dataModel = { RemoteHistoryAllocation }))
        override fun invoke(values: ObjectValues<RemoteHistoryAllocations, IsObjectDataModel<RemoteHistoryAllocations>>) =
            RemoteHistoryAllocations(entries = values(entries.index))
    }
}

internal data class RemoteHistoryAllocation(val version: ULong, val reference: Bytes, val maximum: Bytes) {
    companion object : DefinitionModel<RemoteHistoryAllocation>() {
        val version by number(1u, RemoteHistoryAllocation::version, UInt64)
        val reference by flexBytes(2u, RemoteHistoryAllocation::reference)
        val maximum by flexBytes(3u, RemoteHistoryAllocation::maximum)

        override fun invoke(values: ObjectValues<RemoteHistoryAllocation, IsObjectDataModel<RemoteHistoryAllocation>>) =
            RemoteHistoryAllocation(values(version.index), values(reference.index), values(maximum.index))
    }
}
