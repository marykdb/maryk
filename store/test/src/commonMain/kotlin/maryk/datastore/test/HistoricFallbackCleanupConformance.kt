package maryk.datastore.test

import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.index.ReferenceToMax
import maryk.core.properties.definitions.number
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.numeric.SInt32
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.datastore.shared.IsDataStore
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

object HistoricFallbackCleanupRecord : RootDataModel<HistoricFallbackCleanupRecord>(
    indexes = { listOf(ReferenceToMax(HistoricFallbackCleanupRecord.amount.ref())) },
) {
    val amount by number(1u, SInt32, required = false)
}

suspend fun assertHardDeleteCleansInitiallyAbsentFallback(
    store: IsDataStore, readIndexRows: () -> List<Pair<Bytes, Bytes>>,
): List<Pair<Bytes, Bytes>> {
    val model = HistoricFallbackCleanupRecord
    assertIs<AddSuccess<HistoricFallbackCleanupRecord>>(store.execute(model.add(model.create {})).statuses.single())
    val survivingRows = readIndexRows()
    assertEquals(1, survivingRows.size)
    val added = assertIs<AddSuccess<HistoricFallbackCleanupRecord>>(
        store.execute(model.add(model.create {})).statuses.single(),
    )
    assertEquals(2, readIndexRows().size)
    assertNull(store.execute(model.get(added.key)).values.single().values[model.amount.ref()])
    assertIs<ChangeSuccess<HistoricFallbackCleanupRecord>>(store.execute(model.change(added.key.change(
        Change(model.amount.ref() with 6),
    ))).statuses.single())
    assertEquals(4, readIndexRows().size)
    assertNull(store.execute(model.get(added.key, toVersion = added.version)).values.single().values[model.amount.ref()])
    assertIs<DeleteSuccess<HistoricFallbackCleanupRecord>>(
        store.execute(model.delete(added.key, hardDelete = true)).statuses.single(),
    )
    assertEquals(survivingRows, readIndexRows())
    return survivingRows
}
