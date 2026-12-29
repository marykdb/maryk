package maryk.verification

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createDirectory
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.io.path.writeText

private val supportedCases = listOf("old-client", "old-server", "remote-receipt", "portable-archive", "rocksdb", "foundationdb")
private const val migrationLeaseSeconds = 3

fun main(args: Array<String>) {
    if (args.contentEquals(arrayOf("--help"))) {
        println("Usage: runJvmCompatibility <work-directory> [--extended] [CASE ...]")
        println("Cases: ${supportedCases.joinToString()}")
        return
    }
    require(args.isNotEmpty()) { "Pass the prepared work directory. Use --help for cases." }
    val work = Path.of(args.first()).toAbsolutePath().normalize()
    val options = args.drop(1)
    val cases = options.filterNot { it == "--extended" }.ifEmpty { supportedCases }
    require(cases.all { it in supportedCases }) { "Unknown cases: ${(cases - supportedCases.toSet()).joinToString()}" }

    val run = Files.createTempDirectory(work, "jvm-run-")
    println("Probe files: $run")
    val probe = JvmCompatibility(work, run, "--extended" in options)
    runProbeCases(cases, "Compatibility", probe::runCase)
}

private class JvmCompatibility(work: Path, private val run: Path, private val extended: Boolean) {
    private val serverDirectory = Path.of("store/foundationdb/bin").toAbsolutePath()
    private val library = System.getenv("FDB_LIBRARY_DIR")
        ?: serverDirectory.resolve("lib").takeIf { it.isDirectory() }?.toString()
        ?: "/usr/local/lib"
    private val processes = ProbeProcesses(work, library)
    private val uniqueSetCheck = when (val release = processes.release) {
        "0.14.0" -> "unique-set-check"
        "0.15.0" -> "unique-set-reopen"
        else -> error("Unknown unique-set storage contract for Maryk $release")
    }

    fun runCase(name: String) {
        when (name) {
            "old-client" -> remote("released", "candidate")
            "old-server" -> remote("candidate", "released")
            "remote-receipt" -> {
                remoteReceipt("released")
                // 0.15 introduced receipt lookup after a route replacement. A newer
                // client can also have opened its connection before the upgrade.
                if (processes.release == "0.15.0") remoteReceipt("candidate")
            }
            "portable-archive" -> portableArchive()
            "rocksdb" -> {
                if (processes.release == "0.15.0") {
                    val control = run.resolve("receipt-roundtrip").createDirectory()
                    val versions = listOf("released", "candidate", "released", "candidate")
                    for ((index, build) in versions.withIndex()) {
                        command(build, "receipt-roundtrip", control.toString(), (index + 1).toString())
                            .runChecked("$build RocksDB receipt replay ${index + 1}", 90)
                    }
                }
                upgrade("rocksdb", run.resolve("rocksdb").createDirectory())
            }
            "foundationdb" -> foundationDb()
            else -> error("Unknown case $name")
        }
    }

    private fun command(build: String, vararg args: String) = processes.jvm(
        build, "JvmProbeKt", args.toList(),
        listOf("-Djava.library.path=$library", "-Dmaryk.releaseProbe.migrationLeaseMs=${migrationLeaseSeconds * 1000}"),
    )

    private fun remote(client: String, server: String) {
        val control = run.resolve("remote-$client-to-$server").createDirectory()
        command(server, "server", control.toString()).withProcess { process ->
            val port = process.waitForMarker(control.resolve("ready")).trim()
            command(client, "client", port, control.toString()).runChecked("$client Remote client", 105)
        }
    }

    private fun remoteReceipt(clientBuild: String) {
        val control = run.resolve("remote-receipt-$clientBuild").createDirectory()
        command("released", "receipt-server", control.toString(), "0").withProcess { original ->
            val port = original.waitForMarker(control.resolve("ready")).trim()
            command(clientBuild, "receipt-client", port, control.toString()).withProcess { client ->
                client.waitForMarker(control.resolve("commit-confirmed"))
                original.killAtBarrier("Released receipt server")
                command("candidate", "receipt-server", control.toString(), port).withProcess { candidate ->
                    candidate.waitForMarker(control.resolve("upgraded"))
                    client.awaitSuccess("$clientBuild client resolving its commit after the upgrade", 45)
                }
            }
        }
    }

