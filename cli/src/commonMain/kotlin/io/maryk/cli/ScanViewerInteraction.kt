package io.maryk.cli

import com.varabyte.kotter.foundation.input.InputCompleter
import com.varabyte.kotter.foundation.input.Key
import com.varabyte.kotter.foundation.input.Keys
import kotlinx.coroutines.runBlocking
import maryk.core.models.IsRootDataModel
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.IsSerializablePropertyDefinition
import maryk.core.properties.definitions.wrapper.IsValueDefinitionWrapper
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.types.Key as MarykKey
import maryk.core.query.RequestContext
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.filters.And
import maryk.core.query.filters.IsFilter
import maryk.core.query.orders.IsOrder
import maryk.core.query.changes.ObjectSoftDeleteChange
import io.maryk.cli.formatDeleteResult
import maryk.core.query.changes.change
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.scan
import maryk.core.query.requests.ScanCursor
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.ValuesResponse
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DoesNotExist
import maryk.core.query.responses.statuses.ServerFail
import maryk.core.query.responses.statuses.ValidationFail
import maryk.core.models.serializers.IsDataModelSerializer
import maryk.core.values.Values
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.rethrowIfFatal
import maryk.datastore.shared.runCatchingNonFatal
import maryk.yaml.YamlWriter
import kotlin.math.max
import kotlin.math.min

