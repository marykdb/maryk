package maryk.datastore.memory

import kotlinx.coroutines.test.runTest
import kotlinx.datetime.TimeZone.Companion.UTC
import kotlinx.datetime.toLocalDateTime
import maryk.core.models.RootDataModel
import maryk.core.protobuf.WriteCache
import maryk.core.properties.definitions.dateTime
import maryk.core.properties.types.TimePrecision
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.get
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ValidationFail
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

class MillisecondDateTimeRangeTest {
    @Test
    fun addAndChangeRespectTheProtobufRange() = runTest {
        val model = MillisecondRecord
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to model))
        try {
            val first = Instant.fromEpochMilliseconds(Long.MIN_VALUE)
            val last = Instant.fromEpochMilliseconds(Long.MAX_VALUE)
            for ((boundary, outside) in listOf(first to first - 1.milliseconds, last to last + 1.milliseconds)) {
                val valid = boundary.toLocalDateTime(UTC)
                val invalid = outside.toLocalDateTime(UTC)
                assertIs<ValidationFail<MillisecondRecord>>(
                    store.execute(model.add(model.create { timestamp with invalid })).statuses.single(),
                )
                val added = assertIs<AddSuccess<MillisecondRecord>>(
                    store.execute(model.add(model.create { timestamp with valid })).statuses.single(),
                )
                assertIs<ValidationFail<MillisecondRecord>>(
                    store.execute(model.change(added.key.change(Change(model.timestamp.ref() with invalid)))).statuses.single(),
                )
                val record = store.execute(model.get(added.key)).values.single()
                assertEquals(valid, record.values[model.timestamp.ref()])
                assertEquals(added.version, record.lastVersion)
                val definition = model.timestamp.definition
                val bytes = mutableListOf<Byte>()
                definition.writeTransportBytes(valid, WriteCache(), bytes::add, null)
                assertEquals(definition.calculateTransportByteLength(valid), bytes.size)
                var offset = 0
                assertEquals(valid, definition.readTransportBytes(bytes.size, { bytes[offset++] }, null, null))
                assertEquals(bytes.size, offset)
            }
        } finally {
            store.close()
        }
    }
}

private object MillisecondRecord : RootDataModel<MillisecondRecord>() {
    val timestamp by dateTime(1u, precision = TimePrecision.MILLIS)
}
