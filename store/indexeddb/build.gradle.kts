plugins {
    id("maryk.conventions.kotlin-multiplatform-js")
    id("maryk.conventions.publishing")
}

tasks.matching { it.name == "jsBrowserTest" || it.name == "wasmJsBrowserTest" }.configureEach {
    inputs.property("includeWebKit", providers.environmentVariable("MARYK_INDEXEDDB_WEBKIT").map { it == "1" }.orElse(false))
    inputs.property("chromeExecutable", providers.environmentVariable("CHROME_BIN").orElse(""))
    inputs.file(layout.projectDirectory.file("browser-smoke/karma-browser.mjs"))
}

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                api(projects.lib)
                api(projects.core)
                api(projects.store.shared)
            }
        }
        commonTest {
            dependencies {
                implementation(kotlin("test"))
                implementation(projects.sql.conformance)
                implementation(projects.testmodels)
                implementation(projects.store.test)
            }
        }
        jsTest {
            dependencies {
                implementation(npm("fake-indexeddb", "6.2.7"))
            }
        }
        wasmJsTest {
            dependencies {
                implementation(npm("fake-indexeddb", "6.2.7"))
            }
        }
    }
}