class ScanViewerInteraction(
    private val dataModel: IsRootDataModel,
    private val dataStore: IsDataStore,
    private val requestContext: RequestContext,
    private val startKey: MarykKey<IsRootDataModel>?,
    private val includeStart: Boolean,
    private val toVersion: ULong?,
    private val filterSoftDeleted: Boolean,
    where: IsFilter?,
    private val order: IsOrder?,
    private var selectPaths: List<String>,
    private var displayPaths: List<String>,
    private var selectGraph: RootPropRefGraph<IsRootDataModel>?,
    private val pageSize: UInt,
    private val maxLineChars: Int,
    private val terminalHeight: Int,
) : CliInteraction {
    internal var outputViewport: (() -> OutputViewport)? = null
    private val readOnlyReason = toVersion?.let(::historicalScanReadOnlyReason)
    override val promptLabel: String = "scan> "
    override val introLines: List<String>
        get() {
            val viewport = outputViewport?.invoke() ?: return fullIntro
            return if (fullIntro.sumOf(viewport.renderedRows) >= viewport.height / 2) {
                listOf("Use arrows, Page Up/Down, or close.")
            } else fullIntro
        }

    private val fullIntro: List<String> = buildList {
        add("Scanning ${dataModel.Meta.name}. Use Up/Down to move, PgUp/PgDn for pages, close or q to exit.")
        val commands = buildList {
            add("get")
            add("save <dir> [--yaml|--json|--proto] [--meta] [--legacy-direct]")
            if (readOnlyReason == null) {
                add("load <file> [--yaml|--json|--proto] [--if-version <n>] [--meta]")
                add("delete [--hard] [--if-version <n>]")
                add("undelete [--if-version <n>]")
            }
            add("filter <expr>")
            add("show <refs>")
        }
        add("Commands: ${commands.joinToString(" | ")}")
    }

    private var currentWhere: IsFilter? = where

    private var rows = mutableListOf<ValuesWithMetaData<IsRootDataModel>>()
    private val loadedKeys = mutableSetOf<MarykKey<IsRootDataModel>>()
    private var surroundingLines: List<String>? = null
    private var selectedIndex = 0
    private var offset = 0
    private var nextCursor: ScanCursor? = null
    private var loadedPages = 1
    private var endReached = false
    private var statusMessage: String? = null
    private var statusInPrompt = false
    private var pendingDelete: PendingDelete? = null
    private var displayFields: List<DisplayField> = emptyList()
    private val referencePaths by lazy { collectReferencePaths(dataModel) }

    private val completer: InputCompleter = object : InputCompleter {
        override fun complete(input: String): String? {
            val trimmed = input.trimStart()
            if (trimmed.isEmpty()) return null
            val tokens = trimmed.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
            val endsWithSpace = input.lastOrNull()?.isWhitespace() == true
            val currentToken = if (endsWithSpace) "" else tokens.lastOrNull().orEmpty()

            if (pendingDelete != null) {
                return completeToken(currentToken, YES_NO_OPTIONS)
            }

            val commands = listOf("get", "save", "load", "delete", "undelete", "filter", "show", "close", "q", "quit", "exit")
                .filterNot { readOnlyReason != null && it in RECORD_MUTATION_COMMANDS }
            if (tokens.size == 1 && !endsWithSpace) {
                return completeToken(currentToken, commands)
            }

            val command = tokens.first().lowercase()
            if (readOnlyReason != null && command in RECORD_MUTATION_COMMANDS) return null
            when (command) {
                "save" -> {
                    if (tokens.size == 1 && !endsWithSpace) {
                        return completeToken(currentToken, listOf("save"))
                    }
                    if (currentToken.startsWith("--")) {
                        return completeToken(currentToken, listOf("--yaml", "--json", "--proto", "--meta", "--legacy-direct"))
                    }
                    if (endsWithSpace) {
                        return "--yaml"
                    }
                }
                "load" -> {
                    if (tokens.size == 1 && !endsWithSpace) {
                        return completeToken(currentToken, listOf("load"))
                    }
                    if (currentToken.startsWith("--")) {
                        return completeToken(currentToken, listOf("--yaml", "--json", "--proto", "--if-version", "--meta", "--legacy-proto-schema"))
                    }
                    if (endsWithSpace && tokens.size > 1 && tokens.drop(1).any { !it.startsWith("--") }) {
                        return "--yaml"
                    }
                }
                "delete" -> {
                    if (tokens.size == 1 && !endsWithSpace) {
                        return completeToken(currentToken, listOf("delete"))
                    }
                    if (currentToken.startsWith("--")) {
                        return completeToken(currentToken, listOf("--hard", "--if-version"))
                    }
                }
                "undelete" -> {
                    if (tokens.size == 1 && !endsWithSpace) {
                        return completeToken(currentToken, listOf("undelete"))
                    }
                    if (currentToken.startsWith("--")) {
                        return completeToken(currentToken, listOf("--if-version"))
                    }
                }
                "show" -> {
                    if (tokens.size == 1 && !endsWithSpace) {
                        return completeToken(currentToken, listOf("show"))
                    }
                    if (tokens.size == 1 && endsWithSpace) {
                        return completeReferenceListToken("", referencePaths)
                    }
                    if (tokens.size >= 2) {
                        return completeReferenceListToken(currentToken, referencePaths)
                    }
                }
            }
            return null
        }
    }

    init {
        try {
            displayFields = resolveDisplayFields(displayPaths)
            selectGraph = updateSelectGraph(displayPaths)
            replaceRows(fetchPage().getOrThrow())
        } catch (e: Throwable) {
            e.rethrowIfFatal()
            statusMessage = "Scan failed: ${e.message ?: e::class.simpleName}"
            statusInPrompt = true
            endReached = true
            rows = mutableListOf()
        }
    }

    override fun inputCompleter(): InputCompleter = completer

    internal fun promptLines(surroundingLines: List<String>): List<String> {
        this.surroundingLines = surroundingLines
        return promptLines()
    }

    override fun promptLines(): List<String> {
        val headerLines = buildHeaderLines()
        val viewport = outputViewport?.invoke()
        val viewHeight = viewHeight(headerLines, viewport)
        val maxOffset = max(0, rows.size - viewHeight)
        offset = offset.coerceIn(max(0, selectedIndex + 1 - viewHeight), min(selectedIndex, maxOffset))

        val lines = buildList {
            addAll(headerLines)
            if (rows.isEmpty()) {
                add("<no results>")
            } else {
                val end = min(rows.size, offset + viewHeight)
                for (index in offset until end) {
                    val row = rows[index]
                    val isSelected = index == selectedIndex
                    val line = formatRow(row, isSelected, min(maxLineChars, viewport?.width ?: maxLineChars))
                    add(viewport?.fitLine?.invoke(line) ?: line)
                }
                add(footerLine(offset + 1, min(rows.size, offset + viewHeight), rows.size))
            }
            if (statusInPrompt) {
                statusMessage?.let { add(it) }
                statusInPrompt = false
            }
        }
        return lines
    }

    override fun onInput(input: String): InteractionResult {
        val trimmed = input.trim()
        pendingDelete?.let { return handleDeleteConfirmation(trimmed, it) }
        if (trimmed.isEmpty()) {
            statusMessage = null
            return InteractionResult.Stay()
        }

        val tokens = when (val args = CommandLineParser.parse(trimmed)) {
            is CommandLineParser.ParseResult.Success -> args.tokens
            is CommandLineParser.ParseResult.Error -> {
                statusMessage = "Command parse error: ${args.message}"
                return InteractionResult.Stay(lines = statusLines())
            }
        }

        if (tokens.isEmpty()) return InteractionResult.Stay()
        val command = tokens.first().lowercase()
        val arguments = tokens.drop(1)

        if (readOnlyReason != null && command in RECORD_MUTATION_COMMANDS) {
            return InteractionResult.Stay(lines = listOf(readOnlyReason))
        }

        return when (command) {
            "close", "q", "quit", "exit" -> InteractionResult.Complete(lines = emptyList())
            "get" -> handleGet()
            "save" -> handleSave(arguments)
            "load" -> handleLoad(arguments)
            "delete" -> handleDelete(arguments)
            "undelete" -> handleUndelete(arguments)
            "filter" -> handleFilter(arguments)
            "show" -> handleShow(arguments)
            else -> {
                statusMessage = "Unknown command: $command"
                InteractionResult.Stay(lines = statusLines())
            }
        }
    }

    override fun onKeyPressed(key: Key): InteractionKeyResult? {
        if (rows.isEmpty()) return null
        val viewHeight = viewHeight(buildHeaderLines())
        when (key) {
            Keys.Up -> moveSelection(-1, viewHeight)
            Keys.Down -> moveSelection(1, viewHeight)
            Keys.PageUp -> moveSelection(-viewHeight, viewHeight)
            Keys.PageDown -> moveSelection(viewHeight, viewHeight)
            Keys.Home -> {
                selectedIndex = 0
                offset = 0
            }
            Keys.End -> {
                selectedIndex = rows.size - 1
                offset = max(0, rows.size - viewHeight)
            }
            else -> return null
        }

        return InteractionKeyResult.Rerender
    }

    private fun moveSelection(delta: Int, viewHeight: Int) {
        val target = (selectedIndex + delta).coerceAtLeast(0)
        val threshold = max(1, viewHeight / 3)
        if (delta > 0 && !endReached && target >= rows.size - threshold) {
            loadNextPage()
        }
        selectedIndex = target.coerceAtMost(rows.lastIndex)
        if (selectedIndex < offset) {
            offset = selectedIndex
        } else if (selectedIndex >= offset + viewHeight) {
            offset = selectedIndex - viewHeight + 1
        }
    }

    private fun handleGet(): InteractionResult {
        val row = currentRow() ?: return InteractionResult.Stay(lines = listOf("No row selected."))
        val label = "${dataModel.Meta.name} ${row.key}"
        val loadContext = LoadContext(
            label = label,
            dataModel = dataModel,
            key = row.key,
            dataStore = dataStore,
            includeDeleted = !filterSoftDeleted,
        )
        val lines = loadContext.refreshDisplayedRecord(toVersion).getOrElse {
            statusMessage = "Get failed: ${it.message ?: it::class.simpleName}"
            return InteractionResult.Stay(lines = statusLines())
        }
        val deleteContext = if (readOnlyReason == null) loadContext.deleteContext() else null
        val viewer = OutputViewerInteraction(
            lines = lines,
            terminalHeight = terminalHeight,
            deleteContext = deleteContext,
            loadContext = loadContext,
            returnInteraction = this,
            asOfVersion = toVersion,
            outputViewport = outputViewport,
        )
        return InteractionResult.Continue(viewer, showIntro = true)
    }

    private fun handleSave(arguments: List<String>): InteractionResult {
        val row = currentRow() ?: return InteractionResult.Stay(lines = listOf("No row selected."))
        val options = parseSaveOptions(arguments, saveContext = null)
        if (options is SaveOptionsResult.Error) {
            statusMessage = options.message
            return InteractionResult.Stay(lines = statusLines())
        }
        val saveOptions = (options as SaveOptionsResult.Success).options

        val loadContext = LoadContext(
            label = "${dataModel.Meta.name} ${row.key}",
            dataModel = dataModel,
            key = row.key,
            dataStore = dataStore,
            includeDeleted = !filterSoftDeleted,
        )
        statusMessage = try {
            val record = loadContext.readRecord(toVersion)
                ?: error("No data found for key ${row.key} in ${dataModel.Meta.name}.")
            check(toVersion != null || (record.firstVersion == row.firstVersion && record.lastVersion == row.lastVersion)) {
                "The record changed since the scan. Use get to review and save the current record."
            }
            RecordExport(dataModel, record).save(loadContext.exportFileStem(toVersion), saveOptions)
        } catch (e: Throwable) {
            e.rethrowIfFatal()
            "Save failed: ${e.message ?: e::class.simpleName}"
        }
        return InteractionResult.Stay(lines = statusLines())
    }

    private fun handleLoad(arguments: List<String>): InteractionResult {
        val row = currentRow() ?: return InteractionResult.Stay(lines = listOf("No row selected."))
        val options = parseLoadOptions(arguments, allowStdin = false)
        if (options is LoadOptionsResult.Error) {
            statusMessage = options.message
            return InteractionResult.Stay(lines = statusLines())
        }
        val loadOptions = (options as LoadOptionsResult.Success).options

        val loadContext = LoadContext(
            label = "${dataModel.Meta.name} ${row.key}",
            dataModel = dataModel,
            key = row.key,
            dataStore = dataStore,
            includeDeleted = !filterSoftDeleted,
        ).withDisplayedVersion(row.lastVersion)
        val result = try {
            loadContext.loadResult(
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
        val refreshFailure = if (result.success) refreshAfterRecordChange() else null
        statusMessage = listOfNotNull(result.message, refreshFailure).joinToString(" ")
        return InteractionResult.Stay(lines = statusLines())
    }

    private fun handleDelete(arguments: List<String>): InteractionResult {
        val options = parseDeleteOptions(arguments)
        if (options is DeleteOptionsResult.Error) {
            statusMessage = options.message
            return InteractionResult.Stay(lines = statusLines())
        }
        val resolved = (options as DeleteOptionsResult.Success).options
        val row = currentRow() ?: return InteractionResult.Stay(lines = listOf("No row selected."))
        pendingDelete = PendingDelete(row.key, resolved.hardDelete, resolved.ifVersion ?: row.lastVersion)
        statusMessage = deletePrompt("${dataModel.Meta.name} ${row.key}", resolved.hardDelete)
        return InteractionResult.Stay(lines = statusLines())
    }

    private fun handleUndelete(arguments: List<String>): InteractionResult {
        val row = rows.getOrNull(selectedIndex) ?: return InteractionResult.Stay(lines = listOf("No row selected."))
        val parseResult = parseVersionGuardOptions(arguments)
        if (parseResult is VersionGuardOptionsResult.Error) {
            statusMessage = parseResult.message
            return InteractionResult.Stay(lines = statusLines())
        }
        val options = (parseResult as VersionGuardOptionsResult.Success).options
        val label = "${dataModel.Meta.name} ${row.key}"
        val request = dataModel.change(
            row.key.change(ObjectSoftDeleteChange(false), lastVersion = options.ifVersion ?: row.lastVersion)
        )
        val response: ChangeResponse<IsRootDataModel> = try {
            runBlocking { dataStore.execute(request) }
        } catch (e: Throwable) {
            e.rethrowIfFatal()
            statusMessage = "Restore failed: ${e.message ?: e::class.simpleName}"
            return InteractionResult.Stay(lines = statusLines())
        }
        val status = response.statuses.firstOrNull()
        statusMessage = when (status) {
            is ChangeSuccess -> listOfNotNull(
                "Restored $label (version ${status.version}).",
                refreshAfterRecordChange(),
            ).joinToString(" ")
            is DoesNotExist -> "Restore failed: $label does not exist."
            is ValidationFail -> status.exceptions.joinToString(
                prefix = "Restore failed: ",
                separator = "; "
            ) { it.message ?: it.toString() }
            is ServerFail -> "Restore failed: ${status.reason}"
            null -> "Restore failed: no response status for $label."
            else -> "Restore failed: ${status.statusType}"
        }
        return InteractionResult.Stay(lines = statusLines())
    }

    private fun handleFilter(arguments: List<String>): InteractionResult {
        if (arguments.isEmpty()) {
            statusMessage = "Filter requires an expression."
            return InteractionResult.Stay(lines = statusLines())
        }
        val raw = arguments.joinToString(" ")
        val filter = try {
            ScanQueryParser.parseFilter(dataModel, raw)
        } catch (e: Throwable) {
            e.rethrowIfFatal()
            statusMessage = "Filter failed: ${e.message ?: e::class.simpleName}"
            return InteractionResult.Stay(lines = statusLines())
        }

        val combined = when (val existing = currentWhere) {
            null -> filter
            is And -> And(existing.filters + filter)
            else -> And(existing, filter)
        }
        val response = fetchPage(where = combined).getOrElse {
            statusMessage = "Filter failed: ${it.message ?: it::class.simpleName}"
            return InteractionResult.Stay(lines = statusLines())
        }
        currentWhere = combined
        replaceRows(response)
        statusMessage = "Filter added."
        return InteractionResult.Stay(lines = statusLines())
    }

    private fun handleShow(arguments: List<String>): InteractionResult {
        if (arguments.isEmpty()) {
            statusMessage = "Show requires one or more references."
            return InteractionResult.Stay(lines = statusLines())
        }
        try {
            val newDisplayPaths = ScanQueryParser.parseReferencePaths(arguments)
            val newDisplayFields = resolveDisplayFields(newDisplayPaths)
            val newSelectGraph = updateSelectGraph(newDisplayPaths)
            val response = fetchPage(select = newSelectGraph).getOrThrow()
            displayPaths = newDisplayPaths
            displayFields = newDisplayFields
            selectGraph = newSelectGraph
            replaceRows(response)
        } catch (e: Throwable) {
            e.rethrowIfFatal()
            statusMessage = "Show failed: ${e.message ?: e::class.simpleName}"
            return InteractionResult.Stay(lines = statusLines())
        }
        statusMessage = "Display fields updated."
        return InteractionResult.Stay(lines = statusLines())
    }

    private fun replaceRows(response: ValuesResponse<IsRootDataModel>) =
        replaceRows(response.values.toMutableList(), response.nextCursor, pages = 1, selection = 0)

    private fun replaceRows(
        refreshedRows: MutableList<ValuesWithMetaData<IsRootDataModel>>,
        cursor: ScanCursor?,
        pages: Int,
        selection: Int,
    ) {
        rows = refreshedRows
        loadedKeys.clear()
        refreshedRows.forEach { loadedKeys.add(it.key) }
        nextCursor = cursor
        loadedPages = pages
        endReached = rows.isEmpty() || cursor == null
        selectedIndex = selection.coerceIn(0, rows.lastIndex.coerceAtLeast(0))
        offset = min(offset, selectedIndex).coerceAtLeast(selectedIndex + 1 - viewHeight(buildHeaderLines()))
    }

    private fun viewHeight(headerLines: List<String>, viewport: OutputViewport? = outputViewport?.invoke()): Int {
        if (viewport == null) return max(1, terminalHeight - FOOTER_AND_PROMPT_LINES - headerLines.size)
        val measuredRows = viewport.renderedRows
        val externalRows = surroundingLines.orEmpty().sumOf(measuredRows)
        val footerRows = measuredRows(footerLine(rows.size, rows.size, rows.size))
        return max(1, viewport.height - headerLines.sumOf(measuredRows) - externalRows - footerRows - 2)
    }

    internal fun refreshAfterRecordChange(): String? {
        val selectedKey = currentRow()?.key
        val refreshedRows = mutableListOf<ValuesWithMetaData<IsRootDataModel>>()
        val refreshedKeys = mutableSetOf<MarykKey<IsRootDataModel>>()
        var cursor: ScanCursor? = null
        var pages = 0
        // Refresh the loaded window with new cursors. A change can affect filtering or ordering.
        do {
            val response = fetchPage(cursor).getOrElse {
                // A confirmed change can invalidate both the displayed rows and the old cursor.
                replaceRows(mutableListOf(), null, pages = 1, selection = 0)
                return "Scan refresh failed: ${it.message ?: it::class.simpleName}"
            }
            appendNewRows(refreshedRows, refreshedKeys, response.values)
            pages++
            cursor = response.nextCursor.takeIf { response.values.isNotEmpty() }
        } while (cursor != null && pages < loadedPages)
        val selection = refreshedRows.indexOfFirst { it.key == selectedKey }
        replaceRows(refreshedRows, cursor, pages, selection.takeIf { it >= 0 } ?: selectedIndex)
        return null
    }

    private fun loadNextPage() {
        val initialSize = rows.size
        val skippedKeys = mutableSetOf<MarykKey<IsRootDataModel>>()
        while (!endReached) {
            val response = fetchPage(cursor = nextCursor).getOrElse {
                statusMessage = "Scan failed: ${it.message ?: it::class.simpleName}"
                statusInPrompt = true
                return
            }
            appendNewRows(rows, loadedKeys, response.values)
            loadedPages++
            nextCursor = response.nextCursor
            endReached = response.values.isEmpty() || nextCursor == null
            if (rows.size > initialSize) return
            // Concurrent writes can move the same record across more than one cursor.
            if (response.values.any { !skippedKeys.add(it.key) }) return
        }
    }

    private fun appendNewRows(
        target: MutableList<ValuesWithMetaData<IsRootDataModel>>,
        keys: MutableSet<MarykKey<IsRootDataModel>>,
        page: List<ValuesWithMetaData<IsRootDataModel>>,
    ) {
        for (row in page) {
            if (keys.add(row.key)) target.add(row)
        }
    }

    private fun fetchPage(
        cursor: ScanCursor? = null,
        where: IsFilter? = currentWhere,
        select: RootPropRefGraph<IsRootDataModel>? = selectGraph,
    ): Result<ValuesResponse<IsRootDataModel>> = runCatchingNonFatal {
        val request = dataModel.scan(
            startKey = startKey.takeIf { cursor == null },
            select = select,
            where = where,
            order = order,
            limit = pageSize,
            includeStart = cursor == null && includeStart,
            toVersion = toVersion,
            filterSoftDeleted = filterSoftDeleted,
            allowTableScan = true,
            cursor = cursor,
        )
        runBlocking { dataStore.execute(request) }
    }

    private fun resolveDisplayFields(paths: List<String>): List<DisplayField> {
        if (paths.isEmpty()) {
            return emptyList()
        }
        return paths.map { path ->
            val reference = dataModel.getPropertyReferenceByName(path, requestContext)
            DisplayField(path, reference)
        }
    }

    private fun updateSelectGraph(paths: List<String>): RootPropRefGraph<IsRootDataModel>? {
        val merged = (selectPaths + paths).distinct()
        return ScanQueryParser.parseSelectGraph(dataModel, merged)
    }

    private fun formatRow(row: ValuesWithMetaData<IsRootDataModel>, selected: Boolean, limit: Int = maxLineChars): String {
        val prefix = if (selected) ">" else " "
        val label = if (row.isDeleted) "$prefix [deleted] ${row.key}" else "$prefix ${row.key}"
        val summary = buildSummary(row.values, limit - label.length - 1)
        val base = if (summary.isBlank()) label else "$label $summary"
        return truncate(base, limit)
    }

    private fun buildSummary(values: Values<IsRootDataModel>, summaryLimit: Int): String {
        if (summaryLimit <= 0) return ""

        if (displayFields.isEmpty()) {
            @Suppress("UNCHECKED_CAST")
            val serializer = dataModel.Serializer as IsDataModelSerializer<
                Values<IsRootDataModel>, IsRootDataModel, IsPropertyContext,
                >
            val compact = compactTextPrefix(summaryLimit + 1) { append ->
                serializer.writeJson(values, YamlWriter(append), context = requestContext)
            }
            return truncate(compact, summaryLimit)
        }

        val builder = StringBuilder()
        for (field in displayFields) {
            val separator = if (builder.isEmpty()) "" else " | "
            val remaining = summaryLimit - builder.length - separator.length
            if (remaining <= 0) break
            @Suppress("UNCHECKED_CAST")
            val reference = field.reference as IsPropertyReference<Any, IsPropertyDefinition<Any>, Any>
            val value = values[reference]
            val formatted = formatValue(field.reference, value, limit = remaining - field.path.length)
            val segment = "${field.path}=$formatted"
            if (segment.length > remaining) {
                if (builder.isEmpty()) {
                    builder.append(truncate(segment, remaining))
                }
                break
            }
            builder.append(separator)
            builder.append(segment)
        }
        return builder.toString()
    }

    private fun formatValue(
        reference: IsPropertyReference<*, IsPropertyDefinition<*>, *>,
        value: Any?,
        limit: Int,
    ): String {
        if (value == null) return "null"
        val definition = reference.propertyDefinition
        val serializable = when (definition) {
            is IsSerializablePropertyDefinition<*, *> -> {
                @Suppress("UNCHECKED_CAST")
                definition as IsSerializablePropertyDefinition<Any, IsPropertyContext>
            }
            is IsValueDefinitionWrapper<*, *, *, *> -> {
                @Suppress("UNCHECKED_CAST")
                definition.definition as? IsSerializablePropertyDefinition<Any, IsPropertyContext>
            }
            else -> null
        }
        return compactTextPrefix(limit) { append ->
            if (serializable != null) {
                serializable.writeJsonValue(value, YamlWriter(append), null)
            } else {
                append(value.toString())
            }
        }
    }

    private fun buildHeaderLines(): List<String> {
        val lines = mutableListOf<String>()
        val base = buildString {
            append("Scan ${dataModel.Meta.name} (${rows.size}")
            if (endReached) append(", end reached")
            append(")")
        }
        lines.add(base)
        readOnlyReason?.let(lines::add)
        currentWhere?.let { lines.add("Where: $it") }
        order?.let { lines.add("Order: $it") }
        if (displayPaths.isNotEmpty()) {
            lines.add("Show: ${displayPaths.joinToString(", ")}")
        }
        return lines
    }

    internal fun snapshotLines(
        includeHeader: Boolean = true,
        includeFooter: Boolean = false,
        includeSelection: Boolean = true,
    ): List<String> {
        val lines = mutableListOf<String>()
        if (includeHeader) {
            lines.addAll(buildHeaderLines())
        }
        if (rows.isEmpty()) {
            lines.add("<no results>")
            return lines
        }
        rows.forEachIndexed { index, row ->
            lines.add(formatRow(row, includeSelection && index == selectedIndex))
        }
        if (includeFooter) {
            lines.add(footerLine(1, rows.size, rows.size))
        }
        return lines
    }

    internal fun failureMessage(): String? = statusMessage?.takeIf { it.startsWith("Scan failed:") }

    private fun currentRow() = rows.getOrNull(selectedIndex)

    private fun handleDeleteConfirmation(input: String, pending: PendingDelete): InteractionResult {
        val label = "${dataModel.Meta.name} ${pending.key}"
        return when (input.lowercase()) {
            "yes", "y" -> {
                pendingDelete = null
                val result = try {
                    val request = dataModel.delete(
                        pending.key,
                        hardDelete = pending.hardDelete,
                        lastVersion = pending.lastVersion,
                    )
                    val response = runBlocking { dataStore.execute(request) }
                    formatDeleteResult(response, label, pending.hardDelete)
                } catch (e: Throwable) {
                    e.rethrowIfFatal()
                    DeleteResult(listOf("Delete failed: ${e.message ?: e::class.simpleName}"), isError = true)
                }
                val refreshFailure = if (!result.isError) refreshAfterRecordChange() else null
                statusMessage = (result.lines + listOfNotNull(refreshFailure)).joinToString(" ")
                InteractionResult.Stay(lines = statusLines())
            }
            "no", "n", "cancel" -> {
                pendingDelete = null
                InteractionResult.Stay(lines = listOf("Delete cancelled."))
            }
            else -> InteractionResult.Stay(lines = listOf(deletePrompt(label, pending.hardDelete)))
        }
    }

    private fun statusLines(): List<String> = statusMessage?.takeIf { it.isNotBlank() }?.let { listOf(it) } ?: emptyList()

    private fun truncate(value: String, limit: Int): String {
        if (value.length <= limit) return value
        val suffix = if (limit > 3) "..." else ""
        val cut = limit - suffix.length
        val safeCut = if (value.getOrNull(cut - 1)?.isHighSurrogate() == true) cut - 1 else cut
        return value.take(safeCut) + suffix
    }

    private fun footerLine(start: Int, end: Int, total: Int): String =
        "Rows $start-$end of $total  (Up/Down PgUp/PgDn Home/End q/quit/exit)"

    private data class PendingDelete(
        val key: MarykKey<IsRootDataModel>,
        val hardDelete: Boolean,
        val lastVersion: ULong,
    )

    private data class DisplayField(
        val path: String,
        val reference: IsPropertyReference<*, IsPropertyDefinition<*>, *>,
    )

    private companion object {
        private const val FOOTER_AND_PROMPT_LINES = 3
        private val YES_NO_OPTIONS = listOf("yes", "no")
        private val WHITESPACE_REGEX = Regex("\\s+")

        private fun completeToken(current: String, candidates: List<String>): String? {
            val match = candidates.firstOrNull { it.startsWith(current, ignoreCase = true) } ?: return null
            return match.drop(current.length)
        }
    }
}

internal fun historicalScanReadOnlyReason(version: ULong) = "Historical scans are read-only (as of version $version)."
