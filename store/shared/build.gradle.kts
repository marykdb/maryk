plugins {
    id("maryk.conventions.kotlin-multiplatform-jvm")
    id("maryk.conventions.kotlin-multiplatform-android-library")
    id("maryk.conventions.kotlin-multiplatform-js")
    id("maryk.conventions.kotlin-multiplatform-native")
    id("maryk.conventions.publishing")
}

tasks.register<JavaExec>("runCachePerformanceProbe") {
    group = "verification"
    description = "Compare decoded-value cache memory retention and repeated-read costs."
    val compilation = kotlin.targets.getByName("jvm").compilations.getByName("test")
    classpath(compilation.output.allOutputs, configurations.getByName("jvmTestRuntimeClasspath"))
    mainClass.set("maryk.datastore.shared.benchmark.CachePerformanceProbeKt")
    dependsOn(tasks.named("jvmTestClasses"))
    maxHeapSize = "512m"
}

tasks.register<JavaExec>("verifyOrderedReplayOracle") {
    group = "verification"
    description = "Compare generated ordered replay traces with the executable Lean oracle."
    val compilation = kotlin.targets.getByName("jvm").compilations.getByName("test")
    classpath(compilation.output.allOutputs, configurations.getByName("jvmTestRuntimeClasspath"))
    mainClass.set("maryk.datastore.shared.OrderedReplayOracleKt")
    dependsOn(tasks.named("jvmTestClasses"))
    args(
        rootProject.layout.projectDirectory.dir("verification/lean").asFile.absolutePath,
        providers.gradleProperty("orderedReplayOracleSeed").getOrElse(""),
        providers.gradleProperty("orderedReplayOracleInput").getOrElse(""),
    )
}

kotlin {
    applyDefaultHierarchyTemplate {
        common {
            group("providerRandom") {
                withJvm()
                withCompilations { it.defaultSourceSet.name == "androidMain" }
                withJs()
                withWasmJs()
                withApple()
                withLinux()
                withMingw()
            }
        }
    }

    sourceSets {
        commonMain {
            dependencies {
                api(libs.kotlinx.coroutines.core)
                api(projects.lib)
                api(projects.core)
                implementation(libs.cryptography.core)
                implementation(libs.cryptography.provider.optimal)
            }
        }
        commonTest {
            dependencies {
                implementation(kotlin("test"))
                implementation(projects.testmodels)
                implementation(projects.store.test)
            }
        }
    }
}
