import org.gradle.internal.os.OperatingSystem
import org.gradle.api.tasks.testing.AbstractTestTask
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.TestExecutable
import org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest
import org.jetbrains.kotlin.gradle.testing.internal.KotlinTestReport
import org.jetbrains.kotlin.konan.target.HostManager
import org.jetbrains.kotlin.konan.target.Family
import maryk.conventions.FoundationDbTestServerLeaseService
import maryk.conventions.resetTestResultStore

plugins {
    id("maryk.conventions.kotlin-multiplatform-jvm")
    id("maryk.conventions.kotlin-multiplatform-native-desktop")
    id("maryk.conventions.publishing")
}

private val localFoundationDbLibDir = rootProject.projectDir.resolve("store/foundationdb/bin/lib").absolutePath
private val systemFoundationDbLibDir = "/usr/local/lib"
private val pathSeparator = File.pathSeparator

kotlin {
    jvm {
        testRuns["test"].executionTask.configure {
            // FoundationDB Java client may need opens depending on reflection
            jvmArgs(
                "--add-opens", "java.base/java.lang.reflect=ALL-UNNAMED",
                "--add-opens", "java.base/java.lang=ALL-UNNAMED",
                // Include local FoundationDB lib dir first so libfdb_c can be found, then common system dir
                "-Djava.library.path=${localFoundationDbLibDir}${pathSeparator}${systemFoundationDbLibDir}"
            )
            // Also pass platform library path env vars for native lib discovery
            environment(
                mapOf(
                    "DYLD_LIBRARY_PATH" to localFoundationDbLibDir,
                    "LD_LIBRARY_PATH" to localFoundationDbLibDir,
                    "FDB_CLUSTER_FILE" to rootProject.projectDir.resolve("store/foundationdb/fdb.cluster").absolutePath,
                    "MARYK_TEST_FDB_PID_FILE" to rootProject.layout.buildDirectory.file("testdatastore/fdbserver.pid").get().asFile.absolutePath,
                )
            )
        }
    }

    targets.withType<KotlinNativeTarget>().configureEach {
        val target = this
        val libDir = rootProject.projectDir.resolve("store/foundationdb/bin/lib").absolutePath
        val (libExt, envVar) = when (target.konanTarget.family) {
            Family.OSX -> "dylib" to "DYLD_LIBRARY_PATH"
            Family.LINUX -> "so" to "LD_LIBRARY_PATH"
            else -> null to null
        }

        if (libExt != null && envVar != null) {
            binaries.withType<TestExecutable>().configureEach {
                linkerOpts("-L$libDir", "-lfdb_c", "-rpath", libDir)
                linkTaskProvider.configure {
                    dependsOn(installFoundationDB)
                }
            }
        }
    }

    sourceSets {
        getByName("commonMain") {
            dependencies {
                api(projects.lib)
                api(projects.core)
                api(projects.store.shared)
                implementation(libs.cryptography.core)
                if (providers.gradleProperty("foundationDbBindingsPath").isPresent) {
                    api(project(":foundationdb-binding-dev"))
                } else {
                    api(libs.maryk.foundationdb.multiplatform)
                }
            }
        }
        getByName("jvmMain") {
            dependencies {
                // The MPP exception is a Java typealias; its runtime dependency is needed to compile catch clauses.
                compileOnly("org.foundationdb:fdb-java:${libs.versions.marykFoundationdb.get()}")
            }
        }
        getByName("commonTest") {
            dependencies {
                implementation(kotlin("test"))
                implementation(projects.sql.conformance)
                implementation(projects.testmodels)
                implementation(projects.store.test)
            }
        }
        getByName("jvmTest") {
            dependencies { implementation(projects.store.remote) }
        }
    }
}

// Utilities to run a local FoundationDB for tests
val os = OperatingSystem.current()

val scriptsDir = rootProject.projectDir.resolve("store/foundationdb/scripts")

val foundationDbTestServerLease = gradle.sharedServices.registerIfAbsent(
    "foundationDbTestServerLease",
    FoundationDbTestServerLeaseService::class,
) {
    parameters.lockFile.set(rootProject.layout.buildDirectory.file("testdatastore/fdbserver.lock"))
}

val installFoundationDB = tasks.register("installFoundationDB", Exec::class) {
    group = "foundationdb"
    description = "Install or link FoundationDB binaries into store/foundationdb/bin"
    usesService(foundationDbTestServerLease)
    doFirst { foundationDbTestServerLease.get().acquire() }
    if (os.isWindows) {
        commandLine("powershell", "-ExecutionPolicy", "Bypass", "-File", scriptsDir.resolve("install-foundationdb.ps1").absolutePath)
    } else {
        environment("VERBOSE", "1")
        commandLine("bash", scriptsDir.resolve("install-foundationdb.sh").absolutePath)
    }
}

