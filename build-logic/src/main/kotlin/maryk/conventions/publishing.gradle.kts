package maryk.conventions

import com.vanniktech.maven.publish.Checksum
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.publish.maven.tasks.GenerateMavenPom
import org.gradle.api.publish.maven.tasks.PublishToMavenLocal
import org.gradle.api.publish.maven.tasks.PublishToMavenRepository

plugins {
    id("com.vanniktech.maven.publish")
}

val stageMavenTargets = providers.gradleProperty("maryk.stageMavenTargets").orNull?.split(',')?.toSet()
val preparedMavenDirectory = providers.gradleProperty("maryk.preparedMavenDirectory").orNull?.let(::file)
// Build the RocksDB JVM jar in Publish after retrieving every tested comparator.
val stageableMavenTargets = if (project.path == ":store:rocksdb") {
    PreparedMavenPublication.targetNames - "jvm"
} else PreparedMavenPublication.targetNames

mavenPublishing {
    publishToMavenCentral()

    // Keep Central release bundles small by omitting redundant checksum files.
    checksums(Checksum.MD5, Checksum.SHA1)
    excludeSignatureChecksums()

    // Central only requires signatures for releases; snapshots avoid extra uploads.
    if (stageMavenTargets == null && !project.version.toString().endsWith("-SNAPSHOT")) {
        signAllPublications()
    }
}

if (stageMavenTargets != null) {
    check(PreparedMavenPublication.targetNames.containsAll(stageMavenTargets)) { "Invalid staged Maven targets: $stageMavenTargets" }
    tasks.register("stageMarykMaven") {
        dependsOn(tasks.withType<PublishToMavenLocal>().matching {
            it.publication.name in stageMavenTargets && it.publication.name in stageableMavenTargets
        })
    }
}

// Bound direct snapshot uploads across modules. Releases stage locally in
// parallel before the publishing plugin uploads a single aggregated bundle.
if (project.version.toString().endsWith("-SNAPSHOT")) {
    val uploadService = gradle.sharedServices.registerIfAbsent(
        "marykSnapshotMavenUpload",
        MavenUploadService::class.java,
    ) {
        maxParallelUsages.set(3)
    }

    tasks.withType<PublishToMavenRepository>().configureEach {
        if (name.endsWith("ToMavenCentralRepository")) {
            usesService(uploadService)
        }
    }
}

mavenPublishing {
    coordinates(artifactId = "maryk-${project.name}")

    pom {
        name.set("Maryk")
        description.set("Maryk is a Kotlin Multiplatform library which helps you to store, query and send data in a structured way over multiple platforms. The data store stores any value with a version, so it is possible to request only the changed data or live listen for updates.")
        inceptionYear.set("2018")
        url.set("https://github.com/marykdb/maryk")
        licenses {
            license {
                name.set("The Apache License, Version 2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                distribution.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
            }
        }

        developers {
            developer {
                id.set("jurmous")
                name.set("Jurriaan Mous")
                url.set("https://github.com/jurmous/")
            }
        }

        scm {
            url.set("https://github.com/marykdb/maryk")
            connection.set("scm:git:git://github.com/marykdb/maryk.git")
            developerConnection.set("scm:git:ssh://git@github.com/marykdb/maryk.git")
        }
    }
}

if (preparedMavenDirectory != null) {
    val repositories = preparedMavenDirectory.listFiles().orEmpty().filter(File::isDirectory).map { it.resolve("repo") }
    val publications = extensions.getByType<PublishingExtension>().publications
    val replacedTasks = stageableMavenTargets.mapNotNullTo(mutableSetOf()) { target ->
        val artifactId = "${project.name}-${PreparedMavenPublication.artifactSuffix(target)}"
        val prepared = PreparedMavenPublication.find(repositories, project.group.toString(), "maryk-$artifactId", project.version.toString())
            ?: return@mapNotNullTo null
        val targetName = target.replaceFirstChar(Char::uppercaseChar)
        val staged = publications.create("prepared$targetName", MavenPublication::class.java)
        // Vanniktech prefixes target artifact IDs just as it does for the original publications.
        staged.artifactId = artifactId
        gradle.projectsEvaluated {
            prepared.applyTo(staged)
            tasks.named<GenerateMavenPom>("generatePomFileForPrepared${targetName}Publication").configure {
                prepared.reusePom(this)
            }
        }
        "publish${targetName}PublicationToMavenCentralRepository"
    }
    tasks.register("publishPreparedMarykMaven") {
        dependsOn(tasks.withType<PublishToMavenRepository>().matching {
            it.name.endsWith("ToMavenCentralRepository") && it.name !in replacedTasks
        })
    }
}
