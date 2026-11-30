package maryk.generator.build

import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.io.IOException
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import maryk.core.properties.definitions.ReferenceDefinition

class SchemaBuildEngineTest {
    @Test
    fun failedPublicationAndRollbackPreserveTheRecoverableOutput() {
        val parent = createTempDirectory()
        val output = parent.resolve("generated")
        val schema = parent.resolve("existing.yaml").also { it.writeText(schema("Existing")) }
        SchemaBuildEngine.generate(listOf(schema), "example.generated", output)
        val source = output.resolve("Existing.kt").readText()
        val staging = parent.resolve("staging").createDirectories()
        staging.resolve(".maryk-generator-output").writeText("Managed by the Maryk generator.")
        val failure = assertFailsWith<IOException> {
            SchemaBuildEngine.replaceManagedDirectory(staging, output) { from, to ->
                if (to == output) throw IOException(if (from == staging) "publication failed" else "rollback failed")
                Files.move(from, to, ATOMIC_MOVE)
            }
        }
        assertEquals("publication failed", failure.message)
        assertEquals("rollback failed", failure.suppressedExceptions.single().message)
        assertFalse(Files.exists(output))
        assertEquals(source, parent.resolve(".generated-maryk-generator-backup/Existing.kt").readText())

        // Restart with an invalid input to demonstrate recovery occurs before generating new files.
        assertFailsWith<SchemaBuildException> {
            SchemaBuildEngine.generate(listOf(schema), "invalid-package", output)
        }
        assertEquals(source, output.resolve("Existing.kt").readText())
    }

    @Test
    fun validatesTheEntireSchemaFileBeforeReplacingGeneratedOutput() {
        val schemas = createTempDirectory()
        val existing = schemas.resolve("existing.yaml").also { it.writeText(schema("Existing")) }
        val output = createTempDirectory().resolve("generated")
        SchemaBuildEngine.generate(listOf(existing), "example.generated", output)
        val previous = output.resolve("Existing.kt").readText()
        val candidates = listOf(
            "extra.json" to (jsonSchema("Changed") + "\n" + jsonSchema("Omitted")),
            "extra.yaml" to (schema("Changed") + "\n--- # second\n" + schema("Omitted")),
            "tail.yaml" to (schema("Changed") + "\n... trailing"),
        )
        for ((name, contents) in candidates) {
            val candidate = schemas.resolve(name).also { it.writeText(contents) }
            assertFailsWith<SchemaBuildException>(name) {
                SchemaBuildEngine.generate(listOf(candidate), "example.generated", output)
            }
            assertEquals(previous, output.resolve("Existing.kt").readText(), name)
            assertFalse(Files.exists(output.resolve("Changed.kt")), name)
        }
    }

    @Test
    fun rejectsConflictingEnumsNestedInRepeatedTypeEnums() {
        val schema = createTempDirectory().resolve("nested.yaml")
        val properties = listOf("A", "B").mapIndexed { index, case ->
            """
            ? ${index + 1}: choice${index + 1}
            : !MultiType
              typeEnum:
                name: Choice
                cases:
                  ? 1: Value
                  : !Enum
                    enum:
                      name: Status
                      cases:
                        1: $case
            """.trimIndent()
        }
        schema.writeText("name: NestedConflicts\n" + properties.joinToString("\n"))
        val error = assertFailsWith<SchemaBuildException> {
            SchemaBuildEngine.generate(listOf(schema), "example.generated", createTempDirectory().resolve("generated"))
        }
        assertTrue(error.message.orEmpty().contains("Conflicting definitions for enum Status"), error.message)
    }

