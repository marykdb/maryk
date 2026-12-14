package maryk.datastore.shared

import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.fromChanges
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.exceptions.AlreadyExistsException
import maryk.core.properties.references.IncMapReference
import maryk.core.properties.types.Key
import maryk.core.query.RequestContext
import maryk.core.query.changes.Change
import maryk.core.query.changes.Check
import maryk.core.query.changes.IncMapAddition
import maryk.core.query.changes.IncMapChange
import maryk.core.query.changes.IncMapKeyAdditions
import maryk.core.query.changes.IndexChange
import maryk.core.query.changes.IsChange
import maryk.core.query.changes.MultiTypeChange
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.responses.statuses.IsAddOrChangeResponseStatus
import maryk.core.query.responses.statuses.ValidationFail
import maryk.core.query.responses.updates.InitialChangesUpdate

/** A retained replication watermark is a version without field mutations. */
fun List<VersionedChanges>.withReplayWatermarks(watermarks: List<ULong>): List<VersionedChanges> {
    if (watermarks.isEmpty()) return this
    // History reads normally deliver ascending revisions and newest-first
    // watermarks. Merge them without hashing and re-sorting the full history.
    val revisions = if (isOrderedByVersion { it.version }) this else sortedBy { it.version }
    val marks = when {
        watermarks.isOrderedByVersion { it } -> watermarks
        watermarks.asReversed().isOrderedByVersion { it } -> watermarks.asReversed()
        else -> watermarks.sorted()
    }
    return buildList(revisions.size + marks.size) {
        val iterator = revisions.iterator()
        var revision = if (iterator.hasNext()) iterator.next() else null
        for (mark in marks) {
            while (revision != null && revision.version <= mark) {
                add(revision)
                revision = if (iterator.hasNext()) iterator.next() else null
            }
            if (lastOrNull()?.version != mark) add(VersionedChanges(mark, emptyList()))
        }
        if (revision != null) add(revision)
        while (iterator.hasNext()) add(iterator.next())
    }
}

private inline fun <T> List<T>.isOrderedByVersion(version: (T) -> ULong): Boolean {
    var previous = 0uL
    for (item in this) {
        val current = version(item)
        if (current < previous) return false
        previous = current
    }
    return true
}

/** Replay committed values, rather than rerunning source-side checks or key allocation. */
fun normalizeReplicationChanges(changes: List<IsChange>): List<IsChange> =
    resolveCommittedMapChanges(changes, forReplication = true)

/** Preserve live event metadata and replace allocation commands with their committed additions. */
internal fun resolveLiveMapChanges(changes: List<IsChange>): List<IsChange> =
    if (changes.any { it is IncMapChange }) resolveCommittedMapChanges(changes, forReplication = false) else changes

private fun resolveCommittedMapChanges(changes: List<IsChange>, forReplication: Boolean): List<IsChange> {
    class Pending(val value: IncMapKeyAdditions<out Comparable<Any>, out Any>, var consumed: Boolean = false)
    val pending = changes.filterIsInstance<IncMapAddition>().flatMap { it.additions }.map { Pending(it) }
    val result = mutableListOf<IsChange>()

    @Suppress("UNCHECKED_CAST")
    fun materialize(addition: Pending, values: List<Any>?) {
        val keys = addition.value.addedKeys
            ?: throw RequestException("Replicated incrementing-map additions require resolved keys")
        val items = values ?: addition.value.addedValues
            ?: throw RequestException("Replicated incrementing-map additions require their values")
        if (keys.size != items.size) throw RequestException("Replicated incrementing-map keys and values have different sizes")
        if (keys.size != keys.toSet().size) throw RequestException("Replicated incrementing-map additions contain duplicate keys")
        val reference = addition.value.reference as IncMapReference<Comparable<Any>, Any, IsPropertyContext>
        if (forReplication) {
            for ((index, key) in keys.withIndex()) {
                result += Change(reference.propertyDefinition.valueRef(key, reference) with items[index])
            }
        } else {
            result += IncMapAddition(IncMapKeyAdditions(reference, keys, items))
        }
        addition.consumed = true
    }

    var additionOrdinal = 0
    for (change in changes) when (change) {
        is Check, is IndexChange, is MultiTypeChange -> if (!forReplication) result += change
        is IncMapChange -> for (command in change.valueChanges) {
            if (command.addValues.isNullOrEmpty()) continue
            val addition = pending.firstOrNull { !it.consumed && it.value.reference == command.reference }
                ?: throw RequestException("Replicated incrementing-map changes require resolved source keys")
            // Preserve the command's position relative to other mutations. Its original
            // values also survive transports which derive response values from context.
            materialize(addition, command.addValues)
        }
        is IncMapAddition -> repeat(change.additions.size) {
            val resolved = pending[additionOrdinal++]
            if (!resolved.consumed) materialize(resolved, null)
        }
        else -> result += change
    }
    return result
}

