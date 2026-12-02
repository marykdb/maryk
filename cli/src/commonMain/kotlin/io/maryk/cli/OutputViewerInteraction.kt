package io.maryk.cli

import com.varabyte.kotter.foundation.input.InputCompleter
import com.varabyte.kotter.foundation.input.Key
import com.varabyte.kotter.foundation.input.Keys
import maryk.datastore.shared.rethrowIfFatal
import kotlin.math.max
import kotlin.math.min

class OutputViewerInteraction internal constructor(
    private var lines: List<String>,
    private val terminalHeight: Int,
    private var saveContext: SaveContext? = null,
    private val deleteContext: DeleteContext? = null,
    private val loadContext: LoadContext? = null,
    private val returnInteraction: CliInteraction? = null,
    private val headerLines: List<String> = emptyList(),
    private val showChrome: Boolean = true,
    private val asOfVersion: ULong?,
    private val outputViewport: (() -> OutputViewport)? = null,
) : CliInteraction {
    constructor(
        lines: List<String>,
        terminalHeight: Int,
        saveContext: SaveContext? = null,
        deleteContext: DeleteContext? = null,
        loadContext: LoadContext? = null,
        returnInteraction: CliInteraction? = null,
        headerLines: List<String> = emptyList(),
        showChrome: Boolean = true,
    ) : this(lines, terminalHeight, saveContext, deleteContext, loadContext, returnInteraction, headerLines, showChrome, null)

    private val readOnlyReason = asOfVersion?.let(::historicalScanReadOnlyReason)
    private val canEdit = loadContext != null && readOnlyReason == null
    private val canSave: Boolean get() = saveContext != null || loadContext?.canSaveDisplayedRecord == true
    override val promptLabel: String = "view> "
    override val introLines: List<String>
        get() = if (showChrome || outputViewport?.invoke()?.overflows(lines) == true) navigationHelp else emptyList()

    private val navigationHelp: List<String> by lazy {
        val introSaveContext = saveContext
        val commandLine = buildList {
            if (canSave) {
                val kotlinExport = introSaveContext?.kotlinGenerator != null
                val formatOptions = if (kotlinExport) {
                    "--yaml|--json|--proto|--kotlin"
                } else {
                    "--yaml|--json|--proto"
                }
                val packageSuffix = if (kotlinExport) " [--package <name>]" else ""
                val noDepsSuffix = if (introSaveContext?.supportsNoDeps == true) " [--no-deps]" else ""
                add("save <dir> [$formatOptions]$packageSuffix [--meta] [--legacy-direct]$noDepsSuffix")
            }
            if (canEdit) {
                add("load <file> [--yaml|--json|--proto] [--if-version <n>] [--meta] [--legacy-proto-schema <yaml>]")
                add("set <ref> <value> [--if-version <n>]")
                add("unset <ref> [--if-version <n>]")
                add("append <ref> <value> [--if-version <n>]")
                add("remove <ref> <value> [--if-version <n>]")
                add("undelete [--if-version <n>]")
            }
            if (deleteContext != null) {
                add("delete [--hard] [--if-version <n>]")
            }
            if (returnInteraction != null) {
                add("close")
            }
            addAll(EXIT_COMMANDS)
        }.joinToString(separator = " | ")
        listOf(
            buildString {
                append("Viewing output. Use Up/Down to scroll, PgUp/PgDn for pages, Home/End for ends, ")
                if (returnInteraction != null) {
                    append("close to return, ")
                }
                append("q/quit/exit to close.")
            },
            "Commands: $commandLine",
        )
    }

    private fun pageLayout(): PageLayout? {
        val viewport = outputViewport?.invoke()
        if (!showChrome && viewport?.overflows(lines) != true) return null
        val renderedRows = viewport?.renderedRows
        val reserved = renderedRows?.let { rows ->
            (surroundingLines ?: navigationHelp).sumOf(rows) + headerLines.sumOf(rows) +
                rows(footerLine(lines.size, lines.size, lines.size)) + 1
        } ?: (FOOTER_AND_PROMPT_LINES + headerLines.size)
        return PageLayout(max(1, (viewport?.height ?: terminalHeight) - reserved), renderedRows)
    }

    private data class PageLayout(val height: Int, val renderedRows: ((String) -> Int)?)
    private var offset: Int = 0
    private var surroundingLines: List<String>? = null
    private var statusMessage: String? = null
    private var recordChanged = false
    private var pendingDelete: DeleteOptions? = null
    private val referencePaths by lazy { loadContext?.let { collectReferencePaths(it.dataModel) }.orEmpty() }
    private val completer: InputCompleter = object : InputCompleter {
        override fun complete(input: String): String? {
            val trimmed = input.trimStart()
            if (trimmed.isEmpty()) {
                return null
            }

            val endsWithSpace = input.lastOrNull()?.isWhitespace() == true
            val tokens = trimmed.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
            val currentToken = if (endsWithSpace) "" else tokens.lastOrNull().orEmpty()

            if (pendingDelete != null) {
                return completeToken(currentToken, YES_NO_OPTIONS)
            }

            val command = tokens.first().lowercase()
            if (command == "save") {
                if (!canSave) return null
                if (tokens.size == 1 && !endsWithSpace) {
                    return completeToken(currentToken, listOf("save"))
                }
                if (currentToken.startsWith("--")) {
                    val options = buildList {
                        add("--yaml")
                        add("--json")
                        add("--proto")
                        if (saveContext?.kotlinGenerator != null) {
                            add("--kotlin")
                            add("--package")
                        }
                        add("--meta")
                        add("--legacy-direct")
                        if (saveContext?.supportsNoDeps == true) add("--no-deps")
                    }
                    return completeToken(currentToken, options)
                }
                if (endsWithSpace) {
                    return if (saveContext?.kotlinGenerator != null) "--kotlin" else "--yaml"
                }
                return null
            }

            if (command == "load") {
                if (!canEdit) return null
                if (tokens.size == 1 && !endsWithSpace) {
                    return completeToken(currentToken, listOf("load"))
                }
                if (currentToken.startsWith("--")) {
                    return completeToken(currentToken, listOf("--yaml", "--json", "--proto", "--if-version", "--meta", "--legacy-proto-schema"))
                }
                if (endsWithSpace && tokens.size > 1 && tokens.drop(1).any { !it.startsWith("--") }) {
                    return "--yaml"
                }
                return null
            }

            if (command == "set" || command == "unset" || command == "append" || command == "remove") {
                if (!canEdit) return null
                if (tokens.size == 1 && !endsWithSpace) {
                    return completeToken(currentToken, listOf(command))
                }
                if (tokens.size == 1 && endsWithSpace) {
                    return completeToken("", referencePaths)
                }
                if (tokens.size == 2 && !endsWithSpace && !currentToken.startsWith("--")) {
                    return completeToken(currentToken, referencePaths)
                }
                if (currentToken.startsWith("--")) {
                    return completeToken(currentToken, listOf("--if-version"))
                }
                return null
            }

            if (command == "undelete") {
                if (!canEdit) return null
                if (tokens.size == 1 && !endsWithSpace) {
                    return completeToken(currentToken, listOf("undelete"))
                }
                if (currentToken.startsWith("--")) {
                    return completeToken(currentToken, listOf("--if-version"))
                }
                return null
            }

            if (command == "delete") {
                if (deleteContext == null) return null
                if (currentToken.startsWith("--")) {
                    return completeToken(currentToken, listOf("--hard", "--if-version"))
                }
                return null
            }

            val commands = buildList {
                if (canSave) add("save")
                if (canEdit) {
                    add("load")
                    add("set")
                    add("unset")
                    add("append")
                    add("remove")
                    add("undelete")
                }
                if (deleteContext != null) add("delete")
                if (returnInteraction != null) add("close")
                addAll(EXIT_COMMANDS)
            }
            return completeToken(currentToken, commands)
        }
    }

    override fun inputCompleter(): InputCompleter = completer

    internal fun promptLines(surroundingLines: List<String>): List<String> {
        this.surroundingLines = surroundingLines
        return promptLines()
    }

    override fun promptLines(): List<String> {
        val layout = pageLayout() ?: return headerLines + lines
        if (lines.isEmpty()) {
            return headerLines + listOf("<no output>", footerLine(0, 0, 0))
        }

        offset = min(offset, pageStart(lines.size, layout))
        val end = pageEnd(offset, layout)
        return headerLines + lines.subList(offset, end) + footerLine(offset + 1, end, lines.size)
    }

    override fun onInput(input: String): InteractionResult {
        val trimmed = input.trim()
        pendingDelete?.let { return handleDeleteConfirmation(trimmed, it) }
        if (trimmed.isEmpty()) {
            statusMessage = null
            return InteractionResult.Stay()
        }

        val tokens = when (val parsed = CommandLineParser.parse(trimmed)) {
            is CommandLineParser.ParseResult.Success -> parsed.tokens
            is CommandLineParser.ParseResult.Error -> {
                val attempted = trimmed.takeWhile { !it.isWhitespace() }.lowercase().replaceFirstChar { it.uppercase() }
                statusMessage = "$attempted failed: ${parsed.message}"
                return InteractionResult.Stay(lines = statusLines())
            }
        }
        val command = tokens.first().lowercase()
        val arguments = tokens.drop(1)
        if (readOnlyReason != null && command in RECORD_MUTATION_COMMANDS) {
            return InteractionResult.Stay(lines = listOf(readOnlyReason))
        }

        when (command) {
            "close" -> {
                return if (returnInteraction != null && arguments.isEmpty()) {
                    leaveViewer()
                } else {
                    statusMessage = "Unknown command: close"
                    InteractionResult.Stay(lines = statusLines())
                }
            }

            "q", "quit", "exit" -> {
                if (arguments.isEmpty()) return InteractionResult.Complete(lines = emptyList())
                statusMessage = "Usage: $command"
                return InteractionResult.Stay(lines = statusLines())
            }

            "save" -> {
                if (!canSave) {
                    statusMessage = "Unknown command: save"
                    return InteractionResult.Stay(lines = statusLines())
                }
                val resolvedSaveContext = saveContext
                val parseResult = parseSaveOptions(arguments, resolvedSaveContext)
                if (parseResult is SaveOptionsResult.Error) {
                    statusMessage = parseResult.message
                    return InteractionResult.Stay(lines = statusLines())
                }

                val saveOptions = (parseResult as SaveOptionsResult.Success).options

                try {
                    statusMessage = resolvedSaveContext?.save(
                        directory = saveOptions.directory,
                        format = saveOptions.format,
                        includeMeta = saveOptions.includeMeta,
                        packageName = saveOptions.packageName,
                        noDeps = saveOptions.noDeps,
                        legacyDirect = saveOptions.legacyDirect,
                        record = loadContext,
                        asOfVersion = asOfVersion,
                    ) ?: checkNotNull(loadContext).saveDisplayedRecord(saveOptions, asOfVersion)
                } catch (e: Throwable) {
                    e.rethrowIfFatal()
                    statusMessage = "Save failed: ${e.message ?: e::class.simpleName}"
                }
                return InteractionResult.Stay(lines = statusLines())
            }

            "load" -> {
                val resolvedLoadContext = loadContext ?: run {
                    statusMessage = "Unknown command: load"
                    return InteractionResult.Stay(lines = statusLines())
                }
                val parseResult = parseLoadOptions(arguments, allowStdin = false)
                if (parseResult is LoadOptionsResult.Error) {
                    statusMessage = parseResult.message
                    return InteractionResult.Stay(lines = statusLines())
                }

                val loadOptions = (parseResult as LoadOptionsResult.Success).options

                val loadResult = try {
                    resolvedLoadContext.loadResult(
                        path = loadOptions.path,
                        format = loadOptions.format,
                        ifVersion = loadOptions.ifVersion,
                        useMeta = loadOptions.useMeta,
                        legacyProtoSchemaPath = loadOptions.legacyProtoSchemaPath,
                    )
                } catch (e: Throwable) {
                    e.rethrowIfFatal()
                    ApplyResult("Load failed: ${e.message ?: e::class.simpleName}", success = false)
                }
                return showApplyResult(loadResult)
            }

            "set", "unset", "append", "remove" -> return handleInlineEdit(command, arguments)

            "delete" -> {
                val resolvedDeleteContext = deleteContext ?: run {
                    statusMessage = "Unknown command: delete"
                    return InteractionResult.Stay(lines = statusLines())
                }
                val parseResult = parseDeleteOptions(arguments)
                if (parseResult is DeleteOptionsResult.Error) {
                    statusMessage = parseResult.message
                    return InteractionResult.Stay(lines = statusLines())
                }
                val options = (parseResult as DeleteOptionsResult.Success).options
                pendingDelete = options
                statusMessage = deletePrompt(resolvedDeleteContext.label, options.hardDelete)
                return InteractionResult.Stay(lines = statusLines())
            }

            "undelete" -> {
                val resolvedLoadContext = loadContext ?: run {
                    statusMessage = "Undelete not available for this output."
                    return InteractionResult.Stay(lines = statusLines())
                }
                val parseResult = parseVersionGuardOptions(arguments)
                if (parseResult is VersionGuardOptionsResult.Error) {
                    statusMessage = parseResult.message
                    return InteractionResult.Stay(lines = statusLines())
                }
                val options = (parseResult as VersionGuardOptionsResult.Success).options
                val result = try {
                    applyUndelete(resolvedLoadContext, options)
                } catch (e: Throwable) {
                    e.rethrowIfFatal()
                    ApplyResult(
                        "Undelete failed: ${e.message ?: e::class.simpleName}",
                        success = false,
                    )
                }
                return showApplyResult(result)
            }

            else -> {
                statusMessage = "Unknown command: $trimmed"
                return InteractionResult.Stay(lines = statusLines())
            }
        }
    }

    private fun handleInlineEdit(command: String, arguments: List<String>): InteractionResult {
        val resolvedLoadContext = loadContext ?: run {
            statusMessage = "Unknown command: $command"
            return InteractionResult.Stay(lines = statusLines())
        }

        val parseResult = parseInlineOptions(arguments, requiresValue = command != "unset")
        if (parseResult is InlineOptionsResult.Error) {
            statusMessage = parseResult.message
            return InteractionResult.Stay(lines = statusLines())
        }
        val options = (parseResult as InlineOptionsResult.Success).options

        val result = try {
            when (command) {
                "set" -> applySet(resolvedLoadContext, options)
                "unset" -> applyUnset(resolvedLoadContext, options)
                "append" -> applyAppend(resolvedLoadContext, options)
                "remove" -> applyRemove(resolvedLoadContext, options)
                else -> ApplyResult("Unknown command: $command", success = false)
            }
        } catch (e: Throwable) {
            e.rethrowIfFatal()
            ApplyResult(
                "${command.replaceFirstChar { it.uppercase() }} failed: ${e.message ?: e::class.simpleName}",
                success = false,
            )
        }

        return showApplyResult(result)
    }

    private fun showApplyResult(result: ApplyResult): InteractionResult.Stay {
        statusMessage = result.message
        if (result.success) {
            recordChanged = true
            refreshView()?.let { statusMessage = "${result.message} $it" }
        }
        return InteractionResult.Stay(lines = statusLines())
    }

    private fun refreshView(): String? {
        val resolvedLoadContext = loadContext
            ?: return "View refresh not available for this output."
        saveContext = null
        lines = resolvedLoadContext.refreshDisplayedRecord().getOrElse {
            return "View refresh failed: ${it.message ?: it::class.simpleName}"
        }
        offset = pageLayout()?.let { min(offset, pageStart(lines.size, it)) } ?: 0
        return null
    }

    private fun leaveViewer(messages: List<String> = emptyList()): InteractionResult {
        val target = returnInteraction ?: return InteractionResult.Complete(lines = messages)
        val refreshFailure = if (recordChanged) (target as? ScanViewerInteraction)?.refreshAfterRecordChange() else null
        return InteractionResult.Continue(target, messages + listOfNotNull(refreshFailure), showIntro = false)
    }

    private fun handleDeleteConfirmation(input: String, options: DeleteOptions): InteractionResult {
        val resolvedDeleteContext = deleteContext
            ?: return InteractionResult.Stay(lines = listOf("Delete not available for this output."))
        return when (input.lowercase()) {
            "yes", "y" -> {
                pendingDelete = null
                val result = try {
                    resolvedDeleteContext.delete(options, loadContext)
                } catch (e: Throwable) {
                    e.rethrowIfFatal()
                    DeleteResult(
                        lines = listOf("Delete failed: ${e.message ?: e::class.simpleName}"),
                        isError = true,
                    )
                }
                if (result.isError) {
                    InteractionResult.Stay(lines = result.lines)
                } else {
                    recordChanged = true
                    leaveViewer(result.lines)
                }
            }
            "no", "n", "cancel" -> {
                pendingDelete = null
                InteractionResult.Stay(lines = listOf("Delete cancelled."))
            }
            else -> InteractionResult.Stay(lines = listOf(deletePrompt(resolvedDeleteContext.label, options.hardDelete)))
        }
    }

    override fun onKeyPressed(key: Key): InteractionKeyResult? {
        val layout = pageLayout() ?: return null
        val previous = offset
        val maxOffset = pageStart(lines.size, layout)
        offset = min(offset, maxOffset)
        when (key) {
            Keys.Up -> offset = max(0, offset - 1)
            Keys.Down -> offset = min(maxOffset, offset + 1)
            Keys.PageUp -> offset = pageStart(offset, layout)
            Keys.PageDown -> offset = min(maxOffset, pageEnd(offset, layout))
            Keys.Home -> offset = 0
            Keys.End -> offset = maxOffset
            else -> return null
        }
        return if (offset != previous) InteractionKeyResult.Rerender else null
    }

    private fun pageEnd(start: Int, layout: PageLayout): Int {
        val rows = layout.renderedRows ?: return min(lines.size, start + layout.height)
        var index = start
        var remaining = layout.height
        while (index < lines.size) {
            remaining -= rows(lines[index])
            if (remaining < 0 && index > start) break
            index++
        }
        return index
    }

    private fun pageStart(end: Int, layout: PageLayout): Int {
        val rows = layout.renderedRows ?: return max(0, end - layout.height)
        var index = end
        var remaining = layout.height
        while (index > 0) {
            remaining -= rows(lines[index - 1])
            if (remaining < 0 && index < end) break
            index--
        }
        return index
    }

    private fun statusLines(): List<String> = statusMessage?.takeIf { it.isNotBlank() }?.let { listOf(it) } ?: emptyList()

    private fun footerLine(start: Int, end: Int, total: Int): String =
        buildString {
            append("Lines $start-$end of $total  (Up/Down PgUp/PgDn Home/End")
            if (returnInteraction != null) {
                append(" close")
            }
            append(" q/quit/exit)")
        }

    private companion object {
        private const val FOOTER_AND_PROMPT_LINES = 3
        private val EXIT_COMMANDS = listOf("q", "quit", "exit")
        private val YES_NO_OPTIONS = listOf("yes", "no")
        private val WHITESPACE_REGEX = Regex("\\s+")

        private fun completeToken(current: String, candidates: List<String>): String? {
            val match = candidates.firstOrNull { it.startsWith(current, ignoreCase = true) } ?: return null
            return match.drop(current.length)
        }
    }
}

internal class OutputViewport(
    val height: Int,
    val width: Int = Int.MAX_VALUE,
    val fitLine: (String) -> String = { it },
    val renderedRows: (String) -> Int,
) {
    fun overflows(lines: List<String>): Boolean {
        var remaining = (height - 2).coerceAtLeast(0)
        for (line in lines) {
            remaining -= renderedRows(line)
            if (remaining < 0) return true
        }
        return false
    }
}

internal val RECORD_MUTATION_COMMANDS = setOf("load", "set", "unset", "append", "remove", "delete", "undelete")