    @Test
    fun rejectsConflictingSharedEnumDefinitionsWithoutReplacingOutput() {
        for (difference in listOf("cases:\n      1: B", "cases:\n      1: A\n    reservedIndices: [2]")) {
            val schemas = createTempDirectory()
            val first = schemas.resolve("first.yaml").also {
                it.writeText("name: First\n? 1: kind\n: !Enum\n  enum:\n    name: SharedKind\n    cases:\n      1: A")
            }
            val second = schemas.resolve("second.yaml").also {
                it.writeText("name: Second\n? 1: kind\n: !Enum\n  enum:\n    name: SharedKind\n    $difference")
            }
            val output = createTempDirectory().resolve("generated")
            SchemaBuildEngine.generate(listOf(first), "example.generated", output)
            val previous = output.resolve("First.kt").readText()
            val error = assertFailsWith<SchemaBuildException> {
                SchemaBuildEngine.generate(listOf(first, second), "example.generated", output)
            }
            assertTrue(error.message.orEmpty().contains("Conflicting definitions for enum SharedKind"), error.message)
            assertEquals(previous, output.resolve("First.kt").readText())
            assertFalse(Files.exists(output.resolve("Second.kt")))
        }
    }

    @Test
    fun discoversYamlAndJsonSchemasInPathOrder() {
        val directory = createTempDirectory()
        directory.resolve("z.yml").writeText(schema("Zed"))
        directory.resolve("a.yaml").writeText(schema("Alpha"))
        directory.resolve("nested").createDirectories().resolve("m.json").writeText(jsonSchema("Middle"))
        directory.resolve("ignored.txt").writeText("ignored")

        assertEquals(
            listOf("a.yaml", "nested/m.json", "z.yml"),
            SchemaBuildEngine.discoverSchemas(listOf(directory))
                .map(directory::relativize)
                .map { it.toString() },
        )
    }

    @Test
    fun generatesDeterministicFilesAndRemovesStaleManagedOutput() {
        val schemas = createTempDirectory()
        schemas.resolve("b.yaml").writeText(schema("Beta"))
        schemas.resolve("a.json").writeText(jsonSchema("Alpha"))
        val output = createTempDirectory().resolve("generated")

        val firstGeneration = SchemaBuildEngine.generate(
            schemaFiles = SchemaBuildEngine.discoverSchemas(listOf(schemas)),
            packageName = "example.generated",
            outputDirectory = output,
        )

        assertEquals(listOf("Alpha.kt", "Beta.kt"), firstGeneration.files.map { it.fileName.toString() })
        assertEquals("Managed by the Maryk generator.", output.resolve(".maryk-generator-output").readText())
        output.resolve("Stale.kt").writeText("stale")

        val result = SchemaBuildEngine.generate(
            schemaFiles = SchemaBuildEngine.discoverSchemas(listOf(schemas)),
            packageName = "example.generated",
            outputDirectory = output,
        )

        assertFalse(Files.exists(output.resolve("Stale.kt")))
        assertTrue(output.resolve("Alpha.kt").readText().startsWith("package example.generated"))
        val first = result.files.associate { it.fileName.toString() to it.readText() }

        val second = SchemaBuildEngine.generate(
            schemaFiles = SchemaBuildEngine.discoverSchemas(listOf(schemas)),
            packageName = "example.generated",
            outputDirectory = output,
        )
        assertEquals(first, second.files.associate { it.fileName.toString() to it.readText() })
    }

    @Test
    fun recoversManagedOutputBeforeAReplacementRetryFails() {
        val schemas = createTempDirectory()
        schemas.resolve("alpha.yaml").writeText(schema("Alpha"))
        val parent = createTempDirectory()
        val output = parent.resolve("generated")
        output.createDirectories()
        output.resolve(".maryk-generator-output").writeText("Managed by the Maryk generator.")
        output.resolve("Existing.kt").writeText("existing")
        val backup = parent.resolve(".generated-maryk-generator-backup")
        Files.move(output, backup)

        assertFailsWith<SchemaBuildException> {
            SchemaBuildEngine.generate(
                schemaFiles = SchemaBuildEngine.discoverSchemas(listOf(schemas)),
                packageName = "invalid-package",
                outputDirectory = output,
            )
        }

        assertEquals("existing", output.resolve("Existing.kt").readText())
        assertFalse(Files.exists(backup))
    }

