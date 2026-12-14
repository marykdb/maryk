package maryk.verification

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.copyToRecursively
import kotlin.io.path.createDirectory
import kotlin.io.path.exists
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

private val receiptCases = setOf(
    "before-commit", "before-receipt", "different-store", "different-store-matching-receipt",
    "different-store-then-origin", "older-backup", "older-backup-matching-receipt",
    "older-backup-then-origin", "backup-with-receipt", "portable-restore",
).map { "remote-$it" }.toSet()
private val ordinaryCases = listOf(
    "history-released", "history-candidate", "history-released-between", "history-candidate-between",
    "history-released-quiet", "remote-released", "remote-candidate", "remote-candidate-no-restart",
    "remote-legacy-receipt", "remote-released-candidate-restart",
)

fun main(args: Array<String>) {
    if (args.contentEquals(arrayOf("--help"))) {
        println("Usage: runCombinedRecovery <work-directory> [CASE ...]")
        println("Cases: ${(ordinaryCases + receiptCases.sorted()).joinToString()}")
        return
    }
    require(args.isNotEmpty()) { "Pass the prepared work directory. Use --help for cases." }
    val work = Path.of(args.first()).toAbsolutePath().normalize()
    val cases = args.drop(1).ifEmpty { listOf("history-candidate", "remote-candidate") + receiptCases.sorted() }
    val unsupported = cases - (ordinaryCases.toSet() + receiptCases)
    require(unsupported.isEmpty()) { "Unknown cases: ${unsupported.joinToString()}" }

    val run = Files.createTempDirectory(work, "combined-recovery-")
    println("Evidence directory: $run")
    val probe = CombinedRecovery(work, run)
    runProbeCases(cases, "Combined recovery", probe::runCase, probe.observations)
}

private class CombinedRecovery(work: Path, private val run: Path) {
    private val processes = ProbeProcesses(work)
    // The 0.15.0 client uses receipt lookup after replacement and resets the
    // subscriber's cache. The older client can only exercise the original route.
    val observations = if (processes.release == "0.14.0") {
        setOf("remote-released", "remote-released-candidate-restart")
    } else emptySet()

    fun runCase(case: String) {
        val releasedAssertions = if (case in observations) "observe" else "strict"
        when {
            case in receiptCases -> receiptBoundary(case.removePrefix("remote-"))
            case.startsWith("history-") -> {
                val parts = case.split('-')
                val build = parts[1]
                when (parts.getOrNull(2)) {
                    "quiet" -> history(build, "exact", "quiet-source")
                    "between" -> history(build, "between")
                    else -> history(build, "exact")
                }
            }
            else -> when (case) {
                "remote-released" -> remote("released", releasedAssertions)
                "remote-legacy-receipt" -> legacyReceipt()
                "remote-released-candidate-restart" -> remote("released", releasedAssertions, restartBuild = "candidate")
                "remote-candidate-no-restart" -> remote("candidate", "strict", crash = false)
                "remote-candidate" -> remote("candidate", "strict")
                else -> error("Unknown case $case")
            }
        }
    }

    private fun command(
        build: String,
        phase: String,
        fixture: Path,
        vararg args: String,
        entryPoint: String = "CombinedRecoveryProbeKt",
    ) = processes.jvm(build, entryPoint, listOf(phase, fixture.toString()) + args)

    @OptIn(ExperimentalPathApi::class)
    private fun history(build: String, boundary: String, vararg args: String) {
        val seed = run.resolve("released-seed")
        if (!seed.resolve("ledger").exists()) {
            Files.createDirectories(seed)
            command("released", "history-seed", seed).runChecked("Released history seed", 100)
        }
        val suffix = (listOf(build, boundary) + args).joinToString("-")
        val fixture = run.resolve("history-$suffix")
        check(!fixture.exists()) { "History fixture already exists: $fixture" }
        seed.copyToRecursively(fixture, followLinks = true)
        command(build, "history-transfer", fixture, boundary, *args).runChecked("$build history transfer", 100)
    }

