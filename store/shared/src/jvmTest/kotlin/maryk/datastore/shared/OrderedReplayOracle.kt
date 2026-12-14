package maryk.datastore.shared

import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.pairs.with
import maryk.core.query.requests.getUpdates
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalReason.NotInRange
import maryk.core.query.responses.updates.RemovalReason.SoftDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.datastore.shared.updates.OrderedOpeningMode
import maryk.datastore.shared.updates.OrderedReconnect
import maryk.datastore.shared.updates.QueryCheckpoint
import maryk.datastore.shared.updates.buildPointUpdates
import maryk.datastore.shared.updates.orderedScanOpeningEvents
import kotlin.random.Random

private object OracleRecord : RootDataModel<OracleRecord>() {
    val payload by string(1u)
}

private typealias OracleRow = ValuesWithMetaData<OracleRecord>
private typealias OracleEvent = IsUpdateResponse<OracleRecord>

private data class Trace(val label: String, val input: String)
private val defaultSeeds = listOf(0, 17, 343, 20261129)
private const val TRACES_PER_KIND = 128

fun main(args: Array<String>) {
    val (leanDirectory, seedArgument, fileArgument) = args
    require(seedArgument.isEmpty() || fileArgument.isEmpty()) { "Choose either a seed or an exact trace file" }
    val traces = if (fileArgument.isNotEmpty()) {
        File(fileArgument).readLines().filter(String::isNotBlank).mapIndexed { index, input ->
            Trace("input line ${index + 1}", input)
        }
    } else {
        val seeds = seedArgument.takeIf(String::isNotEmpty)?.let { listOf(it.toInt()) } ?: defaultSeeds
        val generated = seeds.flatMap(::generate)
        if (seedArgument.isEmpty()) generated + unsignedKeyTraces else generated
    }
    require(traces.isNotEmpty()) { "No ordered replay traces supplied" }
    val oracle = runLean(File(leanDirectory), traces)
    check(oracle.size == traces.size) { "Lean returned ${oracle.size} results for ${traces.size} traces" }
    var steps = 0
    for ((trace, result) in traces.zip(oracle)) {
        val expected = result.tokens("/")
        val actual = try {
            kotlinSteps(trace.input)
        } catch (failure: Exception) {
            throw IllegalStateException("Kotlin could not replay ${trace.label}. Exact TSV input:\n${trace.input}", failure)
        }
        val count = maxOf(expected.size, actual.size)
        for (index in 0 until count) {
            val lean = expected.getOrNull(index)
            val kotlin = actual.getOrNull(index)
            check(lean == kotlin) {
                "Ordered replay disagrees at ${trace.label}, step ${index + 1}\n" +
                    "Lean: ${lean ?: "<missing>"}\nKotlin: ${kotlin ?: "<missing>"}\nExact TSV input:\n${trace.input}"
            }
        }
        steps += count
    }
    println("Lean and Kotlin agree on ${traces.size} ordered replay traces and $steps steps.")
}

private fun runLean(directory: File, traces: List<Trace>): List<String> {
    val temp = Files.createTempDirectory("maryk-ordered-replay-oracle").toFile()
    try {
        val input = temp.resolve("traces.tsv")
        val output = temp.resolve("steps.tsv")
        val errors = temp.resolve("lean.stderr")
        input.writeText(traces.joinToString("\n", postfix = "\n") { it.input })
        val process = ProcessBuilder("lake", "env", "lean", "--run", "OrderedReplayOracle.lean")
            .directory(directory).redirectInput(input).redirectOutput(output).redirectError(errors).start()
        try {
            check(process.waitFor(90, TimeUnit.SECONDS)) { "Lean ordered replay oracle timed out" }
            check(process.exitValue() == 0) {
                "Lean ordered replay oracle exited with ${process.exitValue()}\n${errors.readText()}\n${output.readText().takeLast(3000)}"
            }
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                process.waitFor(5, TimeUnit.SECONDS)
            }
        }
        return output.readLines()
    } finally {
        temp.deleteRecursively()
    }
}

private val edgeRevisions = listOf(0uL, 1uL, 2uL, 10uL, 100uL, 1uL shl 63, ULong.MAX_VALUE)

// Keep existing seeds reproducible while exercising the full range of the one-byte key suffix.
private val unsignedKeyTraces = listOf(
    Trace("unsigned reconnect", "R\tscan\t4\tH:1:0,128,255/A:0:0:1:-/A:128:1:1:-/A:255:2:1:-"),
    Trace("unsigned scan", "S\t42\t128:1:4:0:3,255:1:5:0:9\t255:1:6:0:12,127:5:5:0:7\tH:128:8"),
    Trace("unsigned point", "P\t12\t0\t-\t128,255,255\t-\t128:1:2:0:123,255:1:2:1:76"),
)