    @Test
    fun completesBackupCleanupWhenReplacementWasAlreadyPublished() {
        val schemas = createTempDirectory()
        schemas.resolve("alpha.yaml").writeText(schema("Alpha"))
        val parent = createTempDirectory()
        val output = parent.resolve("generated").createDirectories()
        output.resolve(".maryk-generator-output").writeText("Managed by the Maryk generator.")
        output.resolve("Current.kt").writeText("current")
        val backup = parent.resolve(".generated-maryk-generator-backup").createDirectories()
        backup.resolve(".maryk-generator-output").writeText("Managed by the Maryk generator.")
        backup.resolve("Previous.kt").writeText("previous")

        val exception = assertFailsWith<SchemaBuildException> {
            SchemaBuildEngine.generate(
                schemaFiles = SchemaBuildEngine.discoverSchemas(listOf(schemas)),
                packageName = "invalid-package",
                outputDirectory = output,
            )
        }

        assertTrue(exception.message.orEmpty().contains("packageName"))
        assertEquals("current", output.resolve("Current.kt").readText())
        assertFalse(Files.exists(backup))
    }

    @Test
    fun refusesToRecoverAnUnmanagedBackupDirectory() {
        val schemas = createTempDirectory()
        schemas.resolve("alpha.yaml").writeText(schema("Alpha"))
        val parent = createTempDirectory()
        val output = parent.resolve("generated")
        val backup = parent.resolve(".generated-maryk-generator-backup").createDirectories()
        backup.resolve("Handwritten.kt").writeText("handwritten")

        val exception = assertFailsWith<SchemaBuildException> {
            SchemaBuildEngine.generate(
                schemaFiles = SchemaBuildEngine.discoverSchemas(listOf(schemas)),
                packageName = "example.generated",
                outputDirectory = output,
            )
        }

        assertTrue(exception.message.orEmpty().contains("non-managed"))
        assertEquals("handwritten", backup.resolve("Handwritten.kt").readText())
        assertFalse(Files.exists(output))
    }

    @Test
    fun rejectsInvalidPackageBeforeReplacingManagedOutput() {
        val schemas = createTempDirectory()
        schemas.resolve("alpha.yaml").writeText(schema("Alpha"))
        val output = createTempDirectory()
        output.resolve(".maryk-generator-output").writeText("Managed by the Maryk generator.")
        output.resolve("Existing.kt").writeText("existing")

        for (packageName in listOf("example..generated", "example.generated-name", "example.when", ".example")) {
            val exception = assertFailsWith<SchemaBuildException> {
                SchemaBuildEngine.generate(
                    schemaFiles = SchemaBuildEngine.discoverSchemas(listOf(schemas)),
                    packageName = packageName,
                    outputDirectory = output,
                )
            }

            assertTrue(exception.message.orEmpty().contains("packageName"))
            assertEquals("existing", output.resolve("Existing.kt").readText())
        }
    }

    @Test
    fun refusesToReplaceNonManagedOutputDirectory() {
        val schemas = createTempDirectory()
        schemas.resolve("alpha.yaml").writeText(schema("Alpha"))
        val output = createTempDirectory()
        output.resolve("Handwritten.kt").writeText("handwritten")

        val exception = assertFailsWith<SchemaBuildException> {
            SchemaBuildEngine.generate(
                schemaFiles = SchemaBuildEngine.discoverSchemas(listOf(schemas)),
                packageName = "example.generated",
                outputDirectory = output,
            )
        }

        assertTrue(exception.message.orEmpty().contains("non-managed"))
        assertEquals("handwritten", output.resolve("Handwritten.kt").readText())
    }

    @Test
    fun refusesProjectAndSourceDirectories() {
        val schemas = createTempDirectory()
        schemas.resolve("alpha.yaml").writeText(schema("Alpha"))
        val project = createTempDirectory()
        val sourceDirectory = project.resolve("src/main/kotlin").createDirectories()

        val projectException = assertFailsWith<SchemaBuildException> {
            SchemaBuildEngine.generate(
                schemaFiles = SchemaBuildEngine.discoverSchemas(listOf(schemas)),
                packageName = "example.generated",
                outputDirectory = project,
                projectDirectory = project,
                sourceDirectories = listOf(sourceDirectory),
            )
        }
        assertTrue(projectException.message.orEmpty().contains("project root"))

        val sourceException = assertFailsWith<SchemaBuildException> {
            SchemaBuildEngine.generate(
                schemaFiles = SchemaBuildEngine.discoverSchemas(listOf(schemas)),
                packageName = "example.generated",
                outputDirectory = sourceDirectory,
                projectDirectory = project,
                sourceDirectories = listOf(sourceDirectory),
            )
        }
        assertTrue(sourceException.message.orEmpty().contains("source directory"))
    }

