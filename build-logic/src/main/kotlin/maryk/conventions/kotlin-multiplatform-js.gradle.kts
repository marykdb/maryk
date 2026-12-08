package maryk.conventions

import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

/** conventions for a Kotlin/JS subproject */

plugins {
    id("maryk.conventions.kotlin-multiplatform-base")
}

extensions.configure<KotlinMultiplatformExtension> {
    js {
        browser {
            testTask {
                useKarma {
                    useConfigDirectory(rootProject.file("karma.config.d"))
                    useChromeHeadless()
                    useFirefoxHeadless()
                }
            }
        }
        nodejs {
            testTask {
                useMocha {
                    timeout = "3m"
                }
            }
        }
    }
    wasmJs {
        browser {
            testTask {
                useKarma {
                    useConfigDirectory(rootProject.file("karma.config.d"))
                    useChromeHeadless()
                    useFirefoxHeadless()
                }
            }
        }
        nodejs()
        binaries.library()
    }
}