val startFoundationDBForTests = tasks.register("startFoundationDBForTests", Exec::class) {
    group = "verification"
    description = "Start a local fdbserver for tests"
    dependsOn(installFoundationDB)
    if (!os.isWindows) {
        commandLine("bash", scriptsDir.resolve("run-fdb-for-tests.sh").absolutePath)
    } else {
        // Windows users: run fdbserver manually or add a PS script analog if desired
        commandLine("bash", "-lc", "echo 'Please start FoundationDB on Windows before tests' && exit 0")
    }
}

val stopFoundationDBForTests = tasks.register("stopFoundationDBForTests", Exec::class) {
    group = "verification"
    description = "Stop the local fdbserver started for tests"
    mustRunAfter(startFoundationDBForTests)
    usesService(foundationDbTestServerLease)
    doFirst { foundationDbTestServerLease.get().acquire() }
    if (!os.isWindows) {
        commandLine("bash", scriptsDir.resolve("stop-fdb-for-tests.sh").absolutePath)
        isIgnoreExitValue = true
    } else {
        commandLine("bash", "-lc", "true")
    }
}

val stopFoundationDBForReset = if (!os.isWindows) {
    providers.exec {
        commandLine("bash", scriptsDir.resolve("stop-fdb-for-tests.sh").absolutePath)
        isIgnoreExitValue = true
    }
} else null

val resetFoundationDBTestData = tasks.register("resetFoundationDBTestData", Delete::class) {
    group = "verification"
    description = "Stop local fdbserver and reset FoundationDB test data directory"
    doNotTrackState("Always reset FoundationDB test data before local runs.")
    // Compilation can fail after startup, in which case Gradle skips the test task
    // and its finalizer. Arm cleanup for managed runs before the server starts.
    // A standalone startFoundationDBForTests still leaves the server running.
    finalizedBy(stopFoundationDBForTests)
    usesService(foundationDbTestServerLease)
    delete(
        rootProject.layout.buildDirectory.dir("testdatastore/data"),
        rootProject.layout.buildDirectory.dir("testdatastore/logs"),
        rootProject.layout.buildDirectory.file("testdatastore/fdbserver.pid")
    )
    doFirst {
        foundationDbTestServerLease.get().acquire()
        stopFoundationDBForReset?.result?.get()
    }
}

// In mixed task graphs (native + jvm tests), ensure reset never runs after start.
startFoundationDBForTests.configure {
    mustRunAfter(resetFoundationDBTestData)
}

tasks.named("jvmTest").configure {
    dependsOn(resetFoundationDBTestData, startFoundationDBForTests)
    finalizedBy(stopFoundationDBForTests)
    doFirst {
        resetTestResultStore(layout.buildDirectory.dir("test-results/jvmTest/binary").get().asFile.toPath())
    }
}

val kotlinExt = extensions.getByType<KotlinMultiplatformExtension>()

tasks.withType<KotlinNativeTest>().configureEach {
    providers.gradleProperty("foundationDbNativeTestFilter").orNull?.let { filter ->
        args = args + "--ktest_filter=$filter"
    }
    val target = kotlinExt.targets.withType<KotlinNativeTarget>().firstOrNull { nativeTarget ->
        name.startsWith(nativeTarget.name)
    }
    val family = target?.konanTarget?.family
    val libExt = when (family) {
        Family.OSX -> "dylib"
        Family.LINUX -> "so"
        else -> null
    }

    if (libExt != null) {
        val libDir = rootProject.projectDir.resolve("store/foundationdb/bin/lib").absolutePath
        environment("DYLD_LIBRARY_PATH", libDir)
        environment("LD_LIBRARY_PATH", libDir)
        environment("FDB_CLUSTER_FILE", rootProject.projectDir.resolve("store/foundationdb/fdb.cluster").absolutePath)
        dependsOn(installFoundationDB, resetFoundationDBTestData, startFoundationDBForTests)
        finalizedBy(stopFoundationDBForTests)

    } else {
        onlyIf { false }
    }
}

// Configure after the server-task providers: realizing a test binary also configures its linker.
// Datastore.close leaves the process-wide network usable by other live stores; the test
// launcher stops it once the whole suite has finished, before native process teardown.
kotlinExt.targets.withType<KotlinNativeTarget>().configureEach {
    binaries.withType<TestExecutable>().configureEach {
        freeCompilerArgs += listOf("-entry", "maryk.datastore.foundationdb.runNativeTests")
    }
}