    @Test
    fun refusesSymbolicLinkOutputDirectories() {
        val schemas = createTempDirectory()
        schemas.resolve("alpha.yaml").writeText(schema("Alpha"))
        val target = createTempDirectory()
        val output = createTempDirectory().resolve("generated")
        output.createSymbolicLinkPointingTo(target)

        val exception = assertFailsWith<SchemaBuildException> {
            SchemaBuildEngine.generate(
                schemaFiles = SchemaBuildEngine.discoverSchemas(listOf(schemas)),
                packageName = "example.generated",
                outputDirectory = output,
            )
        }

        assertTrue(exception.message.orEmpty().contains("symbolic link"))
    }

    @Test
    fun preservesExistingOutputWhenWritingGeneratedFilesFails() {
        val schemas = createTempDirectory()
        schemas.resolve("alpha.yaml").writeText(schema("Alpha"))
        schemas.resolve("broken.yaml").writeText(schema("Broken/Model"))
        val output = createTempDirectory()
        output.resolve("Existing.kt").writeText("existing")

        assertFailsWith<SchemaBuildException> {
            SchemaBuildEngine.generate(
                schemaFiles = SchemaBuildEngine.discoverSchemas(listOf(schemas)),
                packageName = "example.generated",
                outputDirectory = output,
            )
        }

        assertEquals("existing", output.resolve("Existing.kt").readText())
        assertFalse(Files.exists(output.resolve("Alpha.kt")))
    }

    @Test
    fun rejectsModelNamesThatCouldEscapeTheGenerationStagingDirectory() {
        for (unsafeName in listOf(
            "../X",
            "nested/X",
            "nested\\X",
            "C:\\generated\\X",
            "\\\\server\\share\\X",
            "/tmp/maryk-generator-escaped/X",
            "Trailing.",
            "Trailing ",
            "CON",
            "nul",
            "COM1",
            "lpt9",
            "control\u007f",
            "control\u009f",
        )) {
            val schemas = createTempDirectory()
            schemas.resolve("model.json").writeText(jsonSchema(unsafeName))
            val output = createTempDirectory()
            output.resolve("Existing.kt").writeText("existing")

            try {
                val exception = assertFailsWith<SchemaBuildException> {
                    SchemaBuildEngine.generate(
                        schemaFiles = SchemaBuildEngine.discoverSchemas(listOf(schemas)),
                        packageName = "example.generated",
                        outputDirectory = output,
                    )
                }

                assertTrue(exception.message.orEmpty().contains(unsafeName))
                assertEquals("existing", output.resolve("Existing.kt").readText())
            } finally {
                Files.deleteIfExists(output.parent.resolve("X.kt"))
            }
        }
    }

    @Test
    fun rejectsModelNamesThatCannotBeRenderedAsJvmKotlinIdentifiers() {
        for (forbiddenCharacter in listOf('.', ';', '[', ']', '/', '<', '>', ':', '\\')) {
            val name = "Invalid${forbiddenCharacter}Model"
            val schemas = createTempDirectory()
            schemas.resolve("model.json").writeText(jsonSchema(name))
            val output = createTempDirectory()
            output.resolve("Existing.kt").writeText("existing")

            val exception = assertFailsWith<SchemaBuildException> {
                SchemaBuildEngine.generate(
                    schemaFiles = SchemaBuildEngine.discoverSchemas(listOf(schemas)),
                    packageName = "example.generated",
                    outputDirectory = output,
                )
            }

            assertTrue(exception.message.orEmpty().contains(name))
            assertEquals("existing", output.resolve("Existing.kt").readText())
        }
    }

