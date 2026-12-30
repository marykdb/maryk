plugins {
    id("maryk.conventions.kotlin-multiplatform-jvm")
    id("maryk.conventions.kotlin-multiplatform-android-library")
    id("maryk.conventions.kotlin-multiplatform-js")
    id("maryk.conventions.kotlin-multiplatform-native")
    alias(libs.plugins.kotlin.serialization)
    id("maryk.conventions.publishing")
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            api(projects.serialization)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}
