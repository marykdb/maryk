package maryk.datastore.foundationdb

import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import maryk.datastore.test.allocationModels
import maryk.datastore.test.assertSubscriptionGrowth
import maryk.datastore.test.checkNativeReads
import maryk.datastore.test.seedNativeReads

private suspend fun exercise(cluster: File, servers: List<Process>) {
    suspend fun open(id: String) = FoundationDBDataStore.open(
        fdbClusterFilePath = cluster.path, directoryPath = listOf("maryk", "memory-probe"),
        dataModelsById = allocationModels, keepAllVersions = true, keepUpdateHistoryIndex = true,
        clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
            enableClusterUpdateLog = true, clusterUpdateLogConsumerId = id,
            clusterUpdateLogShardCount = 2, clusterUpdateLogPollInterval = 10.milliseconds,
        ),
    )
    val writer = open("writer")
    try {
        seedNativeReads(writer)
        val reader = open("reader")
        try {
            withTimeout(120_000L) { assertSubscriptionGrowth(reader, writer) }
            checkNativeReads(reader, servers.map { it.pid() })
        } finally { reader.close() }
    } finally { writer.close() }
}

/** Three local server processes with distinct machine and zone IDs and double replication. */
fun main(args: Array<String>) = runBlocking {
    require(args.isEmpty() || args.toList() == listOf("fields"))
    val fields = args.isNotEmpty()
    val root = Files.createTempDirectory("maryk-cluster-memory-").toRealPath().toFile()
    val servers = mutableListOf<Process>()
    val cluster = File(root, "probe.cluster")
    val bin = File("bin").absoluteFile
    fun cli(command: String): String {
        val output = File(root, "cli.log")
        val proc = ProcessBuilder(File(bin, "fdbcli").path, "-C", cluster.path, "--timeout", "30", "--exec", command)
            .directory(root).redirectErrorStream(true).redirectOutput(output).start()
        try {
            check(proc.waitFor(40, TimeUnit.SECONDS) && proc.exitValue() == 0) { output.readText().takeLast(1200) }
            return output.readText()
        } finally { if (proc.isAlive) proc.destroyForcibly() }
    }
    try {
        val sockets = List(3) { ServerSocket(0) }
        val addresses = try { sockets.map { "127.0.0.1:${it.localPort}" } } finally { sockets.forEach { it.close() } }
        cluster.writeText("maryk:memory@${addresses.joinToString(",")}\n")
        for ((i, address) in addresses.withIndex()) {
            val directory = File(root, "node$i").apply { mkdirs() }
            servers += ProcessBuilder(File(bin, "fdbserver").path, "-C", cluster.path, "-p", address,
                "-d", File(directory, "data").path, "-L", directory.path,
                "--locality-machineid", "machine$i", "--locality-zoneid", "zone$i",
                "--memory", if (fields) "1GiB" else "512MiB", "--storage-memory", "256MiB", "--cache-memory", "64MiB",
                "--knob_min_available_space_ratio=0.001", "--knob_disable_posix_kernel_aio=1")
                .directory(directory).redirectErrorStream(true).redirectOutput(File(directory, "server.log")).start()
        }
        val engine = if (fields) "ssd" else "memory"
        cli("configure new double $engine logs=2 commit_proxies=1 grv_proxies=1")
        val status = withTimeout(120_000L) {
            var report = cli("status details")
            while (!report.lineSequence().any { "Replication health" in it && "Healthy" in it }) {
                check(servers.all { it.isAlive }) { report.take(2000) }
                delay(1000)
                report = cli("status details")
            }
            report
        }
        println(status.lines().filter { "Redundancy" in it || "processes" in it || "Machines" in it || "Replication health" in it })
        check(addresses.all { it in status } && status.lineSequence().any { "Redundancy mode" in it && "double" in it } &&
            status.lineSequence().any { "Zones" in it && it.trimEnd().endsWith("- 3") }) { status.take(2000) }
        if (fields) runChunkWidthProbe(cluster) else exercise(cluster, servers)
    } finally {
        servers.forEach { it.destroy() }
        servers.forEach { if (!it.waitFor(5, TimeUnit.SECONDS)) it.destroyForcibly().waitFor() }
        root.deleteRecursively()
    }
}