    @Test
    fun rejectsOutputFileNamesThatCollideOnCaseInsensitiveFileSystems() {
        val schemas = createTempDirectory()
        schemas.resolve("client.json").writeText(jsonSchema("Client"))
        schemas.resolve("client-lower.json").writeText(jsonSchema("client"))
        val output = createTempDirectory()
        output.resolve("Existing.kt").writeText("existing")

        val exception = assertFailsWith<SchemaBuildException> {
            SchemaBuildEngine.generate(
                schemaFiles = SchemaBuildEngine.discoverSchemas(listOf(schemas)),
                packageName = "example.generated",
                outputDirectory = output,
            )
        }

        assertTrue(exception.message.orEmpty().contains("Client.kt"))
        assertTrue(exception.message.orEmpty().contains("client.kt"))
        assertEquals("existing", output.resolve("Existing.kt").readText())
    }

    @Test
    fun rejectsOutputFileNamesThatCollideUnderUnicodeCaseFoldingAndNormalization() {
        for ((firstName, secondName) in listOf(
            "SigmaΣ" to "Sigmaς",
            "Café" to "Cafe\u0301",
        )) {
            val schemas = createTempDirectory()
            schemas.resolve("first.json").writeText(jsonSchema(firstName))
            schemas.resolve("second.json").writeText(jsonSchema(secondName))
            val output = createTempDirectory()
            output.resolve("Existing.kt").writeText("existing")

            val exception = assertFailsWith<SchemaBuildException> {
                SchemaBuildEngine.generate(
                    schemaFiles = SchemaBuildEngine.discoverSchemas(listOf(schemas)),
                    packageName = "example.generated",
                    outputDirectory = output,
                )
            }

            assertTrue(exception.message.orEmpty().contains("$firstName.kt"))
            assertTrue(exception.message.orEmpty().contains("$secondName.kt"))
            assertEquals("existing", output.resolve("Existing.kt").readText())
        }
    }

    @Test
    fun resolvesYamlForwardReferenceToJsonModel() {
        val schemas = createTempDirectory()
        schemas.resolve("a.yaml").writeText(referenceSchema("Alpha", "Beta"))
        schemas.resolve("b.json").writeText(jsonSchema("Beta"))

        val loaded = SchemaBuildEngine.load(SchemaBuildEngine.discoverSchemas(listOf(schemas)))
        val byName = loaded.associateBy { it.model.Meta.name }

        assertSame(byName.getValue("Beta").model, byName.getValue("Alpha").referenceDefinition().dataModel)
    }

    @Test
    fun generatesMixedFormatMutualReferences() {
        val schemas = createTempDirectory()
        schemas.resolve("a.json").writeText(jsonReferenceSchema("Alpha", "Beta"))
        schemas.resolve("b.yml").writeText(referenceSchema("Beta", "Alpha"))
        val output = createTempDirectory()

        val loaded = SchemaBuildEngine.load(SchemaBuildEngine.discoverSchemas(listOf(schemas)))
        val byName = loaded.associateBy { it.model.Meta.name }
        assertSame(byName.getValue("Beta").model, byName.getValue("Alpha").referenceDefinition().dataModel)
        assertSame(byName.getValue("Alpha").model, byName.getValue("Beta").referenceDefinition().dataModel)

        val result = SchemaBuildEngine.generate(
            schemaFiles = SchemaBuildEngine.discoverSchemas(listOf(schemas)),
            packageName = "example.generated",
            outputDirectory = output,
        )

        assertEquals(listOf("Alpha.kt", "Beta.kt"), result.files.map { it.fileName.toString() })
        val alphaSource = output.resolve("Alpha.kt").readText()
        val betaSource = output.resolve("Beta.kt").readText()
        assertTrue(alphaSource.contains("import maryk.core.properties.types.Key"))
        assertTrue(alphaSource.contains("dataModel = { Beta }"))
        assertTrue(betaSource.contains("import maryk.core.properties.types.Key"))
        assertTrue(betaSource.contains("dataModel = { Alpha }"))
    }

    @Test
    fun rejectsDuplicateModelNamesAndMalformedSchemas() {
        val directory = createTempDirectory()
        directory.resolve("one.yaml").writeText(schema("Duplicate"))
        directory.resolve("two.yaml").writeText(schema("Duplicate"))

        val duplicate = assertFailsWith<SchemaBuildException> {
            SchemaBuildEngine.load(SchemaBuildEngine.discoverSchemas(listOf(directory)))
        }
        assertTrue(duplicate.message.orEmpty().contains("Duplicate model name Duplicate"))

        directory.resolve("two.yaml").writeText("not: [valid")
        val malformed = assertFailsWith<SchemaBuildException> {
            SchemaBuildEngine.load(SchemaBuildEngine.discoverSchemas(listOf(directory)))
        }
        assertTrue(malformed.message.orEmpty().contains("two.yaml"))
    }