/** Reconstruct committed creation values without source-side checks or key allocation. */
fun <DM : IsRootDataModel> DM.fromReplicationChanges(context: RequestContext?, changes: List<IsChange>) =
    fromChanges(context, changes)


internal fun validateReplicationChangeList(changes: List<IsChange>) {
    if (changes.any { it is IncMapChange || it is IncMapAddition }) {
        normalizeReplicationChanges(changes)
    }
}

internal fun List<IsChange>.replayOrderAtSameVersion(): Int = when {
    ObjectCreate in this -> 2
    (lastOrNull { it is ObjectSoftDeleteChange } as? ObjectSoftDeleteChange)?.isDeleted == true -> 0
    else -> 1
}

/** Apply dependent updates in source-version order and keep statuses aligned with the input. */
suspend fun <DM : IsRootDataModel> InitialChangesUpdate<DM>.replayInVersionOrder(
    apply: suspend (Key<DM>, VersionedChanges) -> IsAddOrChangeResponseStatus<DM>,
): List<IsAddOrChangeResponseStatus<DM>> {
    val events = changes.flatMap { record -> record.changes.map { record.key to it } }
    val statuses = MutableList<IsAddOrChangeResponseStatus<DM>?>(events.size) { null }
    val chronological = events.indices.sortedBy { events[it].second.version }
    var next = 0
    while (next < chronological.size) {
        val start = next++
        val version = events[chronological[start]].second.version
        while (next < chronological.size && events[chronological[next]].second.version == version) next++
        if (next == start + 1) {
            val index = chronological[start]
            val (key, change) = events[index]
            statuses[index] = apply(key, change)
            continue
        }
        val group = chronological.subList(start, next)
        val keys = group.mapTo(mutableSetOf<Key<*>>()) { events[it].first }
        if (keys.size != group.size) {
            for (index in group) {
                val (key, change) = events[index]
                statuses[index] = apply(key, change)
            }
            continue
        }
        // A batch from ScanChanges is ordered by record key, which can place a unique
        // claimant before the existing record releases it.
        val queue = ArrayDeque(group.sortedBy { events[it].second.changes.replayOrderAtSameVersion() })
        val waitingOnOwner = mutableMapOf<Key<*>, MutableList<Int>>()
        while (queue.isNotEmpty()) {
            val index = queue.removeFirst()
            val (key, change) = events[index]
            val status = apply(key, change)
            statuses[index] = status
            val failures = (status as? ValidationFail)?.exceptions
            val blocker = failures?.takeIf { errors ->
                errors.all { it is AlreadyExistsException && it.key != key && it.key in keys }
            }?.firstOrNull() as? AlreadyExistsException
            if (blocker != null) {
                waitingOnOwner.getOrPut(blocker.key) { mutableListOf() }.add(index)
            } else {
                keys.remove(key)
                queue.addAll(waitingOnOwner.remove(key).orEmpty())
            }
        }
        // A cycle leaves the original ValidationFail statuses in their input positions.
    }
    return statuses.map { checkNotNull(it) }
}
