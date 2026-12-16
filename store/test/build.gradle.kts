import org.gradle.api.tasks.testing.Test

plugins {
    id("maryk.conventions.kotlin-multiplatform-jvm")
    id("maryk.conventions.kotlin-multiplatform-android-library")
    id("maryk.conventions.kotlin-multiplatform-js")
    id("maryk.conventions.kotlin-multiplatform-native")
}

tasks.withType<Test>().configureEach {
    val sources = rootProject.layout.projectDirectory
    inputs.files(sources.asFileTree.matching {
        include("store/*/src/*Main/**/*.kt", "sql/src/*Main/**/*.kt")
        exclude("store/test/**", "store/benchmark/**")
    }).withPropertyName("storeProductionSources").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("maryk.store.test.sources", sources.asFile.absolutePath)
    systemProperty(
        "maryk.store.test.commonMain",
        layout.projectDirectory.dir("src/commonMain/kotlin/maryk/datastore/test").asFile.absolutePath,
    )
}

kotlin {
    sourceSets {
        jvmTest.dependencies { implementation(libs.kotlin.compiler.embeddable) }
        commonMain {
            dependencies {
                api(projects.core)
                api(projects.store.shared)
                api(projects.testmodels)
                api(libs.kotlinx.coroutines.test)
                api(libs.kotlinx.datetime)
                api(kotlin("test"))
            }
        }
        commonTest {
            dependencies {
                implementation(kotlin("test"))
            }
        }
    }
}
