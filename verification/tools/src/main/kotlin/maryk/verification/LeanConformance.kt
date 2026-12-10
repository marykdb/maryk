package maryk.verification

import java.nio.file.Files
import java.nio.file.Path
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile
import kotlin.io.path.nameWithoutExtension
import kotlin.io.path.readText
import maryk.json.JsonReader
import maryk.json.JsonToken
import maryk.json.JsonWriter
import org.w3c.dom.Element

fun main(args: Array<String>) {
    val reports = mutableSetOf<String>()
    var gradleArgs = false
    var requireWebKit = false
    var reportProject: String? = null
    var excludedReportProject: String? = null
    val options = args.iterator()
    while (options.hasNext()) {
        when (val option = options.next()) {
            "--reports" -> {
                require(options.hasNext()) { "--reports needs a Gradle test task" }
                val report = options.next()
                require(report == "jvmTest" || report in browserTargets) { "Unknown report task: $report" }
                reports += report
            }
            "--gradle-args" -> gradleArgs = true
            "--require-webkit" -> requireWebKit = true
            "--report-project" -> {
                require(options.hasNext() && reportProject == null) { "--report-project needs one project" }
                reportProject = options.next()
            }
            "--exclude-report-project" -> {
                require(options.hasNext() && excludedReportProject == null) { "--exclude-report-project needs one project" }
                excludedReportProject = options.next()
            }
            else -> error("Unknown option: $option")
        }
    }
    require(!requireWebKit || reports.any { it in browserTargets }) {
        "--require-webkit needs a JS or Wasm browser report"
    }
    require(reportProject == null || excludedReportProject == null) { "Choose one report project filter" }
    LeanConformance(Path.of("").toAbsolutePath().normalize()).check(reports, requireWebKit, gradleArgs, reportProject, excludedReportProject)
}

private val browserTargets = mapOf("jsBrowserTest" to "js", "wasmJsBrowserTest" to "wasmJs")
private val leanImport = Regex("""^import[ \t]+(Maryk(?:\.\w+)+)[ \t]*$""", RegexOption.MULTILINE)
private val kotlinPackage = Regex("""^package (\S+)""", RegexOption.MULTILINE)

private data class TestSelection(val project: String, val task: String, val className: String, val method: String) {
    val selector get() = "$className.$method"
}

private data class TestCase(val className: String, val name: String, val passed: Boolean)

private class LeanConformance(private val repo: Path) {
    private val proofRoot = repo.resolve("verification/lean")
    private val testCases = mutableMapOf<Pair<String, String>, List<TestCase>>()

    fun check(
        reports: Set<String>,
        requireWebKit: Boolean,
        gradleArgs: Boolean,
        reportProject: String?,
        excludedReportProject: String?,
    ) {
        val contracts = proofRoot.resolve("conformance.json").readObject()
        val runtime = proofRoot.resolve("runtime-evidence.json").readObject()
        val sources = Files.walk(proofRoot.resolve("Maryk")).use { paths ->
            paths.filter { it.isRegularFile() && it.extension == "lean" }.toList()
                .map { proofRoot.relativize(it).joinToString(".").removeSuffix(".lean") }.toSet()
        }
        val imports = leanImport.findAll(proofRoot.resolve("Maryk.lean").readText()).map { it.groupValues[1] }.toSet()
        requireEmpty(sources - imports, "Unregistered Lean modules")
        requireEmpty(imports - sources, "Imports without module files")
        requireEmpty(sources - contracts.keys, "Modules without conformance evidence")
        requireEmpty(contracts.keys - sources, "Conformance entries without a module")
        requireEmpty(contracts.keys - runtime.keys, "Contracts without runtime evidence")
        requireEmpty(runtime.keys - contracts.keys, "Runtime entries without a contract")

        for ((module, entry) in contracts) {
            val contract = entry as? Map<*, *> ?: error("Expected a contract object for $module")
            for (field in listOf("failure", "assumptions", "command", "theorem")) {
                require(!(contract[field] as? String).isNullOrBlank()) { "$module is missing $field" }
            }
            for (field in listOf("kotlin", "test")) {
                val reference = contract[field] as? List<*>
                require(reference?.size == 2) { "$module requires a path and function for $field" }
                checkKotlinSymbol(repo.resolve(reference[0] as String), reference[1] as String)
            }
        }

        val selections = buildSet {
            for ((module, entry) in runtime) {
                val tests = entry as? List<*>
                require(!tests.isNullOrEmpty()) { "$module has an empty runtime evidence list" }
                for (value in tests) {
                    val test = value as? Map<*, *> ?: error("Expected a test object for $module")
                    val project = test.string("project")
                    val task = test.string("task")
                    val path = repo.resolve(test.string("source")).normalize()
                    val method = test.string("method")
                    val className = test.string("class")
                    require(path.startsWith(repo.resolve(project).resolve("src").normalize()) &&
                        task in listOf("jvmTest", "jsBrowserTest")) {
                        "Invalid runtime evidence path or task for $module: $test"
                    }
                    val source = checkKotlinSymbol(path, method)
                    val packageName = kotlinPackage.find(source)?.groupValues?.get(1)
                    require(packageName != null && path.nameWithoutExtension == className) {
                        "Missing test class identity in ${repo.relativize(path)}"
                    }
                    val selection = TestSelection(project, task, "$packageName.$className", method)
                    add(selection)
                    if (task == "jsBrowserTest") add(selection.copy(task = "wasmJsBrowserTest"))
                }
            }
        }
        val selectedReports = selections.filter { it.task in reports }
        val filteredProject = reportProject ?: excludedReportProject
        require(filteredProject == null || selectedReports.any { it.project == filteredProject }) {
            "No required test selections for $filteredProject in $reports"
        }
        val checked = selectedReports.filter {
            (reportProject == null || it.project == reportProject) && it.project != excludedReportProject
        }
        for (selection in checked) verifyExecution(selection, requireWebKit)
        if (gradleArgs) {
            val output = buildString {
                val writer = JsonWriter { append(it) }
                writer.writeStartArray()
                val byTask = selections.groupBy { it.project to it.task }
                for ((project, task) in byTask.keys.sortedWith(compareBy({ it.first }, { it.second }))) {
                    writer.writeString(":${project.replace('/', ':')}:$task")
                    for (selection in byTask.getValue(project to task).sortedBy { it.selector }) {
                        writer.writeString("--tests")
                        writer.writeString(selection.selector)
                    }
                }
                writer.writeEndArray()
            }
            println(output)
        } else {
            println("Checked ${sources.size} Lean modules, ${contracts.size} explicit Kotlin contracts, " +
                "and ${checked.size} required test selections.")
        }
    }

