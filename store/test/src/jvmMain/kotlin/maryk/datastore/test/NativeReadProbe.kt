package maryk.datastore.test

import java.io.File
import java.lang.management.ManagementFactory
import javax.management.ObjectName
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.delay
import maryk.core.query.requests.add
import maryk.core.query.requests.scan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.datastore.shared.IsDataStore

fun residentKiB(pid: Long, executable: String): Long {
    val status = File("/proc/$pid/status")
    if (status.isFile) {
        val fields = status.readLines().associate { it.substringBefore(':') to it.substringAfter(':').trim() }
        check(fields["Name"] == executable)
        return fields.getValue("VmRSS").substringBefore(' ').toLong().also { check(it > 0) }
    }
    val process = ProcessBuilder("ps", "-p", pid.toString(), "-o", "rss=", "-o", "comm=").start()
    val row = process.inputStream.bufferedReader().use { it.readText().trim() }
    check(process.waitFor() == 0 && row.endsWith(executable)) { "Expected $executable at $pid, got $row" }
    return row.takeWhile { it.isDigit() }.toLong().also { check(it > 0) }
}

private fun nativeCommittedKiB(): Long {
    val report = ManagementFactory.getPlatformMBeanServer().invoke(
        ObjectName("com.sun.management:type=DiagnosticCommand"), "vmNativeMemory",
        arrayOf(arrayOf("summary", "scale=KB")), arrayOf("[Ljava.lang.String;"),
    ) as String
    fun committed(label: String) = report.lineSequence().first { label in it }
        .substringAfter("committed=").substringBefore("KB").toLong()
    return committed("Total:") - committed("Java Heap (")
}

suspend fun seedNativeReads(store: IsDataStore) {
    val model = ReadGrowthRecord
    val rows = Array(32) { index ->
        model.create { name with "x".repeat(32768); position with index.toString() }
    }
    store.execute(model.add(*rows)).statuses.forEach { assertIs<AddSuccess<*>>(it) }
}

/** Run in a separate HotSpot process with fixed, pre-touched heap and NMT enabled. */
suspend fun checkNativeReads(store: IsDataStore, serverPids: List<Long> = emptyList()) {
    val request = ReadGrowthRecord.scan(allowTableScan = true, limit = 32u)
    val samples = List(24) {
        repeat(24) {
            val result = store.execute(request)
            assertEquals(32, result.values.size)
            assertEquals(29, result.values.count { it.values { name }?.length == 32768 })
        }
        System.gc()
        delay(100)
        serverPids.map { residentKiB(it, "fdbserver") } +
            listOf(residentKiB(ProcessHandle.current().pid(), "java"), nativeCommittedKiB())
    }
    println("KiB per round [${serverPids.size} server RSS values, client RSS, HotSpot native committed]: $samples")
    for (i in samples.first().indices) {
        val peakGrowth = samples.drop(2).maxOf { it[i] } - samples[1][i]
        check(peakGrowth < 64L * 1024) { "Memory sample $i grew by $peakGrowth KiB after warm-up" }
    }
}
