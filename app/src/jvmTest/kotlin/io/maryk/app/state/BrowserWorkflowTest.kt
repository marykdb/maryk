package io.maryk.app.state

import io.maryk.app.config.StoreConnector
import io.maryk.app.config.StoreDefinition
import io.maryk.app.config.StoreKind
import io.maryk.app.data.AggregationBucket
import io.maryk.app.data.AggregationDefinition
import io.maryk.app.data.AggregationMetric
import io.maryk.app.data.ApplyResult
import io.maryk.app.data.DataExportFormat
import io.maryk.app.data.DataImportScope
import io.maryk.app.data.ImportPreview
import io.maryk.app.data.aggregationLimitHint
import io.maryk.app.data.dataExportFileName
import io.maryk.app.data.exportModelDataToFolder
import io.maryk.app.data.parseValuesFromYaml
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import maryk.core.aggregations.metric.ValueCountResponse
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.string
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.change
import maryk.core.query.createRequestContext
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.datastore.rocksdb.RocksDBDataStore
import maryk.json.JsonWriter
import maryk.sql.SqlValue
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BrowserWorkflowTest {
    @Test
    fun invalidYamlRecordEditReportsFailureWithoutWriting() = withBrowser { browser, _ ->
        val first = browser.scanResults.first()
        browser.openRecord(first)
        waitFor { browser.recordDetails?.key == first.key }
        browser.updateRecordEditor("@\n")
        browser.applyRecordChanges()
        waitFor { browser.lastActionMessage.orEmpty().contains("Update failed:") }
        val store = assertNotNull(browser.activeConnection).dataStore
        val model = store.dataModelsById.getValue(1u)
        assertEquals("first", store.execute(model.get(first.key)).values.single().values.original(2u))
    }

    @Test
    fun editingAProjectedRowUsesTheFullRecordAndItsOwnKeyAndVersion() = withBrowser { browser, _ ->
        val first = browser.scanResults[0]
        val second = browser.scanResults[1]
        browser.openRecord(first)
        waitFor { browser.recordDetails?.key == first.key }

        val editing = CompletableDeferred<RecordEditTarget>()
        browser.openRecordForEditing(second.copy(values = second.values.copyWithValue(2u, Unit))) {
            editing.complete(it)
        }
        val target = withTimeout(5_000) { editing.await() }
        assertEquals(second.key, target.details.key)
        assertEquals("second", target.details.values.original(2u))

        browser.openRecord(first)
        waitFor { browser.recordDetails?.key == first.key }
        suspend fun save(name: String): ApplyResult {
            val completion = CompletableDeferred<ApplyResult>()
            val changes = parseValuesFromYaml(target.details.model, "label: $name").toChanges().toList()
            browser.applyRecordChanges(target, changes) {
                completion.complete(it)
            }
            return withTimeout(5_000) { completion.await() }
        }

        val saved = save("changed")
        assertTrue(saved.success, saved.message)
        val stale = save("stale edit")
        assertFalse(stale.success, stale.message)
        val store = assertNotNull(browser.activeConnection).dataStore
        val model = target.details.model
        assertEquals("first", store.execute(model.get(first.key)).values.single().values.original(2u))
        assertEquals("changed", store.execute(model.get(second.key)).values.single().values.original(2u))
        assertEquals(first.key, browser.recordDetails?.key)
    }

    @Test
    fun modelSelectionImportsTheSameSnapshotThatWasDetected() = withBrowser(queueTransfers = true) { browser, folder ->
        val path = folder.resolve("arbitrary-name.json")
        val anotherPath = folder.resolve("another-name.json")
        Files.writeString(path, importRecord(3u, "original"))
        Files.writeString(anotherPath, importRecord(4u, "second file"))
        browser.startImportFromPath(path.toString())
        assertFalse(browser.canOpenImportDialog)
        browser.startImportFromPath(anotherPath.toString())
        waitFor { browser.dataImportModelDialog != null }
        assertEquals(path.toString(), browser.dataImportModelDialog?.path)
        assertFalse(browser.canOpenImportDialog)
        Files.writeString(path, importRecord(3u, "replacement"))
        assertEquals(ImportReview(ImportPreview(1), null), browser.reviewPreparedImport(1u).getOrThrow())

        browser.importPreparedData(1u)
        var closedDuringImport = false
        browser.requestClose { closedDuringImport = true }
        assertFalse(closedDuringImport)
        assertTrue(browser.lastActionMessage.orEmpty().contains("A write is in progress"))
        browser.startImportFromPath(anotherPath.toString())
        waitFor { browser.exportToastMessage == "Imported 1 record." }
        waitFor { browser.modelRowCount(1u)?.count == 3 }
        val store = assertNotNull(browser.activeConnection).dataStore
        val model = store.dataModelsById.getValue(1u)
        val key = WorkflowRecord.key(record(3u, "original"))
        assertEquals("original", store.execute(model.get(key)).values.single().values.original(2u))
        val anotherKey = WorkflowRecord.key(record(4u, "second file"))
        assertTrue(store.execute(model.get(anotherKey)).values.isEmpty())
        assertNull(browser.dataImportModelDialog)
        assertTrue(browser.canOpenImportDialog)
    }

    @Test
    fun importReviewCountsRecordsAndRejectsHistoryForAPopulatedModel() = withBrowser { browser, folder ->
        val store = assertNotNull(browser.activeConnection).dataStore
        val model = store.dataModelsById.getValue(1u)
        val first = browser.scanResults.first()
        val changes = parseValuesFromYaml(model, "label: edited").toChanges()
        store.execute(model.change(first.key.change(*changes)))
        for (format in DataExportFormat.entries) {
            for (history in listOf(false, true)) {
                exportModelDataToFolder(store, model, format, folder.toString(), history)
                val file = folder.resolve(dataExportFileName(model, format, history))
                browser.startImportFromPath(file.toString())
                waitFor { browser.dataImportModelDialog != null }
                val review = browser.reviewPreparedImport(1u).getOrThrow()
                assertEquals(ImportPreview(2, if (history) 3 else null), review.preview, format.label)
                if (history) assertTrue(review.problem.orEmpty().contains("empty"), review.problem)
                else assertNull(review.problem)
                browser.clearDataImportModelDialog()
            }
        }
        assertEquals("edited", store.execute(model.get(first.key)).values.single().values.original(2u))
    }

    @Test
    fun historyReviewAllowsRestoringIntoAnEmptyModel() = withBrowser { browser, folder ->
        val source = assertNotNull(browser.activeConnection).dataStore
        val model = source.dataModelsById.getValue(1u)
        val first = browser.scanResults.first()
        val edits = parseValuesFromYaml(model, "label: edited").toChanges()
        source.execute(model.change(first.key.change(*edits)))
        exportModelDataToFolder(source, model, DataExportFormat.JSON, folder.toString(), includeVersionHistory = true)
        val path = folder.resolve(dataExportFileName(model, DataExportFormat.JSON, true))
        val database = folder.resolve("target").toString()
        RocksDBDataStore.open(relativePath = database, dataModelsById = mapOf(1u to WorkflowRecord)).close()
        browser.disconnect()
        browser.connect(StoreDefinition("copy", "Copy", StoreKind.ROCKS_DB, database))
        waitFor { browser.activeConnection?.definition?.id == "copy" }
        val target = assertNotNull(browser.activeConnection).dataStore

        browser.startImportFromPath(path.toString())
        waitFor { browser.dataImportModelDialog != null }
        val review = browser.reviewPreparedImport(1u).getOrThrow()
        assertEquals(ImportReview(ImportPreview(2, 3), null), review)
        assertTrue(target.execute(target.dataModelsById.getValue(1u).get(first.key)).values.isEmpty())
        browser.importPreparedData(1u)
        waitFor { browser.exportToastMessage == "Imported 2 records." }
        val copied = target.dataModelsById.getValue(1u)
        assertEquals("edited", target.execute(copied.get(first.key)).values.single().values.original(2u))
        assertEquals(2, loadAllChanges(target, copied, first.key).size)
    }

    @Test
    fun reviewReadsTheEntireFileWithoutAddingAnyRecords() = withBrowser { browser, folder ->
        val file = folder.resolve("invalid.json")
        val valid = importRecord(3u, "valid")
        Files.writeString(file, "[$valid, {\"unknownProperty\": true}]")
        browser.startImportFromPath(file.toString())
        waitFor { browser.dataImportModelDialog != null }
        assertTrue(browser.reviewPreparedImport(1u).isFailure)
        assertNotNull(browser.dataImportModelDialog)
        val store = assertNotNull(browser.activeConnection).dataStore
        val model = store.dataModelsById.getValue(1u)
        assertTrue(store.execute(model.get(WorkflowRecord.key(record(3u, "valid")))).values.isEmpty())
    }

    @Test
    fun invalidDocumentImportReviewReportsTheParseFailure() = withBrowser { browser, folder ->
        for ((extension, contents) in listOf("yaml" to "@\n", "json" to "{")) {
            val file = folder.resolve("invalid.$extension")
            Files.writeString(file, contents)
            browser.startImportFromPath(file.toString())
            waitFor { browser.dataImportModelDialog != null }
            val review = browser.reviewPreparedImport(1u)
            assertTrue(review.isFailure, extension)
            assertNotNull(browser.dataImportModelDialog)
            browser.clearDataImportModelDialog()
        }
    }

    @Test
    fun directImportRejectsMalformedYamlBeforeWriting() = withBrowser { browser, folder ->
        val file = folder.resolve("invalid-direct.yaml")
        Files.writeString(file, "@\n")
        browser.importData(1u, DataExportFormat.YAML, DataImportScope.SINGLE, path = file.toString())
        waitFor { browser.lastActionMessage.orEmpty().startsWith("Import failed:") }
        val store = assertNotNull(browser.activeConnection).dataStore
        val model = store.dataModelsById.getValue(1u)
        assertEquals(2, store.execute(model.scan(allowTableScan = true)).values.size)
    }

    @Test
    fun aRecognizedFilenameSuggestsTheModelButDoesNotImportUntilConfirmed() = withBrowser { browser, folder ->
        val connection = assertNotNull(browser.activeConnection)
        val model = connection.dataStore.dataModelsById.getValue(1u)
        val filename = dataExportFileName(model, DataExportFormat.JSON, includeVersionHistory = false)
        val path = folder.resolve(filename)
        Files.writeString(path, "[${importRecord(8u, "new")} ]")
        val key = WorkflowRecord.key(record(8u, "new"))

        browser.startImportFromPath(path.toString())
        waitFor { browser.dataImportModelDialog != null }
        assertEquals(1u, browser.suggestedImportModelId)
        assertTrue(connection.dataStore.execute(model.get(key)).values.isEmpty())
        browser.clearDataImportModelDialog()
        assertTrue(connection.dataStore.execute(model.get(key)).values.isEmpty())

        browser.startImportFromPath(path.toString())
        waitFor { browser.dataImportModelDialog != null }
        browser.importPreparedData(1u)
        waitFor { browser.exportToastMessage == "Imported 1 record." }
        assertEquals("new", connection.dataStore.execute(model.get(key)).values.single().values.original(2u))
    }

    @Test
    fun catalogCountFollowsBrowserWritesAndExplicitRefresh() = withBrowser { browser, _ ->
        waitFor { browser.modelRowCount(1u)?.count == 2 }
        val model = assertNotNull(browser.currentDataModel())
        browser.addRecord(parseValuesFromYaml(model, "id: 3\nlabel: new"), null)
        waitFor { browser.modelRowCount(1u)?.count == 3 && browser.scanResults.size == 3 }

        browser.deleteRow(browser.scanResults.first())
        waitFor { browser.modelRowCount(1u)?.count == 2 && browser.scanResults.size == 2 }

        val store = assertNotNull(browser.activeConnection).dataStore
        store.execute(model.add(parseValuesFromYaml(model, "id: 4\nlabel: external")))
        browser.refreshBrowser()
        waitFor { browser.modelRowCount(1u)?.count == 3 && browser.scanResults.size == 3 }
    }

    @Test
    fun committedSqlWritesRefreshCatalogAndRowsWhileStagingDoesNot() = withBrowser { browser, _ ->
        waitFor { browser.modelRowCount(1u)?.count == 2 }
        browser.sqlConsole.writeMode = true
        suspend fun execute(statement: String) {
            browser.sqlConsole.updateEditor(statement)
            browser.runSql(0)
            waitFor { !browser.sqlConsole.running }
            assertNull(browser.sqlConsole.error, browser.sqlConsole.message)
        }

        execute("BEGIN")
        execute("INSERT INTO WorkflowRecord (id, label) VALUES (3, 'staged')")
        assertEquals(2, browser.modelRowCount(1u)?.count)
        assertEquals(2, browser.scanResults.size)
        execute("COMMIT")
        waitFor { browser.modelRowCount(1u)?.count == 3 && browser.scanResults.size == 3 }

        execute("INSERT INTO WorkflowRecord (id, label) VALUES (4, 'committed')")
        waitFor { browser.modelRowCount(1u)?.count == 4 && browser.scanResults.size == 4 }
    }

    @Test
    fun failedConnectionRetainsItsTargetAndCanBeRetriedInTheSameBrowser() = runBlocking {
        val folder = Files.createTempDirectory("maryk-browser-retry-")
        val database = RocksDBDataStore.open(relativePath = folder.toString(), dataModelsById = mapOf(1u to WorkflowRecord))
        val browser = BrowserState(StoreConnector(), this)
        val definition = StoreDefinition("held", "Held store", StoreKind.ROCKS_DB, folder.toString())
        var released = false
        try {
            browser.connect(definition)
            waitFor { !browser.isConnecting }
            assertNull(browser.activeConnection)
            assertTrue(assertNotNull(browser.connectionError).contains("RocksDB is in use"))
            assertEquals(definition, browser.requestedStore)

            database.close()
            released = true
            browser.retryConnection()
            waitFor { !browser.isConnecting }
            assertNull(browser.connectionError, browser.lastActionMessage)
            assertEquals(definition, browser.activeConnection?.definition)
        } finally {
            browser.disconnect()
            if (!released) database.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun referenceOpensARecordOutsideTheActiveFilter() = withBrowser { browser, _ ->
        val first = browser.scanResults[0]
        val second = browser.scanResults[1]
        browser.updateFilterText("!Equals {id: 1}")
        waitFor { !browser.isScanning }
        assertNull(browser.scanError)
        assertEquals(listOf(first.key), browser.scanResults.map { it.key })
        browser.openRecord(browser.scanResults.single())
        waitFor { browser.recordDetails?.key == first.key }

        browser.openReferenceById(1u, second.key)
        waitFor { browser.recordDetails?.key == second.key && !browser.isScanning }

        assertEquals(listOf(first.key), browser.scanResults.map { it.key })
        assertEquals("second", browser.recordDetails?.values?.original(2u))
        browser.backToReferenceTarget()
        waitFor { browser.recordDetails?.key == first.key }
    }

    @Test
    fun scanErrorClearsWhenTheFilterIsCorrected() = withBrowser { browser, _ ->
        browser.updateFilterText("!Equals {unknownField: 1}")
        waitFor { !browser.isScanning }
        assertTrue(assertNotNull(browser.scanError).startsWith("Filter error:"))
        assertEquals(ScanRecovery.EDIT_FILTER, browser.scanRecovery)
        assertFalse(browser.canLoadMoreScanResults())

        browser.updateFilterText("")
        waitFor { !browser.isScanning }
        assertNull(browser.scanError)
        assertNull(browser.scanRecovery)
        assertEquals(2, browser.scanResults.size)
    }

    @Test
    fun malformedYamlFilterReportsAnErrorAndRecovers() = withBrowser { browser, _ ->
        browser.updateFilterText("@")
        waitFor { !browser.isScanning }
        assertTrue(assertNotNull(browser.scanError).startsWith("Filter error:"))
        assertEquals(ScanRecovery.EDIT_FILTER, browser.scanRecovery)
        browser.updateFilterText("")
        waitFor { !browser.isScanning }
        assertNull(browser.scanError)
        assertEquals(2, browser.scanResults.size)
    }

    @Test
    fun invalidSortCanReturnToKeyOrderWithoutLosingTheFilter() = withBrowser { browser, _ ->
        browser.updateFilterText("!Equals {id: 2}")
        browser.updateOrderFields("unknownField")
        waitFor { !browser.isScanning }
        assertEquals(ScanRecovery.RESET_ORDER, browser.scanRecovery)
        browser.updateOrderFields("")
        waitFor { !browser.isScanning }
        assertNull(browser.scanRecovery)
        assertEquals("second", browser.scanResults.single().values.original(2u))
    }

    @Test
    fun hardDeleteRejectsAnOutdatedRowAndAllowsTheReviewedVersion() = withBrowser { browser, _ ->
        val row = browser.scanResults.first()
        val store = assertNotNull(browser.activeConnection).dataStore
        val model = store.dataModelsById.getValue(1u)
        val changes = parseValuesFromYaml(model, "label: concurrently changed").toChanges()
        store.execute(model.change(row.key.change(*changes)))

        browser.deleteRow(row, hardDelete = true)
        waitFor { !browser.isDeleting }
        assertTrue(browser.lastActionMessage.orEmpty().contains("Expected version"))
        assertEquals("concurrently changed", store.execute(model.get(row.key)).values.single().values.original(2u))

        browser.scanFromStart()
        waitFor { !browser.isScanning }
        browser.deleteRow(browser.scanResults.first { it.key == row.key }, hardDelete = true)
        waitFor { !browser.isDeleting }
        assertTrue(store.execute(model.get(row.key, filterSoftDeleted = false)).values.isEmpty())
    }

    @Test
    fun historicalDatesOutsideTheHlcRangeAreRejected() = runBlocking<Unit> {
        val browser = BrowserState(StoreConnector(), this)
        browser.updateTimeTravelEnabled(true)
        browser.updateTimeTravelTime("12:00")
        browser.updateTimeTravelDate("1969-12-30")
        assertNotNull(browser.timeTravelInputError)
        browser.updateTimeTravelDate("2600-01-01")
        assertNotNull(browser.timeTravelInputError)
        browser.updateTimeTravelDate("2026-01-01")
        assertNull(browser.timeTravelInputError)
        assertNotNull(browser.currentTimeTravelVersion())
    }

    @Test
    fun historyOpensTheExactRevisionInTheGridInspectorAndSqlUntilReturningToLiveData() = withBrowser { browser, _ ->
        val store = assertNotNull(browser.activeConnection).dataStore
        val model = store.dataModelsById.getValue(1u)
        val row = browser.scanResults.first()
        val changes = parseValuesFromYaml(model, "label: edited").toChanges()
        store.execute(model.change(row.key.change(*changes)))
        browser.openRecord(row)
        waitFor { browser.historyChanges.size == 2 }
        val firstVersion = browser.historyChanges.minOf { it.version }
        browser.viewRevision(firstVersion - 1uL)
        assertFalse(browser.timeTravelEnabled)

        browser.sqlConsole.writeMode = true
        browser.viewRevision(firstVersion)
        assertFalse(browser.sqlConsole.writeMode)
        assertFalse(browser.canViewRevision)
        waitFor { !browser.isWorking && browser.historyChanges.size == 1 }
        assertEquals(firstVersion, browser.currentTimeTravelVersion())
        assertEquals(firstVersion, browser.timeTravelRevision)
        assertEquals(firstVersion.toString(), browser.scanConfig.toVersion)
        assertEquals("first", browser.scanResults.first().values.original(2u))
        assertEquals("first", browser.recordDetails?.values?.original(2u))
        browser.sqlConsole.updateEditor("SELECT label FROM WorkflowRecord WHERE id = 1")
        browser.runSql(0)
        waitFor { !browser.sqlConsole.running }
        assertNull(browser.sqlConsole.error)
        assertEquals(SqlValue.Text("first"), browser.sqlConsole.rows.single()[0])

        browser.updateTimeTravelEnabled(false)
        waitFor { !browser.isWorking && browser.historyChanges.size == 2 }
        assertNull(browser.timeTravelRevision)
        assertNull(browser.currentTimeTravelVersion())
        assertTrue(browser.sqlConsole.rows.isEmpty())
        assertEquals("edited", browser.scanResults.first().values.original(2u))
        assertEquals("edited", browser.recordDetails?.values?.original(2u))
    }

    @Test
    fun exactRevisionsStayWithTheConnectionAndKeepTheDatePickerIndependent() = withBrowser { browser, _ ->
        browser.updateTimeTravelDate("2000-01-01")
        browser.updateTimeTravelTime("14:30")
        browser.openRecord(browser.scanResults.first())
        waitFor { browser.historyChanges.isNotEmpty() }
        val revision = browser.historyChanges.single().version
        browser.viewRevision(revision)
        waitFor { browser.timeTravelVersion == revision && !browser.isWorking }
        browser.updateTimeTravelEnabled(false)
        browser.updateTimeTravelEnabled(true)
        waitFor { !browser.isWorking }
        assertNull(browser.timeTravelRevision)
        assertEquals("2000-01-01", browser.timeTravelDate)
        assertEquals("14:30", browser.timeTravelTime)
        assertTrue(assertNotNull(browser.currentTimeTravelVersion()) < revision)
        assertTrue(browser.scanResults.isEmpty())
        browser.updateTimeTravelEnabled(false)
        waitFor { !browser.isWorking && browser.historyChanges.isNotEmpty() }
        browser.viewRevision(revision)
        browser.disconnect()
        assertNull(browser.timeTravelRevision)
        assertFalse(browser.timeTravelEnabled)
        assertNull(browser.currentTimeTravelVersion())
    }

    @Test
    fun timeTravelClearsThePreviousRecordAndRestoresSelectionWhenReturningToLiveData() = withBrowser { browser, _ ->
        val row = browser.scanResults.first()
        browser.openRecord(row)
        waitFor { browser.historyChanges.isNotEmpty() }
        assertEquals(row.key, browser.recordDetails?.key)

        browser.updateTimeTravelEnabled(true)
        assertTrue(browser.timeTravelTime.isNotBlank())
        browser.updateTimeTravelDate("invalid")
        assertNotNull(browser.timeTravelInputError)
        assertNull(browser.recordDetails)
        assertTrue(browser.historyChanges.isEmpty())

        browser.updateTimeTravelDate("2000-01-01")
        waitFor { !browser.isWorking }
        assertNull(browser.timeTravelInputError)
        assertNull(browser.recordDetails)
        assertTrue(browser.historyChanges.isEmpty())
        assertEquals("Record not found at the selected time.", browser.recordReadNotice?.message)
        assertNull(browser.lastActionMessage)

        browser.updateTimeTravelEnabled(false)
        waitFor { browser.historyChanges.isNotEmpty() }
        assertEquals(row.key, browser.recordDetails?.key)
        assertNull(browser.recordReadNotice)
    }

    @Test
    fun modelAndAllDataExportsUseTheSelectedHistoricalCutoff() = withBrowser(queueTransfers = true) { browser, folder ->
        val model = assertNotNull(browser.currentDataModel())
        val filename = dataExportFileName(model, DataExportFormat.JSON, includeVersionHistory = false)
        val single = Files.createDirectory(folder.resolve("single"))
        val all = Files.createDirectory(folder.resolve("all"))
        browser.exportModelData(1u, DataExportFormat.JSON, single.toString())
        var closedDuringExport = false
        browser.requestClose { closedDuringExport = true }
        assertFalse(closedDuringExport)
        assertTrue(browser.lastActionMessage.orEmpty().contains("An export is in progress"))
        waitFor { browser.exportToastMessage?.startsWith("Exported ") == true }
        assertTrue(Files.readString(single.resolve(filename)).contains("first"))

        browser.updateTimeTravelEnabled(true)
        browser.updateTimeTravelDate("invalid")
        browser.exportModelData(1u, DataExportFormat.JSON, single.toString())
        assertNull(browser.exportToastMessage)
        assertTrue(Files.readString(single.resolve(filename)).contains("first"))

        browser.updateTimeTravelDate("2000-01-01")
        waitFor { !browser.isWorking }
        assertNotNull(browser.currentTimeTravelVersion())
        browser.exportModelData(1u, DataExportFormat.JSON, single.toString())
        waitFor { !browser.isWorking }
        assertTrue(browser.exportToastMessage?.startsWith("Exported ") == true, browser.lastActionMessage)
        assertEquals("[]", Files.readString(single.resolve(filename)).filterNot(Char::isWhitespace))

        browser.clearExportToast()
        browser.exportAllData(DataExportFormat.JSON, all.toString())
        waitFor { !browser.isWorking }
        assertTrue(browser.exportToastMessage?.startsWith("Exported all data") == true, browser.lastActionMessage)
        val exportRoot = all.resolve(".maryk-export")
        val revision = Files.readString(exportRoot.resolve("current")).trim()
        val exported = exportRoot.resolve("revisions").resolve(revision).resolve(filename)
        assertEquals("[]", Files.readString(exported).filterNot(Char::isWhitespace))
    }

    @Test
    fun changingAnAggregationDefinitionClearsThePreviousResult() = withBrowser { browser, _ ->
        browser.addAggregationDefinition(
            AggregationDefinition("count", "Records", AggregationBucket.NONE, "", AggregationMetric.VALUE_COUNT, "label"),
        )
        browser.runAggregations()
        waitFor { !browser.isAggregating }
        assertNotNull(browser.aggregationResult, browser.aggregationStatus)

        browser.updateAggregationLimit(1)

        assertNull(browser.aggregationResult)
        assertNull(browser.aggregationStatus)
    }

    @Test
    fun aggregationRejectsAnInvalidLimitAndReportsTheSampleSize() = withBrowser { browser, _ ->
        browser.addAggregationDefinition(
            AggregationDefinition("count", "Records", AggregationBucket.NONE, "", AggregationMetric.VALUE_COUNT, "label"),
        )
        browser.updateAggregationLimit(0)
        browser.runAggregations()
        assertFalse(browser.isAggregating)
        assertNull(browser.aggregationResult)
        assertEquals(aggregationLimitHint, browser.aggregationStatus)

        browser.updateAggregationLimit(1)
        browser.runAggregations()
        waitFor { !browser.isAggregating }
        val result = assertNotNull(browser.aggregationResult, browser.aggregationStatus)
        assertEquals(1uL, (result.namedAggregations.getValue("Records") as ValueCountResponse<*>).value)
        assertEquals("Based on 1 matching record · limit reached", browser.aggregationStatus)
    }

    @Test
    fun savingARecordInvalidatesTheVisibleAggregation() = withBrowser { browser, _ ->
        browser.addAggregationDefinition(
            AggregationDefinition("count", "Records", AggregationBucket.NONE, "", AggregationMetric.VALUE_COUNT, "label"),
        )
        browser.runAggregations()
        waitFor { browser.aggregationResult != null && !browser.isAggregating }

        val model = assertNotNull(browser.currentDataModel())
        browser.addRecord(parseValuesFromYaml(model, "id: 3\nlabel: third"), key = null)
        waitFor { browser.scanResults.size == 3 && !browser.isWorking }
        assertNull(browser.aggregationResult)
        assertEquals("Data changed. Run again to update the results.", browser.aggregationStatus)

        browser.runAggregations()
        waitFor { !browser.isAggregating }
        val result = assertNotNull(browser.aggregationResult, browser.aggregationStatus)
        assertEquals(3uL, (result.namedAggregations.getValue("Records") as ValueCountResponse<*>).value)
    }

    @Test
    fun inspectorDeletionKeepsTheKeyAndVersionFromTheConfirmation() = withBrowser { browser, _ ->
        val first = browser.scanResults[0]
        val second = browser.scanResults[1]
        browser.openRecord(first)
        waitFor { browser.recordDetails?.key == first.key && !browser.isLoadingRecord }
        val shown = assertNotNull(browser.recordDetails)
        browser.requestRecordDeletion(shown)
        assertTrue(browser.showDeleteDialog)
        assertEquals(first.key, browser.deleteTarget?.details?.key)
        assertEquals(shown.lastVersion, browser.deleteTarget?.details?.lastVersion)

        browser.openRecord(second)
        waitFor { browser.recordDetails?.key == second.key && !browser.isLoadingRecord }
        browser.deleteRecord(hardDelete = false)
        waitFor { browser.scanResults.singleOrNull()?.key == second.key && !browser.isWorking }
        assertFalse(browser.showDeleteDialog)
        assertEquals(second.key, browser.recordDetails?.key)

        browser.updateIncludeDeleted(true)
        waitFor { browser.scanResults.size == 2 }
        assertTrue(browser.scanResults.single { it.key == first.key }.isDeleted)
        assertFalse(browser.scanResults.single { it.key == second.key }.isDeleted)
    }

    private fun withBrowser(
        queueTransfers: Boolean = false,
        test: suspend CoroutineScope.(BrowserState, Path) -> Unit,
    ) = runBlocking {
        val folder = Files.createTempDirectory("maryk-workflow-")
        val browser = if (queueTransfers) {
            // Queue transfers on this event loop so close is requested before the transfer can finish.
            val transfers = Executor { task -> launch { task.run() } }.asCoroutineDispatcher()
            BrowserState(StoreConnector(), this, transfers)
        } else {
            BrowserState(StoreConnector(), this)
        }
        try {
            val database = folder.resolve("db").toString()
            val store = RocksDBDataStore.open(relativePath = database, dataModelsById = mapOf(1u to WorkflowRecord))
            try {
                store.execute(WorkflowRecord.add(record(1u, "first"), record(2u, "second")))
            } finally {
                store.close()
            }
            browser.connect(StoreDefinition("workflow", "Workflow", StoreKind.ROCKS_DB, database))
            waitFor { browser.scanResults.size == 2 }
            test(browser, folder)
        } finally {
            browser.disconnect()
            folder.toFile().deleteRecursively()
        }
    }

    private suspend fun waitFor(condition: () -> Boolean) = withTimeout(5_000) {
        while (!condition()) yield()
    }

    private fun record(number: UInt, name: String) = WorkflowRecord.create {
        id with number
        label with name
    }

    private fun importRecord(number: UInt, name: String): String {
        val values = record(number, name)
        val record = ValuesWithMetaData(WorkflowRecord.key(values), values, 1uL, 1uL, false)
        return buildString {
            ValuesWithMetaData.Serializer.writeObjectAsJson(record, JsonWriter { append(it) }, WorkflowRecord.createRequestContext())
        }
    }
}

private object WorkflowRecord : RootDataModel<WorkflowRecord>(keyDefinition = { WorkflowRecord.id.ref() }) {
    val id by number(1u, UInt32, final = true)
    val label by string(2u)
}
