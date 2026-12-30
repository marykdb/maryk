import org.gradle.api.initialization.resolve.RepositoriesMode
import org.gradle.api.GradleException
import org.gradle.api.artifacts.repositories.IvyArtifactRepository

private val kotlinDistributionRepositoryUrls = setOf(
    "https://nodejs.org/dist",
    "https://github.com/yarnpkg/yarn/releases/download",
)

rootProject.name = "maryk"

pluginManagement {
    repositories {
        mavenCentral()
        google()
        gradlePluginPortal()
    }
    includeBuild("build-logic")
}

@Suppress("UnstableApiUsage")
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        mavenCentral()
        google()
        maven {
            name = "Maryk storage snapshots"
            url = uri("https://central.sonatype.com/repository/maven-snapshots/")
            mavenContent { snapshotsOnly() }
            content {
                includeGroup("io.maryk.rocksdb")
                includeGroup("io.maryk.foundationdb")
            }
        }
        ivy {
            name = "Node distributions"
            url = uri("https://nodejs.org/dist")
            patternLayout {
                artifact("v[revision]/[artifact]-v[revision]-[classifier].[ext]")
            }
            metadataSources { artifact() }
            content { includeModule("org.nodejs", "node") }
        }
        ivy {
            name = "Yarn distributions"
            url = uri("https://github.com/yarnpkg/yarn/releases/download")
            patternLayout {
                artifact("v[revision]/[artifact](-v[revision]).[ext]")
            }
            metadataSources { artifact() }
            content { includeModule("com.yarnpkg", "yarn") }
        }
    }
}

gradle.beforeProject {
    repositories.configureEach {
        val isKotlinDistribution = this is IvyArtifactRepository &&
            url.toString() in kotlinDistributionRepositoryUrls
        if (!isKotlinDistribution) {
            throw GradleException("Project repositories are not permitted: $name")
        }
    }
}

enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")
enableFeaturePreview("STABLE_CONFIGURATION_CACHE")

include(
    ":testlib",
    ":lib",
    ":json",
    ":yaml",
    ":core",
    ":sql",
    ":sql:conformance",
    ":file",
    ":testmodels",
    ":generator",
    ":generator:gradle-plugin",
    ":generator:jvmTest",
    ":verification:tools",
    ":store:test",
    ":store:shared",
    ":store:indexeddb",
    ":store:memory",
    ":store:remote",
    ":store:rocksdb",
    ":store:foundationdb",
    ":cli",
    ":app",
)

// Include the optional record stack in development or when staging its publications.
// The classic storage graph has no dependency on these modules or their compiler tools.
if (providers.gradleProperty("maryk.includeSerialization").orElse(providers.gradleProperty("maryk.includeRecords")).orNull != "false") {
    include(
        ":serialization", ":service", ":service:engine", ":sync", ":client",
    )
}

// Compile local binding sources with Maryk's verified toolchain before release.
providers.gradleProperty("foundationDbBindingsPath").orNull?.let {
    include(":foundationdb-binding-dev")
    project(":foundationdb-binding-dev").projectDir = file("build-logic/foundationdb-binding-dev")
}