private fun generate(seed: Int): List<Trace> {
    val random = Random(seed)
    return buildList {
        repeat(TRACES_PER_KIND) { index ->
            add(Trace("seed=$seed case=$index reconnect", random.reconnectInput()))
            add(Trace("seed=$seed case=$index scan opening", random.scanInput()))
            add(Trace("seed=$seed case=$index point opening", random.pointInput()))
        }
    }
}

private fun Random.revision(): ULong =
    if (nextBoolean()) edgeRevisions.random(this) else nextInt(128).toULong()

private fun Random.reconnectInput(): String {
    val mode = if (nextBoolean()) "point" else "scan"
    val minimum = revision()
    val keys = List(nextInt(7)) { nextInt(1, 5) }
    val version = revision()
    val frames = buildList {
        if (nextBoolean()) add("A:1:0:0:-")
        add("H:$version:${joined(keys.map(Int::toString))}")
        if (mode == "point") {
            repeat(nextInt(4)) { add("D:${nextInt(1, 5)}:${revision()}") }
            when (nextInt(5)) {
                0 -> {
                    add("L:1:0:${revision()}")
                    return@buildList
                }
                1 -> if (keys.isNotEmpty()) {
                    add("I:${revision()}:1")
                    return@buildList
                }
            }
            add("I:${revision()}:0")
        }
        for ((index, key) in keys.withIndex()) {
            val envelope = revision()
            val record = if (nextBoolean()) minOf(revision(), envelope).toString() else "-"
            if (nextBoolean()) add("A:9:$index:$envelope:$record")
            if (nextBoolean()) add("A:$key:${index + 1}:$envelope:$record")
            add("A:$key:$index:$envelope:$record")
        }
    }
    val prefix = if (nextInt(4) == 0) frames.take(nextInt(1, frames.size + 1)) else frames
    return listOf("R", mode, minimum.toString(), joined(prefix, "/")).joinToString("\t")
}

private fun Random.rows(keys: List<Int>, limit: ULong): List<String> = keys.map { key ->
    val version = minOf(revision(), limit)
    val first = minOf(revision(), version)
    "$key:$first:$version:${if (nextBoolean()) 1 else 0}:${nextInt(1000)}"
}

private fun Random.scanInput(): String {
    val checkpoint = revision()
    val cachedKeys = List(nextInt(7)) { nextInt(1, 5) }
    val cache = rows(cachedKeys, ULong.MAX_VALUE)
    val target = rows((1..5).shuffled(this).take(nextInt(6)), checkpoint)
    val prior = List(nextInt(5)) {
        val kind = listOf("H", "S", "N").random(this)
        "$kind:${nextInt(1, 6)}:${if (kind == "N") checkpoint else minOf(revision(), checkpoint)}"
    }
    return listOf("S", checkpoint.toString(), joined(cache), joined(target), joined(prior)).joinToString("\t")
}

private fun Random.pointInput(): String {
    val observed = revision()
    val from = revision()
    val to = if (nextBoolean()) maxOf(from, revision()) else null
    val keys = List(nextInt(1, 9)) { nextInt(1, 6) }
    val cache = rows(List(nextInt(7)) { nextInt(1, 6) }, ULong.MAX_VALUE)
    val primary = rows((1..4).shuffled(this).take(nextInt(5)), minOf(observed, to ?: ULong.MAX_VALUE))
    return listOf("P", observed.toString(), from.toString(), to?.toString() ?: "-",
        joined(keys.map(Int::toString)), joined(cache), joined(primary)).joinToString("\t")
}

private fun kotlinSteps(input: String): List<String> {
    val fields = input.split('\t')
    return when (fields[0]) {
        "R" -> reconnectSteps(fields[1], fields[2].toULong(), fields[3].tokens("/"))
        "S" -> {
            val cache = fields[2].tokens().map(::decodeRow)
            val rows = fields[3].tokens().map(::decodeRow)
            val prior = fields[4].tokens().map { encoded ->
                val (tag, key, revision) = encoded.split(':')
                RemovalUpdate(key(key), revision.toULong(), when (tag) {
                    "H" -> HardDelete
                    "S" -> SoftDelete
                    "N" -> NotInRange
                    else -> error("Unknown removal $encoded")
                })
            }
            val events = orderedScanOpeningEvents(cache.map { it.key }, rows, QueryCheckpoint(fields[1].toULong()), prior)
            openingSteps(cache, prior + events)
        }
        "P" -> {
            val keys = fields[4].tokens().map(::key)
            val cache = fields[5].tokens().map(::decodeRow)
            val rows = fields[6].tokens().map(::decodeRow)
            val request = OracleRecord.getUpdates(*keys.toTypedArray(),
                fromVersion = fields[2].toULong(), toVersion = fields[3].optionalRevision())
            openingSteps(cache, request.buildPointUpdates(rows, emptyList(), fields[1].toULong(), liveOpening = true).updates)
        }
        else -> error("Unknown trace kind")
    }
}