    private fun checkKotlinSymbol(path: Path, symbol: String): String {
        val content = if (path.isRegularFile()) path.readText() else ""
        val declaration = Regex("""\bfun\s+[^\n(]*\b${Regex.escape(symbol)}\s*\(""")
        require(declaration.containsMatchIn(content)) { "Missing function $symbol in ${repo.relativize(path)}" }
        return content
    }

    private fun verifyExecution(selection: TestSelection, requireWebKit: Boolean) {
        val (project, task, className, method) = selection
        val matching = testCases.getOrPut(project to task) { readTestCases(project, task) }.filter { case ->
            case.className.removePrefix("$task.") == className &&
                case.name.substringBefore('[').substringBefore('(') == method
        }
        val label = "$project:$task ${selection.selector}"
        require(matching.isNotEmpty()) { "Required Kotlin test did not run: $label" }
        for (case in matching) require(case.passed) { "Required Kotlin test did not pass: $label (${case.name})" }

        browserTargets[task]?.let { target ->
            val environment = Regex("""\[$target, browser, ([^,\]]+)""")
            val browsers = matching.mapNotNull { environment.find(it.name)?.groupValues?.get(1) }.toSet()
            val required = mutableMapOf("Chrome" to listOf("Chrome"), "Firefox" to listOf("Firefox"))
            if (requireWebKit && project == "store/indexeddb") {
                required["WebKit"] = listOf("Safari", "WebKit", "PlaywrightWebKit")
            }
            for ((browser, prefixes) in required) {
                require(browsers.any { name -> prefixes.any(name::startsWith) }) {
                    "Required Kotlin test did not run in $browser: $label"
                }
            }
        }
    }

    private fun readTestCases(project: String, task: String): List<TestCase> {
        val directory = repo.resolve(project).resolve("build/test-results").resolve(task)
        if (!Files.isDirectory(directory)) return emptyList()
        val parser = DocumentBuilderFactory.newInstance().apply {
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
            setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
        }.newDocumentBuilder()
        return Files.newDirectoryStream(directory, "TEST-*.xml").use { reports ->
            reports.flatMap { report ->
                val cases = parser.parse(report.toFile()).getElementsByTagName("testcase")
                (0 until cases.length).map {
                    val case = cases.item(it) as Element
                    val passed = (0 until case.childNodes.length).none { i ->
                        case.childNodes.item(i).nodeName in listOf("failure", "error", "skipped")
                    }
                    TestCase(case.getAttribute("classname"), case.getAttribute("name"), passed)
                }
            }
        }
    }
}

private fun requireEmpty(names: Set<String>, label: String) {
    require(names.isEmpty()) { "$label: ${names.sorted().joinToString()}" }
}

private fun Map<*, *>.string(name: String): String = this[name] as? String ?: error("Expected a string for $name")

private fun Path.readObject(): Map<String, Any?> {
    val reader = JsonReader(readText())
    val start = reader.nextToken()
    require(start is JsonToken.StartObject) { "Expected a JSON object in $this" }
    val result = reader.readObjectMembers()
    require(reader.nextToken() == JsonToken.EndDocument) { "Unexpected JSON after the object in $this" }
    return result
}

private fun JsonReader.readObjectMembers(): Map<String, Any?> = buildMap {
    var field = nextToken()
    while (field != JsonToken.EndObject) {
        require(field is JsonToken.FieldName) { "Expected a JSON field, got $field" }
        val name = checkNotNull(field.value)
        require(name !in this) { "Duplicate JSON field $name" }
        put(name, readValue(nextToken()))
        field = nextToken()
    }
}

private fun JsonReader.readValue(token: JsonToken): Any? = when (token) {
    is JsonToken.StartObject -> readObjectMembers()
    is JsonToken.StartArray -> buildList {
        var item = nextToken()
        while (item != JsonToken.EndArray) {
            add(readValue(item))
            item = nextToken()
        }
    }
    is JsonToken.Value<*> -> token.value
    else -> error("Expected a JSON value, got $token")
}
