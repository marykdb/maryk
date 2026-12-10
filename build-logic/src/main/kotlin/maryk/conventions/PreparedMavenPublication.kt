package maryk.conventions

import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.publish.maven.tasks.GenerateMavenPom
import java.io.File

internal class PreparedMavenPublication private constructor(
    private val pom: File,
    private val artifacts: List<Artifact>,
) {
    private data class Artifact(val file: File, val extension: String, val classifier: String?)

    fun applyTo(publication: MavenPublication) {
        // The plugin adds an empty Javadoc jar to every KMP publication. Use the complete staged set.
        publication.setArtifacts(emptyList<Any>())
        for (artifact in artifacts) {
            publication.artifact(artifact.file) {
                extension = artifact.extension
                classifier = artifact.classifier
            }
        }
    }

    fun reusePom(task: GenerateMavenPom) {
        // Publish and sign the staged POM bytes, including the producer's line endings.
        task.inputs.file(pom)
        task.doLast {
            pom.copyTo(task.destination, overwrite = true)
        }
    }

    companion object {
        val targetNames = setOf(
            "android", "androidNativeArm32", "androidNativeArm64", "androidNativeX86", "androidNativeX64",
            "iosArm64", "iosSimulatorArm64", "iosX64", "js", "jvm", "linuxArm64", "linuxX64", "macosArm64", "mingwX64",
            "tvosArm64", "tvosSimulatorArm64", "wasmJs", "watchosArm64", "watchosDeviceArm64", "watchosSimulatorArm64",
        )

        fun artifactSuffix(target: String) = if (target == "wasmJs") "wasm-js" else target.lowercase()

        fun find(repositories: List<File>, groupId: String, artifactId: String, version: String): PreparedMavenPublication? {
            val coordinate = "${groupId.replace('.', '/')}/$artifactId/$version"
            val roots = repositories.map { it.resolve(coordinate) }.filter(File::isDirectory)
            check(roots.size <= 1) { "Prepared Maven publication is present in multiple shards: $coordinate" }
            val root = roots.singleOrNull() ?: return null
            val prefix = "$artifactId-$version"
            val pom = root.resolve("$prefix.pom")
            check(pom.isFile) { "Prepared Maven publication is missing its POM: $coordinate" }
            val artifacts = root.listFiles().orEmpty()
                .filter { it.isFile && it != pom && (it.name.startsWith("$prefix.") || it.name.startsWith("$prefix-")) }
                .sortedBy(File::getName)
                .map { file ->
                    val classifier = file.nameWithoutExtension.removePrefix(prefix).removePrefix("-").ifEmpty { null }
                    Artifact(file, file.extension, classifier)
                }
            check(artifacts.any { it.classifier == null && it.extension !in setOf("module", "pom") }) {
                "Prepared Maven publication is missing its main artifact: $coordinate"
            }
            check(artifacts.any { it.classifier == null && it.extension == "module" }) {
                "Prepared Maven publication is missing its Gradle module metadata: $coordinate"
            }
            return PreparedMavenPublication(pom, artifacts)
        }
    }
}
