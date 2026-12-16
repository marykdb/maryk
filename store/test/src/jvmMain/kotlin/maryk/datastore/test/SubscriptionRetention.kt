package maryk.datastore.test

import java.lang.management.BufferPoolMXBean
import java.lang.management.ManagementFactory
import java.lang.ref.WeakReference
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import maryk.datastore.shared.IsDataStore

private suspend fun collectReleasedEvents() {
    val marker = WeakReference(Any())
    repeat(8) {
        System.gc()
        delay(10)
        if (marker.get() == null) return
    }
    error("Subscription retention checks require explicit garbage collection")
}

suspend fun assertSubscriptionRetention(store: IsDataStore) = withTimeout(120_000L) {
    val events = mutableListOf<WeakReference<Any>>()
    val direct = ManagementFactory.getPlatformMXBeans(BufferPoolMXBean::class.java).single { it.name == "direct" }
    val start = direct.memoryUsed.also { check(it >= 0) }
    val samples = mutableListOf<Long>()
    assertSubscriptionGrowth(store) { event ->
        events += WeakReference(event)
        if (events.size % 128 == 0) {
            collectReleasedEvents()
            samples += direct.memoryUsed
            val retained = events.count { it.get() != null }
            assertTrue(retained <= 8, "Subscription retained $retained of ${events.size} delivered updates")
        }
    }
    collectReleasedEvents()
    val retained = events.count { it.get() != null }
    assertTrue(retained <= 2, "Cancelled subscriptions retained $retained updates")
    samples += direct.memoryUsed
    println("Direct buffer bytes before, during and after subscription: $start, $samples")
    assertTrue(samples.all { it >= 0 && it - start < 16L * 1024 * 1024 }, "Direct buffer growth from $start to $samples")
}
