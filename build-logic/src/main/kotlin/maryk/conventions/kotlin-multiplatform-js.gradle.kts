package maryk.conventions

import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

/** conventions for a Kotlin/JS subproject */

plugins {
    id("maryk.conventions.kotlin-multiplatform-base")
}

val karmaConfigDirectory = rootProject.layout.projectDirectory.dir("karma.config.d")

extensions.configure<KotlinMultiplatformExtension> {
    js {
        browser {
            testTask {
                inputs.dir(karmaConfigDirectory).withPathSensitivity(PathSensitivity.RELATIVE)
                useKarma {
                    useConfigDirectory(karmaConfigDirectory.asFile)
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
                inputs.dir(karmaConfigDirectory).withPathSensitivity(PathSensitivity.RELATIVE)
                useKarma {
                    useConfigDirectory(karmaConfigDirectory.asFile)
                    useChromeHeadless()
                    useFirefoxHeadless()
                }
            }
        }
        nodejs()
        binaries.library()
    }
}