    private fun remote(build: String, assertion: String, crash: Boolean = true, restartBuild: String = build) {
        val scenario = if (crash) "crash" else "no-restart"
        val suffix = if (restartBuild == build) scenario else "$scenario-to-$restartBuild"
        val fixture = run.resolve("remote-$build-$suffix").createDirectory()
        command(build, "remote-server", fixture, "first", "auto").withProcess(fixture.resolve("first.log")) { server ->
            val port = server.waitForMarker(fixture.resolve("first-ready")).trim()
            command(build, "remote-client", fixture, port, assertion).withProcess { subscriber ->
                val drop = subscriber.waitForMarker(fixture.resolve("drop-confirmed"))
                println("${fixture.name}: $drop")
                if (crash) {
                    server.killAtBarrier("Original Remote server")
                    command(restartBuild, "remote-server", fixture, "restart", port)
                        .withProcess(fixture.resolve("restart.log")) { replacement ->
                            requireOriginalPort(replacement, fixture.resolve("restart-ready"), port, 90)
                            println("${fixture.name}: original received SIGKILL and replacement reused the same port")
                            subscriber.awaitSuccess("Subscriber", 45)
                        }
                } else {
                    fixture.resolve("restart-ready").writeText("")
                    subscriber.awaitSuccess("Subscriber", 45)
                }
            }
        }
        command(restartBuild, "remote-verify", fixture).runChecked("$restartBuild Remote verification", 100)
        check(fixture.resolve("same-client-result").readText() == "committed") {
            "Original transaction handle did not recover its committed response"
        }
    }

    private fun receiptBoundary(mode: String) {
        val fixture = run.resolve("remote-$mode").createDirectory()
        fun receiptCommand(phase: String, vararg args: String) =
            command("candidate", phase, fixture, mode, *args, entryPoint = "ReceiptRecoveryBoundaryProbe")

        receiptCommand("origin").withProcess(fixture.resolve("origin.log")) { origin ->
            val port = origin.waitForMarker(fixture.resolve("origin-ready"), 30).trim()
            receiptCommand("client", port).withProcess { client ->
                val barrier = if (mode == "before-commit" || mode == "before-receipt") {
                    origin.waitForMarker(fixture.resolve("pre-commit"), 30)
                } else {
                    client.waitForMarker(fixture.resolve("commit-response-dropped"), 30)
                }
                origin.killAtBarrier("Receipt origin")
                println("$mode: origin received SIGKILL at $barrier")
                when (mode) {
                    "backup-with-receipt" -> receiptCommand("capture-after").runChecked("Capture physical backup", 100)
                    "portable-restore" -> receiptCommand("restore-portable").runChecked("Restore portable archive", 100)
                }
                receiptCommand("replacement", port).withProcess(fixture.resolve("replacement.log")) { replacement ->
                    requireOriginalPort(replacement, fixture.resolve("replacement-ready"), port, 30)
                    if (mode == "different-store-then-origin" || mode == "older-backup-then-origin") {
                        println(client.waitForMarker(fixture.resolve("first-refused"), 30))
                        replacement.killAtBarrier("Temporary replacement")
                        receiptCommand("recovered", port).withProcess(fixture.resolve("recovered.log")) { recovered ->
                            requireOriginalPort(recovered, fixture.resolve("recovered-ready"), port, 30)
                            client.awaitSuccess("Receipt boundary client", 45)
                        }
                    } else {
                        client.awaitSuccess("Receipt boundary client", 45)
                    }
                }
            }
        }
        receiptCommand("verify").runChecked("Receipt boundary verification", 100)
    }

    private fun legacyReceipt() {
        val fixture = run.resolve("remote-legacy-receipt").createDirectory()
        command("released", "remote-server", fixture, "first", "auto").withProcess(fixture.resolve("origin.log")) { origin ->
            val port = origin.waitForMarker(fixture.resolve("first-ready"), 30).trim()
            command("candidate", "legacy-receipt-client", fixture, port, processes.release).runChecked("Legacy receipt client", 100)
        }
    }
}

private fun requireOriginalPort(process: Process, marker: Path, port: String, timeoutSeconds: Int) {
    val replacementPort = process.waitForMarker(marker, timeoutSeconds).trim()
    check(replacementPort == port) { "Replacement opened port $replacementPort, expected the original port $port" }
}