    private fun portableArchive() {
        fun restoreAndReopen(reader: String, directory: String) {
            for (phase in listOf("archive-restore", "archive-reopen")) {
                command(reader, phase, directory).runChecked("$reader RocksDB $phase", 105)
            }
        }
        val upgrade = run.resolve("portable-archive").createDirectory().toString()
        command("released", "archive-write", upgrade).runChecked("Released Memory archive writer", 105)
        restoreAndReopen("candidate", upgrade)

        val legacy = run.resolve("portable-archive-v2").createDirectory().toString()
        processes.jvm("candidate", "CandidateV2ArchiveKt", listOf(legacy)).runChecked("Candidate v2 archive writer", 105)
        restoreAndReopen("released", legacy)
    }

    private fun interrupt(engine: String, data: Path, phase: String, barrier: String) {
        command("candidate", engine, phase, data.toString()).withProcess { process ->
            val observed = process.waitForMarker(data.resolve("$engine-$phase-ready"))
            check(observed == barrier) { "$engine reached '$observed', expected '$barrier'" }
            process.killAtBarrier("$engine at $phase")
        }
        println("PASS $engine interruption at $barrier")
    }

    private fun verifyUpgrade(engine: String, data: Path, resume: String, reopen: String) {
        for (phase in listOf(resume, reopen)) {
            command("candidate", engine, phase, data.toString()).runChecked("$engine candidate $phase", 105)
        }
    }

    private fun upgrade(engine: String, data: Path) {
        command("released", engine, "unique-set-seed", data.toString()).runChecked("$engine release unique-set seed", 105)
        command("candidate", engine, uniqueSetCheck, data.toString()).runChecked("$engine candidate $uniqueSetCheck", 105)
        command("released", engine, "seed", data.toString()).runChecked("$engine release seed", 105)
        interrupt(engine, data, "interrupt", "before schema publication")
        verifyUpgrade(engine, data, "resume", "reopen")
        if (extended) {
            for (scenario in listOf("uninterrupted", "interrupted")) {
                val target = data.resolve(scenario).createDirectory()
                if (engine == "foundationdb") target.resolve("fdb.cluster").writeText(data.resolve("fdb.cluster").readText())
                command("released", engine, "seed", target.toString()).runChecked("$engine released $scenario seed", 105)
                command("candidate", engine, "prepare-phased", target.toString()).runChecked("$engine prepare source layout", 105)
                var resume = "phased-resume"
                if (scenario == "interrupted") {
                    var previous: String? = null
                    for (barrier in listOf("expand", "backfill", "verify", "contract")) {
                        val phase = "phased-$barrier" + (previous?.let { "-$it" } ?: "")
                        interrupt(engine, target, phase, barrier)
                        if (engine == "foundationdb") {
                            // SIGKILL prevents the handler from releasing its real lease.
                            Thread.sleep(migrationLeaseSeconds * 1000L + 100)
                        }
                        previous = barrier
                    }
                    resume = "phased-resume-contract"
                }
                verifyUpgrade(engine, target, resume, "phased-reopen")
            }
        }
    }

    private fun foundationDb() {
        val data = run.resolve("foundationdb")
        val database = data.resolve("data").createDirectories()
        val cluster = data.resolve("fdb.cluster")
        val port = ServerSocket().use { listener ->
            listener.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
            listener.localPort
        }
        val address = "127.0.0.1:$port"
        cluster.writeText("release:compat@$address\n")

        fun binary(name: String, setting: String) =
            System.getenv(setting) ?: serverDirectory.resolve(name).takeIf { it.isRegularFile() }?.toString() ?: name

        ProcessBuilder(
            binary("fdbserver", "FDB_SERVER"), "--cluster-file", cluster.toString(), "--listen-address", address,
            "--public-address", address, "--datadir", database.toString(), "--logdir", data.toString(),
            "--locality-machineid", "maryk-release-test", "--locality-zoneid", "release-test", "--memory", "512MiB",
            "--storage-memory", "256MiB", "--cache-memory", "64MiB", "--knob_disable_posix_kernel_aio=1",
            "--knob_min_available_space_ratio=0.001",
        ).withProcess {
            ProcessBuilder(
                binary("fdbcli", "FDB_CLI"), "-C", cluster.toString(), "--exec",
                "configure new single ssd logs=1 commit_proxies=1 grv_proxies=1", "--timeout", "25",
            ).runChecked("FoundationDB cluster initialization", 30)
            upgrade("foundationdb", data)
        }
    }
}