// The installed FoundationDB client is for this exact host architecture. Aggregate
// tests must not infer cross-target link dependencies from foreign result directories.
// Explicit compile/link tasks remain available when a matching target client is supplied.
afterEvaluate {
    tasks.withType<KotlinTestReport>().configureEach {
        fun KotlinTestReport.runnableTests(): List<AbstractTestTask> =
            (testTasks + children.flatMap { it.get().runnableTests() }).filter { test ->
                test !is KotlinNativeTest || kotlinExt.targets.withType<KotlinNativeTarget>().any { target ->
                    test.name.startsWith(target.name) && target.konanTarget == HostManager.host
                }
            }
        val foreignTests = tasks.withType<KotlinNativeTest>().filter { test ->
            kotlinExt.targets.withType<KotlinNativeTarget>().any { target ->
                test.name.startsWith(target.name) && target.konanTarget != HostManager.host
            }
        }.map { it.name }.toSet()
        setDependsOn(dependsOn.filterNot { it is String && it in foreignTests })
        testResults.setFrom(provider { runnableTests().map { it.binaryResultsDirectory } })
    }
}

tasks.register<JavaExec>("runFoundationDBRecoveryDrill") {
    group = "verification"
    description = "Back up and restore disposable FoundationDB clusters, then verify Maryk recovery."
    val testCompilation = kotlinExt.targets.getByName("jvm").compilations.getByName("test")
    classpath(testCompilation.output.allOutputs, configurations.getByName("jvmTestRuntimeClasspath"))
    mainClass.set("maryk.datastore.foundationdb.FoundationDBRecoveryDrillKt")
    dependsOn(tasks.named("jvmTestClasses"))
    environment("DYLD_LIBRARY_PATH", localFoundationDbLibDir)
    environment("LD_LIBRARY_PATH", localFoundationDbLibDir)
    jvmArgs("-Djava.library.path=${localFoundationDbLibDir}${pathSeparator}${systemFoundationDbLibDir}")
}

tasks.register<JavaExec>("runFoundationDBTestRunner") {
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    description = "Seed FoundationDB with test models and keep the process alive for manual testing."
    val jvmTarget = kotlinExt.targets.getByName("jvm")
    val testCompilation = jvmTarget.compilations.getByName("test")
    classpath(
        testCompilation.output.allOutputs,
        configurations.getByName("jvmTestRuntimeClasspath")
    )
    mainClass.set("maryk.datastore.foundationdb.FoundationDbTestRunnerKt")
    dependsOn(tasks.named("jvmTestClasses"), resetFoundationDBTestData, startFoundationDBForTests)
    finalizedBy(stopFoundationDBForTests)
    environment(
        mapOf(
            "DYLD_LIBRARY_PATH" to localFoundationDbLibDir,
            "LD_LIBRARY_PATH" to localFoundationDbLibDir,
            "FDB_CLUSTER_FILE" to rootProject.projectDir.resolve("store/foundationdb/fdb.cluster").absolutePath,
        )
    )
    jvmArgs(
        "--add-opens", "java.base/java.lang.reflect=ALL-UNNAMED",
        "--add-opens", "java.base/java.lang=ALL-UNNAMED",
        "-Djava.library.path=${localFoundationDbLibDir}${pathSeparator}${systemFoundationDbLibDir}"
    )
}

tasks.register<JavaExec>("runFoundationDBPerformanceProbe") {
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    description = "Measure range streaming, unique lookup, and bounded bulk import against an isolated local cluster."
    val compilation = kotlinExt.targets.getByName("jvm").compilations.getByName("test")
    classpath(compilation.output.allOutputs, configurations.getByName("jvmTestRuntimeClasspath"))
    mainClass.set("maryk.datastore.foundationdb.FoundationDBPerformanceProbeKt")
    dependsOn(tasks.named("jvmTestClasses"), resetFoundationDBTestData, startFoundationDBForTests)
    finalizedBy(stopFoundationDBForTests)
    environment("DYLD_LIBRARY_PATH", localFoundationDbLibDir)
    environment("LD_LIBRARY_PATH", localFoundationDbLibDir)
    environment("FDB_CLUSTER_FILE", rootProject.projectDir.resolve("store/foundationdb/fdb.cluster").absolutePath)
    jvmArgs("-Djava.library.path=${localFoundationDbLibDir}${pathSeparator}${systemFoundationDbLibDir}")
}

tasks.register<JavaExec>("runFoundationDBClusterMemoryProbe") {
    group = "verification"
    description = "Exercise a disposable replicated cluster for memory or field chunk widths (--args=fields)."
    val compilation = kotlinExt.targets.getByName("jvm").compilations.getByName("test")
    classpath(compilation.output.allOutputs, configurations.getByName("jvmTestRuntimeClasspath"))
    mainClass.set("maryk.datastore.foundationdb.ClusterMemoryProbeKt")
    dependsOn(tasks.named("jvmTestClasses"), installFoundationDB)
    usesService(foundationDbTestServerLease)
    environment("DYLD_LIBRARY_PATH", localFoundationDbLibDir)
    environment("LD_LIBRARY_PATH", localFoundationDbLibDir)
    jvmArgs("-Djava.library.path=${localFoundationDbLibDir}${pathSeparator}${systemFoundationDbLibDir}",
        "-XX:NativeMemoryTracking=summary", "-XX:+AlwaysPreTouch", "-Xms256m", "-Xmx256m")
}