    @Test
    fun reportsRemovedModelsAndPropertyIncompatibilitiesDeterministically() {
        val current = createTempDirectory()
        val baseline = createTempDirectory()
        current.resolve("person.yaml").writeText(schema("Person", required = true))
        baseline.resolve("person.yaml").writeText(schema("Person", required = false))
        baseline.resolve("removed.yaml").writeText(schema("Removed"))

        val report = SchemaBuildEngine.checkCompatibility(
            currentSchemaFiles = SchemaBuildEngine.discoverSchemas(listOf(current)),
            baselineSchemaFiles = SchemaBuildEngine.discoverSchemas(listOf(baseline)),
        )

        assertFalse(report.isCompatible)
        assertTrue(report.reasons.first().startsWith("Person:"))
        assertEquals("Removed: baseline model is missing from current schemas", report.reasons.last())

        val allowed = SchemaBuildEngine.checkCompatibility(
            currentSchemaFiles = SchemaBuildEngine.discoverSchemas(listOf(current)),
            baselineSchemaFiles = SchemaBuildEngine.discoverSchemas(listOf(baseline)),
            allowRemovedModels = true,
        )
        assertTrue(allowed.reasons.none { it.startsWith("Removed:") })
    }

    @Test
    fun acceptsEmptyCompatibilityBaselineForNewModels() {
        val current = createTempDirectory()
        val baseline = createTempDirectory()
        current.resolve("person.yaml").writeText(schema("Person"))

        val report = SchemaBuildEngine.checkCompatibility(
            currentSchemaFiles = SchemaBuildEngine.discoverSchemas(listOf(current)),
            baselineSchemaFiles = SchemaBuildEngine.discoverSchemas(listOf(baseline)),
        )

        assertTrue(report.isCompatible)
        assertEquals(emptyList(), report.reasons)
    }

    @Test
    fun rejectsEmptyCurrentSchemasDuringCompatibilityCheck() {
        val baseline = createTempDirectory()
        baseline.resolve("person.yaml").writeText(schema("Person"))

        val exception = assertFailsWith<SchemaBuildException> {
            SchemaBuildEngine.checkCompatibility(
                currentSchemaFiles = emptyList(),
                baselineSchemaFiles = SchemaBuildEngine.discoverSchemas(listOf(baseline)),
            )
        }

        assertEquals(
            "No Maryk schemas found; configure at least one .yaml, .yml, or .json schema",
            exception.message,
        )
    }

    private fun schema(name: String, required: Boolean = true) = """
        name: $name
        ? 1: value
        : !String
          required: $required
    """.trimIndent()

    private fun jsonSchema(name: String): String {
        val escapedName = buildString {
            for (character in name) {
                when (character) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    in '\u0000'..'\u001f', in '\u007f'..'\u009f' -> append("\\u${character.code.toString(16).padStart(4, '0')}")
                    else -> append(character)
                }
            }
        }
        return """
        {
          "name": "$escapedName",
          "properties": [{
            "index": 1,
            "name": "value",
            "definition": ["String", {
              "required": true,
              "final": false,
              "unique": false
            }]
          }]
        }
    """.trimIndent()
    }

    private fun referenceSchema(name: String, referenceName: String) = """
        name: $name
        ? 1: reference
        : !Reference
          required: false
          final: false
          unique: false
          dataModel: $referenceName
    """.trimIndent()

    private fun jsonReferenceSchema(name: String, referenceName: String) = """
        {
          "name": "$name",
          "properties": [{
            "index": 1,
            "name": "reference",
            "definition": ["Reference", {
              "required": false,
              "final": false,
              "unique": false,
              "dataModel": "$referenceName"
            }]
          }]
        }
    """.trimIndent()

    private fun LoadedSchema.referenceDefinition() =
        model["reference"]!!.definition as ReferenceDefinition<*>
}
