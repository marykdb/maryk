package io.maryk.app.data

import maryk.core.definitions.Definitions
import maryk.core.models.DataModel
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.EmbeddedValuesDefinition
import maryk.core.properties.definitions.IsCollectionDefinition
import maryk.core.properties.definitions.IsDefinitionWithDataModel
import maryk.core.properties.definitions.IsReferenceDefinition
import maryk.core.properties.definitions.embed
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.reference
import maryk.core.properties.definitions.string
import maryk.core.query.DefinitionsConversionContext
import maryk.core.yaml.MarykYamlReader
import maryk.json.JsonReader
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.util.jar.JarFile
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

private object ExportLeaf : DataModel<ExportLeaf>() {
    val label by string(1u)
}

private object ExportBranch : DataModel<ExportBranch>() {
    val entries by list(1u, valueDefinition = EmbeddedValuesDefinition(dataModel = { ExportLeaf }))
}

private object ExportTarget : RootDataModel<ExportTarget>() {
    val label by string(1u)
}

private object ExportParent : RootDataModel<ExportParent>() {
    val detail by embed(1u, dataModel = { ExportBranch })
    val related by reference(2u, dataModel = { ExportTarget })
}

private object ExportSibling : RootDataModel<ExportSibling>() {
    val detail by embed(1u, dataModel = { ExportBranch })
}

private object EquivalentExportSibling : RootDataModel<EquivalentExportSibling>(name = "ExportSibling") {
    val detail by embed(1u, dataModel = { ExportBranch })
}

private object ConflictingExport : RootDataModel<ConflictingExport>(name = "ExportSibling") {
    val incompatible by string(1u)
}

private object UnresolvedExport : RootDataModel<UnresolvedExport>() {
    val missing by embed(1u, dataModel = { missingModel() })

    private fun missingModel(): ExportLeaf = error("The dependency is unavailable")
}

private object UpperCaseDefinition : RootDataModel<UpperCaseDefinition>(name = "ExportCase") {
    val related by reference(1u, dataModel = { LowerCaseDefinition })
}

private object LowerCaseDefinition : RootDataModel<LowerCaseDefinition>(name = "exportCase") {
    val label by string(1u)
}

class ModelExportDefinitionsTest {
    @Test
    fun jsonAndYamlRoundTripWithSharedTransitiveDefinitionsInAnEmptyContext() {
        for (format in listOf(ModelExportFormat.JSON, ModelExportFormat.YAML)) {
            val models = listOf(ExportSibling, ExportParent, EquivalentExportSibling)
            val (filename, payload) = serializeAllModelDefinitions(models, format).single()
            assertEquals("maryk_models.${format.extension}", filename)
            val reader = if (format == ModelExportFormat.JSON) JsonReader(payload) else MarykYamlReader(payload)
            val parsed = Definitions.Serializer.readJson(reader, DefinitionsConversionContext()).toDataObject().definitions
            val names = parsed.map { it.Meta.name }
            assertEquals(setOf("ExportLeaf", "ExportBranch", "ExportTarget", "ExportParent", "ExportSibling"), names.toSet())
            assertEquals(5, names.size)
            assertTrue(names.indexOf("ExportLeaf") < names.indexOf("ExportBranch"))
            assertTrue(names.indexOf("ExportBranch") < names.indexOf("ExportParent"))
            val byName = parsed.associateBy { it.Meta.name }
            val parent = assertIs<IsRootDataModel>(byName.getValue("ExportParent"))
            val branch = assertIs<DataModel<*>>(byName.getValue("ExportBranch"))
            assertSame(branch, assertIs<IsDefinitionWithDataModel<*>>(parent["detail"]?.definition).dataModel)
            val entries = assertIs<IsCollectionDefinition<*, *, *, *>>(branch["entries"]?.definition)
            assertSame<Any?>(byName["ExportLeaf"], assertIs<IsDefinitionWithDataModel<*>>(entries.valueDefinition).dataModel)
            assertSame<Any?>(byName["ExportTarget"], assertIs<IsReferenceDefinition<*, *>>(parent["related"]?.definition).dataModel)
        }
    }

    @Test
    fun kotlinExportCompilesWithoutSupplyingAnyMissingDefinitions() {
        val files = serializeAllModelDefinitions(listOf(ExportParent, ExportSibling), ModelExportFormat.KOTLIN)
        assertEquals(1, files.count { it.first == "ExportLeaf.kt" })
        assertTrue("maryk/exported/ExportParent.class" in compileKotlinExport(files))
    }

    @Test
    fun caseDistinctModelsExportAndCompileTogether() {
        val files = serializeAllModelDefinitions(listOf(UpperCaseDefinition, LowerCaseDefinition), ModelExportFormat.KOTLIN)
        assertEquals(2, files.size)
        assertEquals(2, files.map { it.first.lowercase() }.toSet().size)
        val classes = compileKotlinExport(files)
        assertTrue("maryk/exported/ExportCase.class" in classes)
        assertTrue("maryk/exported/exportCase.class" in classes)
    }

    private fun compileKotlinExport(files: List<Pair<String, String>>): Set<String> {
        val directory = Files.createTempDirectory("maryk-kotlin-model-export-")
        try {
            val sources = files.map { (name, content) -> Files.writeString(directory.resolve(name), content).toString() }
            val output = ByteArrayOutputStream()
            val compiled = directory.resolve("compiled.jar")
            val result = PrintStream(output).use {
                K2JVMCompiler().exec(it, "-classpath", System.getProperty("java.class.path"), "-no-stdlib", "-no-reflect",
                    "-d", compiled.toString(), "-jvm-target", "17", *sources.toTypedArray())
            }
            assertEquals(ExitCode.OK, result, output.toString())
            return JarFile(compiled.toFile()).use { jar -> jar.entries().asSequence().map { it.name }.toSet() }
        } finally { directory.toFile().deleteRecursively() }
    }

    @Test
    fun conflictingAndUnresolvableDefinitionsAreReportedBeforeExport() {
        for (format in listOf(ModelExportFormat.JSON, ModelExportFormat.YAML, ModelExportFormat.KOTLIN)) {
            val conflicting = assertFailsWith<IllegalArgumentException> {
                serializeAllModelDefinitions(listOf(ExportSibling, ConflictingExport), format)
            }
            assertContains(conflicting.message.orEmpty(), "Conflicting schema definitions named ExportSibling")
            val unresolved = assertFailsWith<IllegalArgumentException> {
                serializeAllModelDefinitions(listOf(UnresolvedExport), format)
            }
            assertContains(unresolved.message.orEmpty(), "UnresolvedExport.missing")
        }
    }

    @Test
    fun protobufStillPublishesTheExistingCompleteBundle() {
        val models = listOf(ExportParent, ExportSibling)
        val generated = serializeAllModelDefinitions(models, ModelExportFormat.PROTO)
        assertEquals(serializeProtoModels(models), generated)
        assertEquals("maryk_models.proto", generated.single().first)
        assertContains(generated.single().second, "message ExportLeaf")
    }
}
