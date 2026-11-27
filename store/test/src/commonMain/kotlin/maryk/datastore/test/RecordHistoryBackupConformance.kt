package maryk.datastore.test

import kotlinx.datetime.LocalDateTime
import maryk.core.exceptions.RequestException
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.dateTime
import maryk.core.properties.definitions.decimal
import maryk.core.properties.definitions.string
import maryk.core.properties.types.TimePrecision
import maryk.core.properties.types.Decimal
import maryk.core.query.changes.Change
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.get
import maryk.core.query.responses.AddOrChangeResponse
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.updates.InitialChangesUpdate
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.backup
import maryk.datastore.shared.restore
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

object RecordHistoryBackupModel : RootDataModel<RecordHistoryBackupModel>() {
    val dense by string(1u)
    val sparse by string(2u)
    val stamp by dateTime(3u, required = false, precision = TimePrecision.MILLIS)
    val finalStamp by dateTime(4u, required = false, final = true, precision = TimePrecision.MILLIS)
    val amount by decimal(5u, scale = 2u, required = false)
    val finalAmount by decimal(6u, scale = 2u, required = false, final = true)
}

val recordHistoryBackupModels = mapOf(1u to RecordHistoryBackupModel)

/**
 * The first native page can include a sparse field's old values without
 * the dense field at those revisions. The archive must preserve both.
 */
suspend fun assertSparseRecordHistoryBackup(source: IsDataStore, target: IsDataStore? = null) {
    val model = RecordHistoryBackupModel
    val key = model.key(ByteArray(model.Meta.keyByteSize) { 1 })
    val dense = model.dense.ref()
    val sparse = model.sparse.ref()
    val creation = VersionedChanges(10uL, listOf(ObjectCreate, Change(dense with "first", sparse with "first")))
    val sparseOnly = VersionedChanges(11uL, listOf(Change(sparse with "older sparse")))
    val changes = (12uL..1_014uL).map { revision ->
        val change = if (revision == 14uL) Change(dense with "dense $revision", sparse with "shared sparse")
            else Change(dense with "dense $revision")
        VersionedChanges(revision, listOf(change))
    }
    val finalNoOp = VersionedChanges(2_000uL, emptyList())
    val expected = listOf(creation, sparseOnly) + changes + finalNoOp
    val replication = source.processUpdate(UpdateResponse(model, InitialChangesUpdate(
        2_001uL, listOf(DataObjectVersionedChange(key, changes = expected)),
    )))
    val statuses = assertIs<AddOrChangeResponse<RecordHistoryBackupModel>>(replication.result).statuses
    assertEquals(expected.size, statuses.size)
    assertIs<AddSuccess<RecordHistoryBackupModel>>(statuses.first())
    statuses.drop(1).forEach { assertIs<ChangeSuccess<RecordHistoryBackupModel>>(it) }

    val archive = AtomicRestoreBackup()
    source.backup(archive, snapshotVersion = 2_001uL, batchSize = 1u, maxHistoryVersionsPerRecord = expected.size.toUInt())
    val record = archive.chunks.single().records.single()
    assertEquals(key, record.key)
    assertEquals(expected.map { it.version }, record.changes.map { it.version })
    for ((expectedRevision, archivedRevision) in expected.zip(record.changes)) {
        assertEquals(ObjectCreate in expectedRevision.changes, ObjectCreate in archivedRevision.changes)
        fun values(revision: VersionedChanges) = revision.changes.filterIsInstance<Change>()
            .flatMap { it.referenceValuePairs }.associate { it.reference.completeName to it.value }
        assertEquals(values(expectedRevision), values(archivedRevision), "Revision ${expectedRevision.version}")
    }
    assertFailsWith<RequestException> {
        source.backup(AtomicRestoreBackup(), snapshotVersion = 2_001uL, batchSize = 1u,
            maxHistoryVersionsPerRecord = expected.lastIndex.toUInt())
    }

    if (target != null) {
        assertEquals(1uL, target.restore(archive).records)
        for (cut in listOf(10uL, 11uL, 14uL, 15uL, 1_014uL, 2_000uL)) {
            val query = model.get(key, toVersion = cut)
            assertEquals(source.execute(query).values, target.execute(query).values)
        }
    }
}


/** A value already present at the declared precision does not add a history revision. */
suspend fun assertEquivalentScalarDoesNotAdvanceArchivedHead(source: IsDataStore) {
    val model = RecordHistoryBackupModel
    val firstTime = LocalDateTime(1969, 12, 31, 23, 59, 59, 998_000_111)
    val equivalentTime = LocalDateTime(1969, 12, 31, 23, 59, 59, 998_999_999)
    val nextMillisecond = LocalDateTime(1969, 12, 31, 23, 59, 59, 999_000_000)
    val added = assertIs<AddSuccess<RecordHistoryBackupModel>>(source.execute(model.add(model.create {
        dense with "dense"
        sparse with "sparse"
        stamp with firstTime
        finalStamp with firstTime
        amount with Decimal.parse("-12.30")
        finalAmount with Decimal.parse("-12.30")
    })).statuses.single())

    suspend fun changeValues(change: Change) = assertIs<ChangeSuccess<RecordHistoryBackupModel>>(
        source.execute(model.change(added.key.change(change))).statuses.single(),
    )
    assertEquals(added.version, changeValues(Change(model.stamp.ref() with equivalentTime)).version)
    assertEquals(added.version, changeValues(Change(model.finalStamp.ref() with equivalentTime)).version)
    assertEquals(added.version, changeValues(Change(model.amount.ref() with Decimal.parse("-12.3"))).version)
    assertEquals(added.version, changeValues(Change(model.finalAmount.ref() with Decimal.parse("-12.300"))).version)
    val nextAmount = Decimal.parse("-12.31")
    val changed = changeValues(Change(model.stamp.ref() with nextMillisecond, model.amount.ref() with nextAmount))
    assertEquals(nextAmount, source.execute(model.get(added.key)).values.single().values { amount })
    val archive = AtomicRestoreBackup()
    source.backup(archive, snapshotVersion = changed.version + 1uL)
    assertEquals(listOf(added.version, changed.version), archive.chunks.single().records.single().changes.map { it.version })
}
