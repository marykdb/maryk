package maryk.datastore.test

import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import maryk.core.clock.HLC
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.orders.descending
import maryk.core.query.pairs.with
import maryk.core.query.requests.change
import maryk.core.query.requests.scan
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.datastore.shared.IsDataStore

/** Keep one subscriber alive across many mailbox lengths, then reopen on the same store. */
suspend fun assertSubscriptionGrowth(
    store: IsDataStore,
    writer: IsDataStore = store,
    observe: suspend (Any) -> Unit = {},
) = coroutineScope {
    val model = ReadGrowthRecord
    val request = model.scan(order = model.position.ref().descending(), limit = 3u)
    repeat(2) { cycle ->
        val events = Channel<IsUpdateResponse<ReadGrowthRecord>>(1)
        val collector = launch {
            try {
                store.executeFlow(request).collect { events.send(it) }
            } finally { events.close() }
        }
        try {
            var image = assertIs<InitialValuesUpdate<ReadGrowthRecord>>(events.receive()).values
            assertEquals(3, image.size)
            assertEquals(store.execute(request).values, image)
            // Advance source time by one week without changing the host clock or transport timers.
            val start = HLC(image.maxOf { it.lastVersion }).toPhysicalUnixTime()
            val weekMillis = 7uL * 24uL * 60uL * 60uL * 1000uL
            repeat(256) { index ->
                val key = image[index % image.size].key
                val value = "live-$cycle-$index-" + "x".repeat(1024)
                val change = Change(model.name.ref() with value)
                val version = if (cycle == 0) {
                    val result = writer.execute(model.change(key.change(change)))
                    assertIs<ChangeSuccess<*>>(result.statuses.single()).version
                } else {
                    val next = HLC(start + weekMillis * (index + 1).toULong() / 256uL, 0u).timestamp
                    writer.processUpdate(UpdateResponse(model, ChangeUpdate(key, next, index % image.size, listOf(change))))
                    next
                }
                val event = events.receive()
                assertEquals(version, event.version)
                image = processUpdateResponse(event, image)
                assertEquals(value, image[index % image.size].values { name })
                observe(event)
            }
            assertEquals(store.execute(request).values, image)
        } finally {
            collector.cancelAndJoin()
            events.cancel()
        }
    }
}
