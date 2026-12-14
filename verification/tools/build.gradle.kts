plugins {
    id("maryk.conventions.kotlin-jvm")
}

dependencies {
    implementation(projects.json)
    testImplementation(kotlin("test"))
}

val repository = rootProject.layout.projectDirectory.asFile

listOf(
    Triple("checkLeanConformance", "LeanConformanceKt", "Check the Kotlin evidence linked to Lean proofs."),
    Triple("runJvmCompatibility", "JvmCompatibilityKt", "Run the mixed-release JVM compatibility probes."),
    Triple("runCombinedRecovery", "CombinedRecoveryKt", "Run the combined archive and Remote recovery probes."),
    Triple("generateUnicodeIndexData", "UnicodeIndexGeneratorKt", "Generate index normalization tables from the pinned Unicode archive."),
).forEach { (taskName, entryPoint, purpose) ->
    tasks.register<JavaExec>(taskName) {
        group = "verification"
        description = purpose
        mainClass.set("maryk.verification.$entryPoint")
        classpath = sourceSets.main.get().runtimeClasspath
        workingDir = repository
    }
}