private fun reconnectSteps(mode: String, checkpoint: ULong, frames: List<String>): List<String> {
    var state = OrderedReconnect<OracleRecord>(QueryCheckpoint(checkpoint),
        if (mode == "point") OrderedOpeningMode.Point else OrderedOpeningMode.Scan)
    return frames.map { encoded ->
        val input = decodeReconnect(encoded)
        val step = try {
            state.accept(input)
        } catch (_: IllegalStateException) {
            return@map "!"
        }
        val output = step.events.map(::encodeReconnect)
        state = step.state
        val status = if (state.complete) "complete" else "pending"
        "$status|${joined(output, "+")}"
    }
}

private fun openingSteps(initial: List<OracleRow>, events: List<OracleEvent>): List<String> {
    var cache = initial
    return events.mapIndexed { index, event ->
        cache = try {
            processUpdateResponse(event, cache)
        } catch (failure: Exception) {
            throw IllegalStateException("Could not apply opening event ${index + 1}: $event", failure)
        }
        "${encodeOpening(event)}|${joined(cache.map(::encodeRow))}"
    }
}

private fun decodeReconnect(input: String): OracleEvent {
    val f = input.split(':')
    return when (f[0]) {
        "H" -> OrderedKeysUpdate(f[2].tokens().map(::key), f[1].toULong())
        "I" -> InitialValuesUpdate(f[1].toULong(), if (f[2] == "1") listOf(decodeRow("1:0:0:0:0")) else emptyList())
        "D" -> RemovalUpdate(key(f[1]), f[2].toULong(), HardDelete)
        "A" -> AdditionUpdate(key(f[1]), f[3].toULong(), 0uL, f[2].toInt(), false, values("0"), f[4].optionalRevision())
        "L" -> ChangeUpdate(key(f[1]), f[3].toULong(), f[2].toInt(), emptyList())
        else -> error("Unknown reconnect frame $input")
    }
}

private fun encodeReconnect(event: OracleEvent): String = when (event) {
    is InitialValuesUpdate -> {
        if (event.values.isNotEmpty()) check(event.values == listOf(decodeRow("1:0:0:0:0")))
        "I:${event.version}:${if (event.values.isEmpty()) 0 else 1}"
    }
    is AdditionUpdate -> {
        check(event.firstVersion == 0uL && !event.isDeleted && event.values == values("0"))
        "A:${encodeKey(event.key)}:${event.insertionIndex}:${event.version}:${event.recordVersion ?: "-"}"
    }
    is RemovalUpdate -> {
        check(event.reason == HardDelete)
        "D:${encodeKey(event.key)}:${event.version}"
    }
    is ChangeUpdate -> {
        check(event.changes.isEmpty())
        "L:${encodeKey(event.key)}:${event.index}:${event.version}"
    }
    else -> encodeOpening(event)
}

private fun encodeOpening(event: OracleEvent): String = when (event) {
    is OrderedKeysUpdate -> "H:${event.version}:${joined(event.keys.map(::encodeKey))}"
    is InitialValuesUpdate -> {
        check(event.values.isEmpty())
        "I:${event.version}"
    }
    is RemovalUpdate -> {
        val tag = when (event.reason) {
            HardDelete -> "H"
            SoftDelete -> "S"
            NotInRange -> "N"
        }
        "$tag:${encodeKey(event.key)}:${event.version}"
    }
    is AdditionUpdate ->
        "A:${encodeKey(event.key)}:${event.insertionIndex}:${event.version}:${event.recordVersion ?: "-"}:" +
            "${event.firstVersion}:${if (event.isDeleted) 1 else 0}:${event.values { payload }}"
    else -> error("Unexpected opening event $event")
}

private fun decodeRow(input: String): OracleRow {
    val (key, first, version, deleted, payload) = input.split(':')
    return ValuesWithMetaData(key(key), values(payload), first.toULong(), version.toULong(), deleted == "1")
}

private fun encodeRow(row: OracleRow): String =
    "${encodeKey(row.key)}:${row.firstVersion}:${row.lastVersion}:${if (row.isDeleted) 1 else 0}:${row.values { payload }}"

private fun key(value: String): Key<OracleRecord> =
    Key(ByteArray(OracleRecord.Meta.keyByteSize).also { it[it.lastIndex] = value.toUByte().toByte() })

private fun encodeKey(key: Key<OracleRecord>) = key.bytes.last().toUByte().toString()
private fun values(value: String) = OracleRecord.create { payload with value }
private fun String.optionalRevision() = takeUnless { it == "-" }?.toULong()
private fun String.tokens(separator: String = ",") = if (this == "-") emptyList() else split(separator)
private fun joined(values: List<String>, separator: String = ",") =
    if (values.isEmpty()) "-" else values.joinToString(separator)
