plugins {
    id("maryk.conventions.kotlin-jvm")
    id("maryk.conventions.publishing")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(projects.service)
    api(projects.store.shared)
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(kotlin("test"))
    testImplementation(projects.store.memory)
    testImplementation(projects.store.rocksdb)
}
