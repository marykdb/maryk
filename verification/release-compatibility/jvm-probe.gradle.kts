
kotlin.sourceSets.getByName("jvmTest").dependencies {
    implementation(project(":store:rocksdb"))
    if (!providers.gradleProperty("maryk.combinedRecoveryProbe").isPresent) {
        implementation(project(":store:foundationdb"))
    }
}

tasks.register("releaseCompatibilityClasspath") {
    val compilation = kotlin.targets.getByName("jvm").compilations.getByName("test")
    val runtime = files(compilation.output.allOutputs, configurations.getByName("jvmTestRuntimeClasspath"))
    dependsOn(runtime, tasks.named("jvmTestClasses"))
    doLast {
        rootProject.file("release-compatibility-classpath.txt").writeText(runtime.asPath)
    }
}
