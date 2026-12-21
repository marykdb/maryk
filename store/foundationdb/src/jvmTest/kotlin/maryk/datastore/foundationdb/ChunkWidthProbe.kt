package maryk.datastore.foundationdb

import java.io.File
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.random.Random
import kotlin.time.TimeSource
import kotlin.uuid.Uuid
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import maryk.core.models.RootDataModel
import maryk.core.models.graph
import maryk.core.properties.definitions.flexBytes
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Bytes
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess

private object ProbeField : RootDataModel<ProbeField>() {
    val label by string(1u)
    val data by flexBytes(2u, required = false)
}

private val labelSelection = ProbeField.graph { listOf(label) }
private val widths = listOf(10_000, 16_384, 32_768, 65_536, 81_920, 98_304)
private val sizes = listOf(120_000, 250_000, 786_432)
private const val cycles = 4
private const val maxClients = 4

/** Rotate the first candidate in every block. Each width runs in each position exactly once. */
internal suspend fun runChunkWidthProbe(cluster: File) {
    val rates = widths.associateWith { mutableListOf<Double>() }
    for (history in listOf(false, true)) {
        val stores = mutableListOf<FoundationDBDataStore>()
        try {
            val root = listOf("maryk", "chunk-widths", Uuid.random().toString())
            repeat(maxClients) {
                stores += FoundationDBDataStore.open(
                    fdbClusterFilePath = cluster.path, directoryPath = root,
                    dataModelsById = mapOf(1u to ProbeField),
                    keepAllVersions = history, keepUpdateHistoryIndex = history,
                    transactionConfiguration = FoundationDBTransactionConfiguration(),
                    executionConfiguration = FoundationDBExecutionConfiguration(),
                )
            }
            val observations = mutableMapOf<Scenario, MutableList<Batch>>()
            for (round in -1 until widths.size) {
                for (clients in listOf(1, maxClients)) for (size in sizes) {
                    // Same non-compressible values on every width. Generate outside the timed section.
                    val random = Random(size + round * 101 + clients)
                    val data = List(cycles) { Bytes(random.nextBytes(size)) }
                    for (position in widths.indices) {
                        val width = widths[(position + maxOf(round, 0)) % widths.size]
                        val scenario = Scenario(clients, size, width)
                        val batch = runBatch(stores.take(clients), width, data)
                        if (round >= 0) observations.getOrPut(scenario) { mutableListOf() } += batch
                    }
                }
                println("chunk probe history=$history round=$round completed")
            }
            for ((scenario, batches) in observations) {
                rates.getValue(scenario.width) += scenario.report(history, batches)
            }
        } finally {
            stores.asReversed().forEach { it.close() }
        }
    }
    // Balance workloads equally even though four clients complete more cycles per batch.
    for ((width, results) in rates) {
        check(results.size == 2 * 2 * sizes.size)
        val mean = exp(results.map { ln(it) }.average())
        println("width_summary width=$width geomean_cycles_s=" + String.format(Locale.ROOT, "%.2f", mean))
    }
}

private data class Sample(val write: Long, val read: Long, val projection: Long)
private data class Batch(val elapsed: Long, val samples: List<Sample>)
private data class Scenario(val clients: Int, val size: Int, val width: Int) {
    fun report(history: Boolean, batches: List<Batch>): Double {
        val samples = batches.flatMap { it.samples }
        fun percentiles(name: String, field: (Sample) -> Long): String {
            val sorted = samples.map(field).sorted()
            fun at(p: Int) = sorted[(sorted.size * p + 99) / 100 - 1]
            return "${name}_p50_us=${at(50)} ${name}_p95_us=${at(95)}"
        }
        val rate = samples.size * 1_000_000.0 / batches.sumOf { it.elapsed }
        val blocks = batches.joinToString(",") { it.elapsed.toString() }
        println("width_probe history=$history clients=$clients bytes=$size width=$width n=${samples.size} " +
            "cycles_s=$rate ${percentiles("write", Sample::write)} ${percentiles("get", Sample::read)} " +
            "${percentiles("project", Sample::projection)} block_us=$blocks")
        return rate
    }
}

private suspend fun runBatch(stores: List<FoundationDBDataStore>, width: Int, data: List<Bytes>): Batch = coroutineScope {
    val model = ProbeField
    // Reconfigure only between batches with no outstanding requests. Each client owns a separate key.
    val keys = stores.map { store ->
        store.executionConfiguration.fieldChunkBytes = width
        val response = store.execute(model.add(model.create { label with "probe" }))
        (response.statuses.single() as AddSuccess<ProbeField>).key
    }
    val start = TimeSource.Monotonic.markNow()
    val samples = stores.mapIndexed { i, store ->
        async(Dispatchers.Default) {
            val key = keys[i]
            val full = model.get(key)
            val selected = model.get(key, select = labelSelection)
            data.map { expected ->
                val change = model.change(key.change(Change(model.data.ref() with expected)))
                val write = TimeSource.Monotonic.markNow()
                val changed = store.execute(change)
                val writeMicros = write.elapsedNow().inWholeMicroseconds
                check(changed.statuses.single() is ChangeSuccess<*>) { "width=$width change: ${changed.statuses.single()}" }
                val read = TimeSource.Monotonic.markNow()
                val row = store.execute(full).values.single()
                val readMicros = read.elapsedNow().inWholeMicroseconds
                check(row.values { this.data } == expected)
                val projection = TimeSource.Monotonic.markNow()
                val projected = store.execute(selected).values.single()
                val projectionMicros = projection.elapsedNow().inWholeMicroseconds
                check(projected.values { label } == "probe" && projected.values { this.data } == null)
                Sample(writeMicros, readMicros, projectionMicros)
            }
        }
    }.awaitAll().flatten()
    val timed = Batch(start.elapsedNow().inWholeMicroseconds, samples)
    for ((i, key) in keys.withIndex()) {
        val status = stores[i].execute(model.delete(key, hardDelete = true)).statuses.single()
        check(status is DeleteSuccess<*>) { "width=$width size=${data.first().bytes.size} delete: $status" }
    }
    timed
}
