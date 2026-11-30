package maryk.datastore.shared

import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.pairs.with
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.RemovalReason
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.datastore.shared.updates.OrderedOpeningMode
import maryk.datastore.shared.updates.OrderedReconnect
import maryk.datastore.shared.updates.QueryCheckpoint
import maryk.datastore.shared.updates.appendOrderedOpeningSnapshots
import maryk.datastore.shared.updates.orderedDeparture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

private object LeanOpeningRecord : RootDataModel<LeanOpeningRecord>() {
    val payload by string(1u)
}

class LeanOrderedOpeningKernelConformanceTest {
    @Test
    fun openingEventsMatchLeanVectors() {
        val vectors = checkNotNull(javaClass.getResourceAsStream("/lean/ordered-opening-kernel.tsv"))
            .bufferedReader().use { it.readLines() }
        assertEquals("checkpoint\tcached\trows\tprior\texpected", vectors.first())
        assertEquals(323, vectors.size - 1)
        for (vector in vectors.drop(1)) {
            val (checkpoint, cached, rows, prior, expected) = vector.split('\t')
            val updates = prior.entries().mapTo(mutableListOf(), ::event)
            updates.appendOrderedOpeningSnapshots(cached.entries().map(::key), rows.entries().map(::row), checkpoint.toULong())
            assertEquals(expected.entries().map(::event), updates, vector)
        }
    }

    @Test
    fun orderedDeparturePreservesDeletionEvidence() {
        val key = key("1")
        val checkpoint = QueryCheckpoint(20uL)
        assertEquals(RemovalUpdate(key, 6uL, RemovalReason.HardDelete), key.orderedDeparture(checkpoint, 6uL, 7uL))
        assertEquals(RemovalUpdate(key, 7uL, RemovalReason.SoftDelete), key.orderedDeparture(checkpoint, null, 7uL))
        assertEquals(RemovalUpdate(key, 20uL, RemovalReason.NotInRange), key.orderedDeparture(checkpoint, null, null))
    }

    @Test
    fun reconnectTransitionsMatchLeanVectors() {
        val vectors = checkNotNull(javaClass.getResourceAsStream("/lean/ordered-reconnect-kernel.tsv"))
            .bufferedReader().use { it.readLines() }
        assertEquals("mode\tcheckpoint\tinput\tsteps", vectors.first())
        assertEquals(92, vectors.size - 1)
        for (vector in vectors.drop(1)) {
            val (mode, checkpoint, input, steps) = vector.split('\t')
            val openingMode = if (mode == "point") OrderedOpeningMode.Point else OrderedOpeningMode.Scan
            var state = OrderedReconnect<LeanOpeningRecord>(QueryCheckpoint(checkpoint.toULong()), openingMode)
            val expectedSteps = steps.split('/')
            val frames = input.split('/')
            assertEquals(frames.size, expectedSteps.size, vector)
            for ((frame, expected) in frames.zip(expectedSteps)) {
                val event = reconnectEvent(frame)
                if (expected == "!") {
                    assertFailsWith<IllegalStateException>(vector) { state.accept(event) }
                    continue
                }
                val (status, events) = expected.split('|')
                val step = state.accept(event)
                assertEquals(events.split('+').map(::reconnectEvent), step.events, vector)
                assertEquals(status == "complete", step.state.complete, vector)
                state = step.state
            }
        }
    }

    private fun reconnectEvent(encoded: String): IsUpdateResponse<LeanOpeningRecord> {
        val fields = encoded.split(':')
        return when (fields[0]) {
            "H" -> OrderedKeysUpdate(fields[2].split(',').filter(String::isNotEmpty).map(::key), fields[1].toULong())
            "I" -> InitialValuesUpdate(fields[1].toULong(), if (fields[2] == "1") listOf(row("1:0:0:0:row")) else emptyList())
            "D" -> RemovalUpdate(key(fields[1]), fields[2].toULong(), RemovalReason.HardDelete)
            "A" -> AdditionUpdate(
                key = key(fields[1]), insertionIndex = fields[2].toInt(), version = fields[3].toULong(),
                recordVersion = fields[4].takeUnless { it == "-" }?.toULong(), firstVersion = 0uL,
                values = values("row"), isDeleted = false,
            )
            "L" -> ChangeUpdate(key(fields[1]), fields[3].toULong(), fields[2].toInt(), emptyList())
            else -> error("Unknown reconnect event $encoded")
        }
    }

    private fun String.entries(): List<String> = if (this == "-") emptyList() else split(',')

    private fun key(value: String): Key<LeanOpeningRecord> =
        Key(ByteArray(LeanOpeningRecord.Meta.keyByteSize).also { it[it.lastIndex] = value.toByte() })

    private fun values(value: String) = LeanOpeningRecord.create { payload with value }

    private fun row(encoded: String): ValuesWithMetaData<LeanOpeningRecord> {
        val (key, lifetime, revision, deleted, payload) = encoded.split(':')
        return ValuesWithMetaData(key(key), values(payload), lifetime.toULong(), revision.toULong(), deleted == "1")
    }

    private fun event(encoded: String): IsUpdateResponse<LeanOpeningRecord> {
        val fields = encoded.split(':')
        val (tag, key, checkpoint) = fields
        return when (tag) {
            "A" -> AdditionUpdate(
                key = key(key),
                version = checkpoint.toULong(),
                firstVersion = fields[3].toULong(),
                recordVersion = fields[4].takeUnless { it == "-" }?.toULong(),
                insertionIndex = fields[5].toInt(),
                isDeleted = fields[6] == "1",
                values = values(fields[7]),
            )
            "N" -> RemovalUpdate(key(key), checkpoint.toULong(), RemovalReason.NotInRange)
            "S" -> RemovalUpdate(key(key), checkpoint.toULong(), RemovalReason.SoftDelete)
            "H" -> RemovalUpdate(key(key), checkpoint.toULong(), RemovalReason.HardDelete)
            else -> error("Unknown event $encoded")
        }
    }
}
