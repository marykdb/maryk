import org.gradle.kotlin.dsl.support.serviceOf
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import maryk.conventions.PrepareJvmNativeComparator
import org.jetbrains.kotlin.gradle.plugin.mpp.TestExecutable
import org.jetbrains.kotlin.konan.target.Family

plugins {
    id("maryk.conventions.kotlin-multiplatform-jvm")
    id("maryk.conventions.kotlin-multiplatform-android-library")
    id("maryk.conventions.kotlin-multiplatform-native-limited")
    id("maryk.conventions.publishing")
    id("maryk.conventions.rocksdb-native-comparator")
}

kotlin {
    android {
        enableCoreLibraryDesugaring = true
    }

    applyDefaultHierarchyTemplate {
        common {
            group("native") {
                group("posix") {
                    withApple()
                    withLinux()
                    withAndroidNative()
                }
            }
        }
    }

    sourceSets {

        getByName("commonTest") {
            kotlin.srcDir("src/commonTestExpect/kotlin")
            dependencies {
                implementation(kotlin("test"))
                implementation(projects.sql.conformance)
                implementation(projects.testmodels)
                implementation(projects.store.test)
            }
        }

        commonMain {
            dependencies {
                api(libs.maryk.rocksdb.multiplatform)

                api(projects.lib)
                api(projects.core)
                api(projects.store.shared)
                api(projects.file)
            }
        }
        jvmTest {
            dependencies {
                implementation(projects.store.memory)
                implementation(projects.store.remote)
            }
        }
        androidHostTest {
            kotlin.srcDir("src/androidUnitTest/kotlin")
        }
    }
}

dependencies {
    add("coreLibraryDesugaring", libs.android.desugar.jdk.libs)
}

fun Task.configureTestDatabase(testKind: String) {
    val testDatabaseDir = layout.buildDirectory.dir("test-database/$testKind")

    val fs = serviceOf<FileSystemOperations>()

    doFirst("prepare test-database dir") {
        fs.delete { delete(testDatabaseDir) }
        testDatabaseDir.get().asFile.mkdirs()
    }
    doLast("clean test-database dir") {
        fs.delete { delete(testDatabaseDir) }
    }
}

tasks.withType<Test>().configureEach {
    configureTestDatabase("jvm")
}

tasks.matching { it.name == "testAndroidHostTest" }.configureEach {
    // RocksDB tests require platform native libraries; Android host tests run on the build host.
    enabled = false
}

kotlin.sourceSets.named("jvmMain") {
    resources.srcDir(tasks.named<PrepareJvmNativeComparator>("prepareJvmNativeComparator").flatMap { it.outputDirectory })
}
tasks.named<Copy>("jvmProcessResources") {
    dependsOn("prepareJvmNativeComparator")
    // Copy tasks retain removed inputs. Never leave an older native bundle active.
    doFirst { project.delete(destinationDir.resolve("maryk/rocksdb/native")) }
}

kotlin.targets.withType<KotlinNativeTarget>().configureEach {
    if (konanTarget.family != Family.MINGW) {
        compilations.getByName("main").defaultSourceSet.kotlin.srcDir("src/posixPlatformMain/kotlin")
    }
    if (konanTarget.family == Family.MINGW) {
        binaries.all {
            linkerOpts("-lrpcrt4")
        }
    }

    binaries.withType<TestExecutable>().all {
        tasks.findByName("${this.target.name}Test")?.apply {
            configureTestDatabase("native")
        }
    }
}

val memoryProbeCompilation = kotlin.targets.getByName("jvm").compilations.getByName("test")
tasks.register<JavaExec>("runRocksDBMemoryProbe") {
    group = "verification"
    description = "Measure resident memory and native HotSpot allocations during repeated RocksDB reads."
    classpath(memoryProbeCompilation.output.allOutputs, configurations.getByName("jvmTestRuntimeClasspath"))
    mainClass.set("maryk.datastore.rocksdb.RocksDBMemoryProbeKt")
    dependsOn(tasks.named("jvmTestClasses"))
    jvmArgs("-XX:NativeMemoryTracking=summary", "-XX:+AlwaysPreTouch", "-Xms256m", "-Xmx256m")
}
