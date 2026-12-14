package maryk.verification

import java.io.File
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.io.path.fileSize
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

internal class ProbeProcesses(private val work: Path, private val nativeLibraryDirectory: String? = null) {
    val release = work.resolve("released/release-compatibility-version.txt").readText().trim()

    init {
        require(work.resolve("candidate/release-compatibility-version.txt").readText().trim() == release) {
            "The compatibility snapshots were prepared for different releases"
        }
        require(release == "0.14.0" || release == "0.15.0") { "Unsupported compatibility release: $release" }
    }

    private val java = Path.of(System.getenv("JAVA_HOME") ?: System.getProperty("java.home"), "bin", "java").toString()

    fun jvm(build: String, entryPoint: String, args: List<String>, vmOptions: List<String> = emptyList()): ProcessBuilder {
        val classpath = work.resolve(build).resolve("release-compatibility-classpath.txt").readText()
        return ProcessBuilder(
            listOf(java) + vmOptions + listOf("-cp", classpath, "maryk.datastore.remote.$entryPoint") + args,
        ).apply {
            nativeLibraryDirectory?.let { directory ->
                // java.library.path locates JNI, while the OS loader locates its dependent libraries.
                for (variable in listOf("LD_LIBRARY_PATH", "DYLD_LIBRARY_PATH")) {
                    val inherited = environment()[variable]
                    environment()[variable] = if (inherited.isNullOrEmpty()) directory else
                        "$directory${File.pathSeparator}$inherited"
                }
            }
        }
    }
}

internal fun <T> ProcessBuilder.withProcess(log: Path? = null, block: (Process) -> T): T {
    inheritIO()
    if (log != null) redirectErrorStream(true).redirectOutput(log.toFile())
    val process = start()
    return AutoCloseable {
        if (process.isAlive) {
            process.destroyForcibly()
            check(process.waitFor(10, SECONDS)) { "Could not stop process ${process.pid()}" }
        }
    }.use { block(process) }
}

internal fun ProcessBuilder.runChecked(description: String, timeoutSeconds: Long) =
    withProcess { it.awaitSuccess(description, timeoutSeconds) }

internal fun Process.awaitSuccess(description: String, timeoutSeconds: Long) {
    check(waitFor(timeoutSeconds, SECONDS)) { "$description timed out after $timeoutSeconds seconds" }
    check(exitValue() == 0) { "$description exited with status ${exitValue()}" }
}

internal fun Process.killAtBarrier(description: String) {
    check(isAlive) { "$description exited with status ${exitValue()} before it could be interrupted" }
    destroyForcibly()
    check(waitFor(10, SECONDS)) { "$description did not terminate" }
    check(exitValue() == 137) { "$description was expected to receive SIGKILL, exit status ${exitValue()}" }
}

internal fun Process.waitForMarker(marker: Path, timeoutSeconds: Int = 90): String {
    val deadline = TimeSource.Monotonic.markNow() + timeoutSeconds.seconds
    while (deadline.hasNotPassedNow()) {
        if (marker.isRegularFile() && marker.fileSize() > 0) return marker.readText()
        check(isAlive) { "Process exited (${exitValue()}) before ${marker.fileName}" }
        Thread.sleep(50)
    }
    error("Timed out waiting for $marker")
}

internal fun runProbeCases(
    cases: List<String>,
    description: String,
    runCase: (String) -> Unit,
    observations: Set<String> = emptySet(),
) {
    val failed = mutableListOf<String>()
    for (case in cases) {
        println("Running $case")
        try {
            runCase(case)
            println(if (case in observations) "OBSERVED $case (diagnostic only)" else "PASS $case")
        } catch (failure: IOException) {
            println("FAIL $case: ${failure.message}")
            failed += case
        } catch (failure: IllegalStateException) {
            println("FAIL $case: ${failure.message}")
            failed += case
        }
    }
    check(failed.isEmpty()) { "$description failures: ${failed.joinToString()}" }
}
