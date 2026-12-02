package io.maryk.cli.commands

import io.maryk.cli.CliEnvironment
import io.maryk.cli.CliInputCompleter
import io.maryk.cli.CliState
import io.maryk.cli.DirectoryResolution
import io.maryk.cli.InteractionResult
import io.maryk.cli.OutputViewport
import io.maryk.cli.RocksDbStoreConnection
import io.maryk.cli.ScanViewerInteraction
import com.varabyte.kotter.foundation.input.Keys
import kotlinx.coroutines.runBlocking
import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.DeleteRequest
import maryk.core.query.requests.GetRequest
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.ScanCursor
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.createCursor
import maryk.core.query.requests.scan
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.ValuesResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.values.Values
import maryk.datastore.memory.InMemoryDataStore
import maryk.file.File
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ScanCommandTest {
    private val environment = object : CliEnvironment {
        override fun resolveDirectory(path: String): DirectoryResolution = DirectoryResolution.Success(path)
    }

    @Test
    fun completesReferenceOptionsWithAnEqualsSign() {
        val registry = CommandRegistry(connectedState(), environment).register(ScanCommand())
        val completer = CliInputCompleter(registry)

        assertEquals("lue", completer.complete("scan SimpleMarykModel --show=va"))
        assertEquals("lue", completer.complete("scan SimpleMarykModel --select va"))
        assertEquals("lue", completer.complete("scan SimpleMarykModel --order=-va"))
    }

    @Test
    fun errorsWhenNotConnected() {
        val state = CliState()

        val result = ScanCommand().execute(
            CommandContext(CommandRegistry(state, environment), state, environment),
            listOf("SimpleMarykModel"),
        )

        assertTrue(result.isError)
        assertTrue(result.lines.first().contains("Not connected"))
    }

    @Test
    fun showsUsageWhenArgumentsMissing() {
        val state = connectedState()

        val result = ScanCommand().execute(
            CommandContext(CommandRegistry(state, environment), state, environment),
            emptyList(),
        )

        assertTrue(result.isError)
        assertTrue(result.lines.first().startsWith("Usage: scan"))
    }

    @Test
    fun errorsOnUnknownOption() {
        val state = connectedState()

        val result = ScanCommand().execute(
            CommandContext(CommandRegistry(state, environment), state, environment),
            listOf("SimpleMarykModel", "--nope"),
        )

        assertTrue(result.isError)
        assertTrue(result.lines.single().contains("Unknown option"))
    }

    @Test
    fun errorsWhenLimitIsZero() {
        val state = connectedState()

        val result = ScanCommand().execute(
            CommandContext(CommandRegistry(state, environment), state, environment),
            listOf("SimpleMarykModel", "--limit", "0"),
        )

        assertTrue(result.isError)
        assertTrue(result.lines.single().contains("`--limit` must be greater than 0."))
    }

    @Test
    fun errorsWhenLimitExceedsRequestMaximum() {
        val state = connectedState()

        val result = ScanCommand().execute(
            CommandContext(CommandRegistry(state, environment), state, environment),
            listOf("SimpleMarykModel", "--limit", "100001"),
        )

        assertTrue(result.isError)
        assertTrue(result.lines.single().contains("`--limit` must be at most 100000."))
    }

    @Test
    fun errorsWhenMaxCharsTooLow() {
        val state = connectedState()

        val result = ScanCommand().execute(
            CommandContext(CommandRegistry(state, environment), state, environment),
            listOf("SimpleMarykModel", "--max-chars", "10"),
        )

        assertTrue(result.isError)
        assertTrue(result.lines.single().contains("`--max-chars` must be at least 20."))
    }

    @Test
    fun interactiveShowReportsInvalidReference() {
        val state = connectedStateWithScanRows()

        val result = ScanCommand().execute(
            CommandContext(CommandRegistry(state, environment), state, environment),
            listOf("SimpleMarykModel"),
        )

        assertFalse(result.isError)
        val interaction = state.currentInteraction
        assertTrue(interaction != null)

        val outcome = interaction.onInput("show missing")
        val stay = assertIs<InteractionResult.Stay>(outcome)
        assertTrue(stay.lines.single().startsWith("Show failed:"))
    }

    @Test
    fun interactiveShowKeepsLastValidDisplayOnFailure() {
        val state = connectedStateWithScanRows()

        val result = ScanCommand().execute(
            CommandContext(CommandRegistry(state, environment), state, environment),
            listOf("SimpleMarykModel"),
        )

        assertFalse(result.isError)
        val interaction = state.currentInteraction
        assertTrue(interaction != null)

        val first = assertIs<InteractionResult.Stay>(interaction.onInput("show value"))
        assertTrue(first.lines.single().startsWith("Display fields updated."))
        assertTrue(interaction.promptLines().any { it.contains("Show: value") })

        val failure = assertIs<InteractionResult.Stay>(interaction.onInput("show missing"))
        assertTrue(failure.lines.single().startsWith("Show failed:"))
        assertTrue(interaction.promptLines().any { it.contains("Show: value") })
    }

    @Test
    fun interactiveScanKeepsItsSelectionWithinASmallViewport() = runBlocking {
        val model = SimpleMarykModel
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to model))
        try {
            val records = (1..20).map { number -> model.create { value with "haha-$number ${"x".repeat(60)}" } }
            store.execute(model.add(*records.toTypedArray()))
            val viewport = OutputViewport(height = 10, width = 48) { line -> (line.length.coerceAtLeast(1) - 1) / 48 + 1 }
            val state = CliState().apply {
                replaceConnection(RocksDbStoreConnection("test", store))
                outputViewport = { viewport }
            }
            val registry = CommandRegistry(state, environment).register(ScanCommand())
            assertFalse(registry.execute("scan", listOf(model.Meta.name, "--show", "value")).isError)
            val scan = assertIs<ScanViewerInteraction>(state.currentInteraction)
            val intro = scan.introLines

            fun selection(): String {
                val body = scan.promptLines(intro)
                assertTrue((intro + body).sumOf(viewport.renderedRows) + 1 <= viewport.height)
                return body.single { it.startsWith("> ") }.also { assertTrue(it.length <= viewport.width) }
            }

            val first = selection()
            scan.onKeyPressed(Keys.PageDown)
            assertTrue(first != selection())
        } finally {
            store.close()
        }
    }

    @Test
    fun scanKeepsRowsAndQueryWhenReplacementRequestFails() {
        var failScan = false
        val state = connectedStateWithScanRows { if (failScan) error("unavailable") }
        val registry = CommandRegistry(state, environment).register(ScanCommand())
        assertFalse(registry.execute("scan", listOf("SimpleMarykModel")).isError)
        val scan = checkNotNull(state.currentInteraction)
        val before = scan.promptLines()
        failScan = true

        val show = assertIs<InteractionResult.Stay>(scan.onInput("show value"))
        assertEquals(listOf("Show failed: unavailable"), show.lines)
        assertEquals(before, scan.promptLines())

        val filter = assertIs<InteractionResult.Stay>(scan.onInput("filter \"!Equals { value: hello }\""))
        assertEquals(listOf("Filter failed: unavailable"), filter.lines)
        assertEquals(before, scan.promptLines())
    }

    @Test
    fun pagingRetriesTheSameCursorAfterATransientFailure() {
        val first = SimpleMarykModel.create { value with "haha-first" }
        val second = SimpleMarykModel.create { value with "haha-second" }
        val firstKey = SimpleMarykModel.key(first)
        val secondKey = SimpleMarykModel.key(second)
        var savedCursor: ScanCursor? = null
        var continuationAttempts = 0
        val store = object : FakeDataStore(mapOf(1u to SimpleMarykModel)) {
            @Suppress("UNCHECKED_CAST")
            override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP {
                val scan = request as ScanRequest<DM>
                if (scan.cursor == null) {
                    val cursor = scan.createCursor(firstKey as Key<DM>, orderKey = null)
                    savedCursor = cursor
                    return ValuesResponse(scan.dataModel, listOf(ValuesWithMetaData(firstKey, first as Values<DM>, 1uL, 1uL, false)), nextCursor = cursor) as RP
                }
                assertEquals(savedCursor, scan.cursor)
                if (continuationAttempts++ == 0) error("unavailable")
                return ValuesResponse(scan.dataModel, listOf(ValuesWithMetaData(secondKey as Key<DM>, second as Values<DM>, 1uL, 1uL, false))) as RP
            }
        }
        val state = CliState().apply { replaceConnection(RocksDbStoreConnection("test", store)) }
        val registry = CommandRegistry(state, environment).register(ScanCommand())
        assertFalse(registry.execute("scan", listOf("SimpleMarykModel", "--limit", "1")).isError)
        val scan = checkNotNull(state.currentInteraction)
        scan.onKeyPressed(Keys.Down)
        assertTrue(scan.promptLines().any { "Scan failed: unavailable" in it })
        scan.onKeyPressed(Keys.Down)
        assertEquals(2, continuationAttempts)
        assertTrue(scan.promptLines().single { it.startsWith("> ") }.contains("haha-second"))
    }

    @Test
    fun keepsTheSelectedRecordOnALaterPageAfterEditingFromTheScan() = runBlocking {
        val model = SimpleMarykModel
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to model))
        try {
            val records = (1..5).map { number -> model.create { value with "haha-$number" } }
            store.execute(model.add(*records.toTypedArray()))
            val thirdKey = store.execute(model.scan(limit = 3u, allowTableScan = true)).values.last().key
            val state = CliState().apply { replaceConnection(RocksDbStoreConnection("test", store)) }
            val registry = CommandRegistry(state, environment).register(ScanCommand())
            assertFalse(registry.execute("scan", listOf(model.Meta.name, "--limit", "2", "--show", "value")).isError)
            val scan = assertIs<ScanViewerInteraction>(state.currentInteraction)
            repeat(2) { scan.onKeyPressed(Keys.Down) }
            assertTrue(scan.promptLines().single { it.startsWith("> ") }.contains(thirdKey.toString()))

            val editor = assertIs<InteractionResult.Continue>(scan.onInput("get")).next
            assertIs<InteractionResult.Stay>(editor.onInput("set value haha-edited"))
            assertEquals(scan, assertIs<InteractionResult.Continue>(editor.onInput("close")).next)

            val selected = scan.promptLines().single { it.startsWith("> ") }
            assertTrue(selected.contains(thirdKey.toString()))
            assertTrue(selected.contains("value=haha-edited"))
        } finally {
            store.close()
        }
    }

    @Test
    fun pagingSkipsAPageContainingOnlyAnAlreadyVisibleRecord() {
        val first = SimpleMarykModel.create { value with "haha-first" }
        val moved = SimpleMarykModel.create { value with "haha-moved" }
        val second = SimpleMarykModel.create { value with "haha-second" }
        val firstKey = SimpleMarykModel.key(first)
        val secondKey = SimpleMarykModel.key(second)
        val store = object : FakeDataStore(mapOf(1u to SimpleMarykModel)) {
            @Suppress("UNCHECKED_CAST")
            override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP {
                val scan = request as ScanRequest<DM>
                val originalKey = firstKey as Key<DM>
                val firstCursor = scan.createCursor(originalKey, orderKey = byteArrayOf(1))
                val movedCursor = scan.createCursor(originalKey, orderKey = byteArrayOf(2))
                return when (scan.cursor) {
                    null -> ValuesResponse(
                        scan.dataModel,
                        listOf(ValuesWithMetaData(originalKey, first as Values<DM>, 1uL, 1uL, false)),
                        nextCursor = firstCursor,
                    )
                    firstCursor -> ValuesResponse(
                        scan.dataModel,
                        listOf(ValuesWithMetaData(originalKey, moved as Values<DM>, 1uL, 2uL, false)),
                        nextCursor = movedCursor,
                    )
                    else -> ValuesResponse(
                        scan.dataModel,
                        listOf(ValuesWithMetaData(secondKey as Key<DM>, second as Values<DM>, 1uL, 1uL, false)),
                    )
                } as RP
            }
        }
        val state = CliState().apply { replaceConnection(RocksDbStoreConnection("test", store)) }
        val registry = CommandRegistry(state, environment).register(ScanCommand())
        assertFalse(registry.execute("scan", listOf("SimpleMarykModel", "--limit", "1")).isError)
        val scan = assertIs<ScanViewerInteraction>(state.currentInteraction)
        scan.onKeyPressed(Keys.Down)
        val lines = scan.promptLines()
        assertTrue(lines.single { it.startsWith("> ") }.contains("haha-second"))
        assertEquals(1, lines.count { firstKey.toString() in it })
        assertTrue(lines.none { "haha-moved" in it })
    }

    @Test
    fun currentScanRefreshesAfterNestedEditDeleteAndRestore() = runBlocking {
        val model = SimpleMarykModel
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to model))
        try {
            val original = model.create { value with "haha-before" }
            assertIs<AddSuccess<*>>(store.execute(model.add(original)).statuses.single())
            val state = CliState().apply { replaceConnection(RocksDbStoreConnection("test", store)) }
            val registry = CommandRegistry(state, environment).register(ScanCommand())
            assertFalse(registry.execute("scan", listOf("SimpleMarykModel", "--include-deleted", "--show", "value")).isError)
            val scan = checkNotNull(state.currentInteraction)

            val editor = assertIs<InteractionResult.Continue>(scan.onInput("get")).next
            assertIs<InteractionResult.Stay>(editor.onInput("set value haha-after"))
            assertEquals(scan, assertIs<InteractionResult.Continue>(editor.onInput("close")).next)
            assertTrue(scan.promptLines().any { "value=haha-after" in it })

            val deleteViewer = assertIs<InteractionResult.Continue>(scan.onInput("get")).next
            assertIs<InteractionResult.Stay>(deleteViewer.onInput("delete"))
            val returned = assertIs<InteractionResult.Continue>(deleteViewer.onInput("yes"))
            assertEquals(scan, returned.next)
            assertTrue(returned.lines.single().startsWith("Deleted"))
            assertTrue(scan.promptLines().any { "[deleted]" in it })

            val restored = assertIs<InteractionResult.Stay>(scan.onInput("undelete"))
            assertTrue(restored.lines.single().startsWith("Restored"))
            assertTrue(scan.promptLines().none { "[deleted]" in it })
            assertTrue(scan.promptLines().any { "value=haha-after" in it })
        } finally {
            store.close()
        }
    }

    @Test
    fun scanStartupReportsDataStoreFailure() {
        val state = connectedStateWithFailingScan()

        val result = ScanCommand().execute(
            CommandContext(CommandRegistry(state, environment), state, environment),
            listOf("SimpleMarykModel"),
        )

        assertFalse(result.isError)
        val interaction = state.currentInteraction
        assertTrue(interaction != null)
        assertTrue(interaction.promptLines().any { it.startsWith("Scan failed: boom") })
    }

    @Test
    fun oneShotScanReportsDataStoreFailure() {
        val state = connectedStateWithFailingScan().apply { isOneShotMode = true }

        val result = ScanCommand().execute(
            CommandContext(CommandRegistry(state, environment), state, environment),
            listOf("SimpleMarykModel"),
        )

        assertTrue(result.isError)
        assertEquals(listOf("Scan failed: boom"), result.lines)
    }

    @Test
    fun interactiveUndeleteReportsDataStoreFailure() {
        val state = connectedStateWithFailingUndelete()

        val result = ScanCommand().execute(
            CommandContext(CommandRegistry(state, environment), state, environment),
            listOf("SimpleMarykModel"),
        )

        assertFalse(result.isError)
        val interaction = state.currentInteraction
        assertTrue(interaction != null)

        val outcome = interaction.onInput("undelete")
        val stay = assertIs<InteractionResult.Stay>(outcome)
        assertEquals(listOf("Restore failed: boom"), stay.lines)
    }

    @Test
    fun interactiveDeleteKeepsTheConfirmedKeyAndRevisionWhenSelectionChanges() {
        val first = SimpleMarykModel.create { value with "first" }
        val second = SimpleMarykModel.create { value with "second" }
        val firstKey = SimpleMarykModel.key(first)
        val secondKey = SimpleMarykModel.key(second)
        var deletedKey: Key<SimpleMarykModel>? = null
        var expectedVersion: ULong? = null
        val store = object : FakeDataStore(
            dataModelsById = mapOf(1u to SimpleMarykModel),
        ) {
            @Suppress("UNCHECKED_CAST")
            override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(
                request: RQ,
            ): RP = when (request) {
                is ScanRequest<*> -> ValuesResponse(
                    dataModel = request.dataModel,
                    values = listOf(
                        ValuesWithMetaData(
                            key = firstKey as Key<DM>,
                            values = first as Values<DM>,
                            firstVersion = 1uL,
                            lastVersion = 2uL,
                            isDeleted = false,
                        ),
                        ValuesWithMetaData(
                            key = secondKey as Key<DM>,
                            values = second as Values<DM>,
                            firstVersion = 1uL,
                            lastVersion = 3uL,
                            isDeleted = false,
                        ),
                    ),
                ) as RP
                is DeleteRequest<*> -> {
                    deletedKey = request.keys.single() as Key<SimpleMarykModel>
                    expectedVersion = request.lastVersion
                    throw IllegalStateException("stop after capturing request")
                }
                else -> throw IllegalStateException("Unexpected request: ${request::class.simpleName}")
            }
        }
        val state = CliState().apply {
            replaceConnection(RocksDbStoreConnection("/data/store", store))
        }
        val result = ScanCommand().execute(
            CommandContext(CommandRegistry(state, environment), state, environment),
            listOf("SimpleMarykModel"),
        )
        assertFalse(result.isError)
        val interaction = checkNotNull(state.currentInteraction)

        val confirmation = assertIs<InteractionResult.Stay>(interaction.onInput("delete --hard"))
        assertTrue(confirmation.lines.single().contains("$firstKey (hard)"))
        interaction.onKeyPressed(Keys.Down)
        assertEquals(confirmation.lines, assertIs<InteractionResult.Stay>(interaction.onInput(" ")).lines)
        interaction.onInput("yes")

        assertEquals(firstKey, deletedKey)
        assertEquals(2uL, expectedVersion)
    }

    @Test
    fun liveScanRejectsExportAfterAnExternalChangeUntilTheRecordIsReopened() = runBlocking {
        val model = SimpleMarykModel
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to model))
        val original = model.create { value with "haha-before" }
        val key = model.key(original)
        val directory = "build/tmp/live-scan-save-$key"
        var exportPath: String? = null
        try {
            assertIs<AddSuccess<*>>(store.execute(model.add(key to original)).statuses.single())
            val state = CliState().apply { replaceConnection(RocksDbStoreConnection("test", store)) }
            val registry = CommandRegistry(state, environment).register(ScanCommand())
            assertFalse(registry.execute("scan", listOf(model.Meta.name, "--show", "value")).isError)
            val scan = assertIs<ScanViewerInteraction>(state.currentInteraction)
            val save = "save $directory --yaml"
            val initial = assertIs<InteractionResult.Stay>(scan.onInput(save)).lines.single()
            assertTrue(initial.startsWith("Saved to "), initial)
            val path = initial.removePrefix("Saved to ")
            exportPath = path
            val initialContents = checkNotNull(File.readText(path))
            assertTrue("haha-before" in initialContents)

            val externalChange = model.change(key.change(Change(model.ref { value } with "haha-after")))
            assertIs<ChangeSuccess<*>>(store.execute(externalChange).statuses.single())
            val stale = assertIs<InteractionResult.Stay>(scan.onInput(save)).lines.single()
            assertTrue("changed since the scan" in stale, stale)
            assertEquals(initialContents, File.readText(path))

            val reopened = assertIs<InteractionResult.Continue>(scan.onInput("get")).next
            assertTrue(reopened.promptLines().any { "haha-after" in it })
            assertTrue(assertIs<InteractionResult.Stay>(reopened.onInput(save)).lines.single().startsWith("Saved to "))
            assertTrue("haha-after" in checkNotNull(File.readText(path)))
        } finally {
            exportPath?.let(File::delete)
            File.delete(directory)
            store.close()
        }
    }

    @Test
    fun historicalScanUsesTheSameVersionForReadsAndRejectsWrites() {
        val values = SimpleMarykModel.create { value with "haha-historical" }
        val key = SimpleMarykModel.key(values)
        val versions = mutableListOf<ULong?>()
        val store = object : FakeDataStore(mapOf(1u to SimpleMarykModel)) {
            @Suppress("UNCHECKED_CAST")
            override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP {
                val version = when (request) {
                    is ScanRequest<*> -> request.toVersion
                    is GetRequest<*> -> request.toVersion
                    else -> error("Unexpected request: $request")
                }
                versions.add(version)
                return ValuesResponse(
                    request.dataModel,
                    listOf(ValuesWithMetaData(key as Key<DM>, values as Values<DM>, 1uL, 3uL, false)),
                ) as RP
            }
        }
        val state = CliState().apply { replaceConnection(RocksDbStoreConnection("test", store)) }
        val registry = CommandRegistry(state, environment).register(ScanCommand())
        assertFalse(registry.execute("scan", listOf("SimpleMarykModel", "--to-version", "7")).isError)
        val scan = checkNotNull(state.currentInteraction)
        val view = assertIs<InteractionResult.Continue>(scan.onInput("get")).next
        assertTrue(view.promptLines().any { "haha-historical" in it })
        assertTrue(assertIs<InteractionResult.Stay>(view.onInput("set value haha-new")).lines.single().contains("read-only"))
        assertTrue(assertIs<InteractionResult.Stay>(scan.onInput("load record.yaml")).lines.single().contains("read-only"))
        val output = assertIs<InteractionResult.Stay>(scan.onInput("save build/tmp/historical-$key --yaml")).lines.single()
        assertTrue(output.startsWith("Saved to "), output)
        assertTrue(output.endsWith(".at-7.yaml"), output)
        assertTrue(checkNotNull(File.readText(output.removePrefix("Saved to "))).contains("haha-historical"))
        assertEquals(listOf<ULong?>(7uL, 7uL, 7uL), versions)
        assertIs<InteractionResult.Complete>(scan.onInput("close"))
    }

    private fun connectedState(): CliState {
        val store = FakeDataStore(
            dataModelsById = mapOf(1u to SimpleMarykModel),
        )
        return CliState().apply {
            replaceConnection(RocksDbStoreConnection("/data/store", store))
        }
    }

    private fun connectedStateWithScanRows(onScan: () -> Unit = {}): CliState {
        val values = SimpleMarykModel.create {
            value with "hello"
        }
        val key = SimpleMarykModel.key(values)
        val store = object : FakeDataStore(
            dataModelsById = mapOf(1u to SimpleMarykModel),
        ) {
            @Suppress("UNCHECKED_CAST")
            override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(
                request: RQ,
            ): RP {
                onScan()
                val scanRequest = request as ScanRequest<DM>
                val response = ValuesResponse(
                    dataModel = scanRequest.dataModel,
                    values = listOf(
                        ValuesWithMetaData(
                            key = key as Key<DM>,
                            values = values as Values<DM>,
                            firstVersion = 1uL,
                            lastVersion = 1uL,
                            isDeleted = false,
                        ),
                    ),
                )
                return response as RP
            }
        }
        return CliState().apply {
            replaceConnection(RocksDbStoreConnection("/data/store", store))
        }
    }

    private fun connectedStateWithFailingScan(): CliState {
        val store = object : FakeDataStore(
            dataModelsById = mapOf(1u to SimpleMarykModel),
        ) {
            override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(
                request: RQ,
            ): RP {
                throw IllegalStateException("boom")
            }
        }
        return CliState().apply {
            replaceConnection(RocksDbStoreConnection("/data/store", store))
        }
    }

    private fun connectedStateWithFailingUndelete(): CliState {
        val values = SimpleMarykModel.create {
            value with "hello"
        }
        val key = SimpleMarykModel.key(values)
        val store = object : FakeDataStore(
            dataModelsById = mapOf(1u to SimpleMarykModel),
        ) {
            @Suppress("UNCHECKED_CAST")
            override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(
                request: RQ,
            ): RP {
                if (request is ScanRequest<*>) {
                    val response = ValuesResponse(
                        dataModel = request.dataModel,
                        values = listOf(
                            ValuesWithMetaData(
                                key = key as Key<DM>,
                                values = values as Values<DM>,
                                firstVersion = 1uL,
                                lastVersion = 1uL,
                                isDeleted = true,
                            ),
                        ),
                    )
                    return response as RP
                }
                throw IllegalStateException("boom")
            }
        }
        return CliState().apply {
            replaceConnection(RocksDbStoreConnection("/data/store", store))
        }
    }
}
