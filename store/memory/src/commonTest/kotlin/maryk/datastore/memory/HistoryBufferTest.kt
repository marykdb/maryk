package maryk.datastore.memory

import maryk.core.clock.HLC
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Key
import maryk.core.query.changes.Change
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.requests.getChanges
import maryk.datastore.memory.processors.recordHistoryChanges
import maryk.datastore.memory.processors.recordHistoryToVersionedChanges
import maryk.datastore.memory.records.DataRecord
import maryk.datastore.memory.records.DataRecordHistoricValues
import maryk.datastore.memory.records.DataRecordValue
import maryk.datastore.memory.records.IsDataRecordValue
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals

private object HistoryFields : RootDataModel<HistoryFields>() {
    val title by string(1u)
    val status by string(2u)
    val author by string(3u)
}

class HistoryBufferTest {
    @Test
    fun singleLifetimeFiltersOnlyFieldsReplacedByRetainedDeltas() {
        val key = Key<HistoryFields>(ByteArray(16))
        fun history(ref: ByteArray, vararg versions: Int) = DataRecordHistoricValues(ref, versions.map {
            DataRecordValue(ref, "v$it", HLC(it.toULong()))
        })
        val record = DataRecord(key, listOf(
            history(HistoryFields.title.ref().toStorageByteArray(), 1, 2, 3, 4),
            history(HistoryFields.status.ref().toStorageByteArray(), 1, 3),
            DataRecordValue(HistoryFields.author.ref().toStorageByteArray(), "author", HLC(1uL)),
        ), HLC(1uL), HLC(5uL), replayWatermarks = listOf(5uL))
        fun changes(limit: UInt, from: ULong = 0uL, to: ULong? = null) =
            HistoryFields.getChanges(key, fromVersion = from, toVersion = to, maxVersions = limit)
                .recordHistoryChanges(listOf(record), keepAllVersions = true)

        val bounded = changes(2u, to = 4uL)
        assertEquals(listOf(1uL, 3uL, 4uL), bounded.map { it.version })
        val creation = bounded.first().changes.filterIsInstance<Change>().single()
        assertEquals("author", creation.referenceValuePairs.single().value)
        assertEquals(bounded.drop(1), changes(2u, from = 2uL, to = 4uL))
        val complete = changes(4u)
        assertEquals((1uL..5uL).toList(), complete.map { it.version })
        assertEquals(3, complete.first().changes.filterIsInstance<Change>().single().referenceValuePairs.size)
        assertEquals(listOf(complete.first(), complete.last()), changes(1u))
    }

    @Test
    fun keyReusePreservesEachCreationAndSharesTheDeltaLimitWithReplay() {
        val ref = SimpleMarykModel.value.ref().toStorageByteArray()
        val key = Key<SimpleMarykModel>(ByteArray(16))
        fun lifetime(first: ULong): DataRecord<SimpleMarykModel> {
            val history = DataRecordHistoricValues(ref, List(10) {
                DataRecordValue(ref, "ha$it", HLC(first + it.toULong()))
            })
            return DataRecord(key, listOf(history), HLC(first), HLC(first + 10uL), replayWatermarks = listOf(first + 10uL))
        }
        val lifetimes = listOf(lifetime(1uL), lifetime(21uL))
        fun versions(limit: UInt) = SimpleMarykModel.recordHistoryToVersionedChanges(
            null, 0uL, null, limit, null, lifetimes, true,
        ).map { it.versionedChange.version }

        assertEquals(listOf(1uL, 21uL, 31uL), versions(1u))
        assertEquals(listOf(1uL, 21uL, 29uL, 30uL, 31uL), versions(3u))
        assertEquals(versions(3u), SimpleMarykModel.getChanges(key, maxVersions = 3u)
            .recordHistoryChanges(lifetimes, keepAllVersions = true).map { it.version })
        assertEquals((1uL..11uL).toList() + (21uL..31uL).toList(), versions(UInt.MAX_VALUE))
    }

    @Test
    fun boundedReadsSkipOldPayloadsAndKeepCreation() {
        val ref = SimpleMarykModel.value.ref().toStorageByteArray()
        for (size in listOf(32, 10_000)) for (limit in listOf(1, 3)) for (cutoff in listOf(null, size / 2)) {
            val end = cutoff ?: size
            // Binary search may inspect timestamps. Only creation, the page and one lookahead
            // have decodable payloads, so walking the entire history fails deterministically.
            val history = DataRecordHistoricValues(ref, List<IsDataRecordValue<String>>(size) {
                val n = it + 1
                if (n == 1 || n in end - limit..end) DataRecordValue(ref, "ha$n", HLC(n.toULong()))
                else object : IsDataRecordValue<String> {
                    override val reference = ref
                    override val version = HLC(n.toULong())
                }
            })
            val record = DataRecord(Key<SimpleMarykModel>(ByteArray(16)), listOf(history), HLC(1uL), HLC(size.toULong()))
            val result = SimpleMarykModel.getChanges(
                record.key, toVersion = cutoff?.toULong(), maxVersions = limit.toUInt(),
            ).recordHistoryChanges(listOf(record), keepAllVersions = true)
            assertEquals(listOf(ObjectCreate), result.first().changes)
            assertEquals(listOf(1uL) + (end - limit + 1..end).map { it.toULong() }, result.map { it.version })
        }
    }
}
