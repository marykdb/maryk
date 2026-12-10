package maryk.conventions

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class PreparedMavenPublicationTest {
    @Test
    fun missingShardFallsBackToTheOriginalPublication() = withRepository { repository ->
        assertNull(find(repository.resolve("missing")))
    }

    @Test
    fun completeFilesAreReusable() = withRepository { repository ->
        createPublication(repository.resolve("linux"), "pom", "klib", "module")
        assertNotNull(find(repository.resolve("linux")))
    }

    @Test
    fun incompletePublicationIsRejected() = withRepository { repository ->
        createPublication(repository.resolve("linux"), "pom", "klib")
        assertFailsWith<IllegalStateException> { find(repository.resolve("linux")) }
    }

    @Test
    fun duplicateCoordinateIsRejected() = withRepository { repository ->
        createPublication(repository.resolve("first"), "pom", "klib", "module")
        createPublication(repository.resolve("second"), "pom", "klib", "module")
        assertFailsWith<IllegalStateException> { find(repository.resolve("first"), repository.resolve("second")) }
    }

    private fun find(vararg repositories: File) =
        PreparedMavenPublication.find(repositories.toList(), "io.maryk", "maryk-core-linuxx64", "1.2.3-SNAPSHOT")

    private fun createPublication(repository: File, vararg extensions: String) {
        val directory = repository.resolve("io/maryk/maryk-core-linuxx64/1.2.3-SNAPSHOT").apply { mkdirs() }
        extensions.forEach { directory.resolve("maryk-core-linuxx64-1.2.3-SNAPSHOT.$it").writeText(it) }
    }

    private fun withRepository(check: (File) -> Unit) {
        val repository = Files.createTempDirectory("maryk-prepared-maven-test").toFile()
        try {
            check(repository)
        } finally {
            repository.deleteRecursively()
        }
    }
}
