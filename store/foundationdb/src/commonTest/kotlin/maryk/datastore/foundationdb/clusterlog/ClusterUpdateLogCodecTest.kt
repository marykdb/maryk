package maryk.datastore.foundationdb.clusterlog

import kotlinx.datetime.LocalDateTime
import maryk.core.clock.HLC
import maryk.core.extensions.bytes.writeBytes
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.DateTimeDefinition
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.set
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.TimePrecision.NANOS
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.changes.Change
import maryk.core.query.pairs.with
import maryk.datastore.test.StorageUpgradeFixture
import maryk.datastore.test.StorageUpgradeRecord
import maryk.datastore.shared.updates.Update
import maryk.foundationdb.tuple.Tuple
import maryk.foundationdb.tuple.Versionstamp
import maryk.lib.bytes.combineToByteArray
import maryk.lib.extensions.compare.compareTo
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

private object NanosClusterLogRecord : RootDataModel<NanosClusterLogRecord>() {
    val stamps by list(1u, valueDefinition = DateTimeDefinition(precision = NANOS))
    val distinctStamps by set(2u, valueDefinition = DateTimeDefinition(precision = NANOS))
    val tail by number(3u, type = UInt32)
}

class ClusterUpdateLogCodecTest {
    @Test
    fun distinguishesReleasedPackedNanosCollectionsFromCurrentFramedValues() {
        val log = newLog(mapOf(1u to NanosClusterLogRecord))
        val stamps = listOf(LocalDateTime(1970, 1, 1, 0, 0, 8), LocalDateTime(1970, 1, 1, 0, 0, 16, 42))
        val values = NanosClusterLogRecord.create {
            NanosClusterLogRecord.stamps with stamps
            distinctStamps with stamps.toSet()
            tail with 42u
        }
        val key = Bytes(ByteArray(16) { 7 })
        val update = ClusterLogAddition(key, 1uL, values)
        val current = log.encodeValue(1u, update, NanosClusterLogRecord)
        val typeOffset = 2 + "node-a".encodeToByteArray().size + 4
        assertTrue(current[typeOffset].toInt() and 0x40 != 0)
        assertEquals(update, assertNotNull(log.decodeValue(current)).update)

        // Released collections concatenate (seconds, nanos) pairs in a packed field.
        // Each packed field below is also a valid new scalar message, so guessing
        // from its contents would silently collapse the two timestamps into one.
        val legacyPayload = byteArrayOf(10, 4, 8, 0, 16, 42, 18, 4, 8, 0, 16, 42, 24, 42)
        val lengthOffset = typeOffset + 1 + 8 + 2 + key.bytes.size
        val payloadLength = ByteArray(4)
        var offset = 0
        legacyPayload.size.toUInt().writeBytes(writer = { payloadLength[offset++] = it })
        val legacy = current.copyOfRange(0, lengthOffset) + payloadLength + legacyPayload
        legacy[typeOffset] = update.type
        assertEquals(update, assertNotNull(log.decodeValue(legacy)).update)
    }

    @Test
    fun distinguishesLegacyAndCurrentPackedFloatingValuePayloadsWithoutRewritingTheLog() {
        val log = newLog(mapOf(1u to StorageUpgradeRecord))
        val fixture = StorageUpgradeFixture()
        val values = fixture.records.first()
        val key = Bytes(ByteArray(16) { 7 })
        val typeOffset = 2 + "node-a".encodeToByteArray().size + 4
        val updates = listOf(
            ClusterLogAddition(key, 1uL, values),
            ClusterLogAddition(key, 2uL, values, isDeleted = true),
            ClusterLogChange(key, 3uL, listOf(Change(StorageUpgradeRecord.ref { packed } with values { StorageUpgradeRecord.packed }!!))),
        )
        for (update in updates) {
            val current = log.encodeValue(1u, update, StorageUpgradeRecord)
            assertTrue(current[typeOffset].toInt() and 0x40 != 0)
            assertEquals(update, assertNotNull(log.decodeValue(current)).update)
            val legacy = fixture.legacyChangeLog(current)
            legacy[typeOffset] = update.type
            assertEquals(update, assertNotNull(log.decodeValue(legacy)).update)
            assertEquals(current.size, legacy.size)
        }
    }

    @Test
    fun cutoffTimestampSaturatesAtUnixEpochWhenRetentionPredatesClock() {
        assertEquals(
            HLC(0uL, 0u).timestamp,
            ClusterUpdateLog.cutoffTimestamp(1.minutes, nowMs = 1uL),
        )
    }

    private val modelId = 2u
    private val models = mapOf(modelId to SimpleMarykModel)

    private fun newLog(dataModels: Map<UInt, IsRootDataModel> = models, origin: String = "node-a") = ClusterUpdateLog(
        logPrefix = byteArrayOf(1, 2, 3),
        consumerPrefix = byteArrayOf(4, 5, 6),
        headPrefix = byteArrayOf(7, 8, 9),
        headGroupCount = 2,
        shardCount = 4,
        originId = origin,
        dataModelsById = dataModels,
        consumerId = "consumer-a",
        retention = ClusterUpdateLog.retentionDefault(),
    )

    @Test
    fun malformedOriginCannotDecodeAsAReplacementCharacter() {
        val log = newLog(origin = "node-\uFFFD")
        val update = ClusterLogDeletion(Bytes(ByteArray(16) { 1 }), HLC().timestamp, hardDelete = false)
        val encoded = log.encodeValue(modelId, update, SimpleMarykModel)
        assertEquals("node-\uFFFD", assertNotNull(log.decodeValue(encoded)).header.origin)
        encoded[2] = 0xff.toByte()
        assertNull(log.decodeValue(encoded))
    }

    @Test
    fun roundTripAddition() {
        val log = newLog()
        val key = ByteArray(16) { 7 }
        val version = HLC().timestamp
        val values = SimpleMarykModel.create { value with "hello" }
        val update = ClusterLogAddition(Bytes(key), version, values)

        val encoded = log.encodeValue(modelId, update, SimpleMarykModel)
        val decoded = log.decodeValue(encoded)

        assertNotNull(decoded)
        assertEquals("node-a", decoded.header.origin)
        assertEquals(modelId, decoded.header.modelId)
        assertEquals(update, decoded.update)
    }

    @Test
    fun additionDeletionFlagIsOptionalAndRoundTrips() {
        val log = newLog()
        val update = ClusterLogAddition(Bytes(ByteArray(16) { 7 }), 1uL, SimpleMarykModel.create { value with "happy deleted" })
        val legacy = log.encodeValue(modelId, update, SimpleMarykModel)
        val live = assertNotNull(log.decodeValue(legacy))
        assertFalse(assertIs<Update.Addition<*>>(live.toInternalUpdate(SimpleMarykModel)).isDeleted)

        // The optional flag follows the length-delimited legacy values payload.
        val deleted = assertNotNull(log.decodeValue(legacy + byteArrayOf(1)))
        assertTrue(assertIs<Update.Addition<*>>(deleted.toInternalUpdate(SimpleMarykModel)).isDeleted)
        assertEquals(deleted, log.decodeValue(log.encodeValue(modelId, deleted.update, SimpleMarykModel)))
        assertNull(log.decodeValue(legacy + byteArrayOf(2)))
        assertNull(log.decodeValue(legacy + byteArrayOf(1, 0)))
    }

    @Test
    fun roundTripChange() {
        val log = newLog()
        val key = ByteArray(16) { 9 }
        val version = HLC().timestamp
        val changes = listOf(Change(SimpleMarykModel.ref { value } with "changed"))
        val update = ClusterLogChange(Bytes(key), version, changes)

        val encoded = log.encodeValue(modelId, update, SimpleMarykModel)
        val decoded = log.decodeValue(encoded)

        assertNotNull(decoded)
        assertEquals(update, decoded.update)
    }

    @Test
    fun roundTripDeletion() {
        val log = newLog()
        val key = ByteArray(16) { 1 }
        val version = HLC().timestamp
        val update = ClusterLogDeletion(Bytes(key), version, hardDelete = true)

        val encoded = log.encodeValue(modelId, update, SimpleMarykModel)
        val decoded = log.decodeValue(encoded)

        assertNotNull(decoded)
        assertEquals(update, decoded.update)
    }

    @Test
    fun v2LogKeysFollowCommitOrderWhenHlcDecreases() {
        val log = newLog()
        val key = Bytes(ByteArray(16) { 1 })
        val earlierCommit = log.buildLogKey(
            modelId = modelId,
            update = ClusterLogDeletion(key, version = 20uL, hardDelete = false),
            versionstamp = Versionstamp.complete(transactionVersion(41L)),
        )
        val laterCommit = log.buildLogKey(
            modelId = modelId,
            update = ClusterLogDeletion(key, version = 10uL, hardDelete = false),
            versionstamp = Versionstamp.complete(transactionVersion(42L)),
        )

        assertTrue(earlierCommit < laterCommit)
    }

    @Test
    fun v2EntryExposesCommitVersionAndCursorCanAdvanceToLaterCommit() {
        val log = newLog()
        val key = Bytes(ByteArray(16) { 2 })
        val update = ClusterLogDeletion(key, version = 10uL, hardDelete = true)
        val firstKey = log.buildLogKey(
            modelId = modelId,
            update = update,
            versionstamp = Versionstamp.complete(transactionVersion(41L)),
        )
        val laterKey = log.buildLogKey(
            modelId = modelId,
            update = update,
            versionstamp = Versionstamp.complete(transactionVersion(42L)),
        )
        val decoded = log.decodeEntry(
            key = firstKey,
            value = log.encodeValue(modelId, update, SimpleMarykModel),
        )

        assertNotNull(decoded)
        assertEquals(41L, decoded.commitVersion)
        assertTrue(combineCursorSuccessor(firstKey) < laterKey)
    }

    @Test
    fun legacyEntryExposesCommitVersionForMixedFormatOrdering() {
        val log = newLog()
        val key = Bytes(ByteArray(16) { 3 })
        val update = ClusterLogDeletion(key, version = 10uL, hardDelete = false)
        val legacyKey = combineToByteArray(
            byteArrayOf(1, 2, 3),
            Tuple.from(
                0,
                modelId.toLong(),
                ByteArray(8).also { it[7] = 10 },
                key.bytes,
                "node-a".encodeToByteArray(),
                Versionstamp.complete(transactionVersion(1L)),
            ).pack(),
        )
        val decoded = log.decodeEntry(
            key = legacyKey,
            value = log.encodeValue(modelId, update, SimpleMarykModel),
        )

        assertNotNull(decoded)
        assertEquals(1L, decoded.commitVersion)
    }

    @Test
    fun v2EntryRejectsPayloadOutsideItsStoredIdentity() {
        verifyEntryIdentity(legacy = false)
    }

    @Test
    fun legacyEntryRejectsPayloadOutsideItsStoredIdentity() {
        verifyEntryIdentity(legacy = true)
    }

    private fun verifyEntryIdentity(legacy: Boolean) {
        val log = newLog(mapOf(modelId to SimpleMarykModel, modelId + 1u to SimpleMarykModel))
        val recordKey = Bytes(ByteArray(16) { 3 })
        val update = ClusterLogDeletion(recordKey, version = 10uL, hardDelete = false)
        val stamp = Versionstamp.complete(transactionVersion(41L))
        val versionBytes = ByteArray(8).also { it[7] = 10 }
        val fields = if (legacy) {
            listOf(0, modelId.toLong(), versionBytes, recordKey.bytes, "node-a".encodeToByteArray(), stamp)
        } else {
            listOf(0, modelId.toLong(), stamp, versionBytes, recordKey.bytes, "node-a".encodeToByteArray())
        }
        val rowKey = combineToByteArray(byteArrayOf(1, 2, 3), Tuple.from(*fields.toTypedArray()).pack())
        val valid = log.encodeValue(modelId, update, SimpleMarykModel)
        assertEquals(update, assertNotNull(log.decodeEntry(rowKey, valid)).update)
        assertEquals(41L, assertNotNull(log.decodeEntry(rowKey, valid)).commitVersion)
        val mismatchedPayloads = listOf(
            log.encodeValue(modelId, update.copy(version = 11uL), SimpleMarykModel),
            log.encodeValue(modelId, update.copy(keyBytes = Bytes(ByteArray(16) { 4 })), SimpleMarykModel),
            log.encodeValue(modelId + 1u, update, SimpleMarykModel),
            newLog(origin = "node-b").encodeValue(modelId, update, SimpleMarykModel),
        )
        for (payload in mismatchedPayloads) assertNull(log.decodeEntry(rowKey, payload))
        val longKey = combineToByteArray(byteArrayOf(1, 2, 3), Tuple.from(*(fields + listOf("extra")).toTypedArray()).pack())
        assertNull(log.decodeEntry(longKey, valid))
        assertNull(log.decodeEntry(byteArrayOf(1, 2, 3), valid))
    }

    @Test
    fun malformedV2CursorIsRejectedInsteadOfRewound() {
        val malformedCursor = Tuple.from(
            "cluster-log-cursor-v2",
            "not-a-key",
            null,
            byteArrayOf(1),
            false,
        ).pack()

        assertFailsWith<IllegalArgumentException> {
            newLog().validateStoredCursor(malformedCursor, 0, modelId)
        }
    }

    @Test
    fun commitOrderedCursorRequiresACompleteIdentityAndActivePhase() {
        val prefix = byteArrayOf(1, 2, 3)
        val stamp = Versionstamp.complete(ByteArray(10).also { it[7] = 20 })
        val truncated = combineToByteArray(prefix, Tuple.from(0, modelId.toLong(), stamp).pack())
        val position = combineToByteArray(prefix, Tuple.from(
            0, modelId.toLong(), stamp, ByteArray(8), ByteArray(16), "node-a".encodeToByteArray(),
        ).pack())
        val log = newLog()
        log.validateStoredCursor(position, 0, modelId)

        for (invalid in listOf(truncated, Tuple.from("cluster-log-cursor-v2", null, position, null, false).pack())) {
            assertFailsWith<IllegalArgumentException> { log.validateStoredCursor(invalid, 0, modelId) }
        }
    }

    @Test
    fun foreignShardCursorIsRejectedInsteadOfScanningAnotherRange() {
        val foreignLegacyKey = combineToByteArray(
            byteArrayOf(1, 2, 3),
            Tuple.from(1, modelId.toLong(), ByteArray(8)).pack(),
        )
        val foreignCursor = Tuple.from(
            "cluster-log-cursor-v2",
            foreignLegacyKey,
            null,
            null,
            false,
        ).pack()

        assertFailsWith<IllegalArgumentException> {
            newLog().validateStoredCursor(foreignCursor, 0, modelId)
        }
    }

    @Test
    fun corruptPayloadLengthDoesNotOverflowBoundsCheck() {
        val encoded = byteArrayOf(
            0, 0, // origin length
            0, 0, 0, modelId.toByte(),
            ClusterLogUpdate.TYPE_DELETION,
            0, 0, 0, 0, 0, 0, 0, 1, // version
            0, 0, // key length
            0x7f, -1, -1, -1 // payload length
        )

        assertNull(newLog().decodeValue(encoded))
    }

    @Test
    fun trailingBytesAfterPayloadAreRejected() {
        val update = ClusterLogDeletion(Bytes(ByteArray(16) { 1 }), HLC().timestamp, hardDelete = false)
        val encoded = newLog().encodeValue(modelId, update, SimpleMarykModel)

        assertNull(newLog().decodeValue(encoded + byteArrayOf(0)))
    }

    @Test
    fun truncatedAdditionPayloadIsRejectedWithoutThrowing() {
        val encoded = byteArrayOf(
            0, 0, // origin length
            0, 0, 0, modelId.toByte(),
            ClusterLogUpdate.TYPE_ADDITION,
            0, 0, 0, 0, 0, 0, 0, 1, // version
            0, 0, // key length
            0, 0, 0, 2, // payload length
            10, -128 // string field tag with truncated varint length
        )

        assertNull(newLog().decodeValue(encoded))
    }

    @Test
    fun oversizedKeyDoesNotEncodeWithTruncatedLength() {
        val update = ClusterLogDeletion(Bytes(ByteArray(0x1_0000)), HLC().timestamp, hardDelete = false)

        assertFailsWith<IllegalArgumentException> {
            newLog().encodeValue(modelId, update, SimpleMarykModel)
        }
    }

    @Test
    fun clusterLogByteLengthRejectsOverflow() {
        assertFailsWith<IllegalArgumentException> {
            Int.MAX_VALUE.checkedClusterLogByteLengthPlus(1)
        }
    }

    @Test
    fun versionstampOffsetRejectsNegativeTrailer() {
        assertFailsWith<IllegalArgumentException> {
            packWithAdjustedVersionstampOffset(
                prefix = byteArrayOf(1),
                packedWithVersionstamp = byteArrayOf(0, 0, 0, 0, -1, -1, -1, -1)
            )
        }
    }

    @Test
    fun invalidClusterLogConfigurationFailsEarly() {
        assertFailsWith<IllegalArgumentException> {
            ClusterUpdateLog(
                logPrefix = byteArrayOf(1, 2, 3),
                consumerPrefix = byteArrayOf(4, 5, 6),
                headPrefix = byteArrayOf(7, 8, 9),
                headGroupCount = 2,
                shardCount = 0,
                originId = "node-a",
                dataModelsById = models,
                consumerId = "consumer-a",
                retention = ClusterUpdateLog.retentionDefault(),
            )
        }

        assertFailsWith<IllegalArgumentException> {
            ClusterUpdateLog(
                logPrefix = byteArrayOf(1, 2, 3),
                consumerPrefix = byteArrayOf(4, 5, 6),
                headPrefix = byteArrayOf(7, 8, 9),
                headGroupCount = 2,
                shardCount = 4,
                originId = "a".repeat(0x1_0000),
                dataModelsById = models,
                consumerId = "consumer-a",
                retention = ClusterUpdateLog.retentionDefault(),
            )
        }
    }

    private fun transactionVersion(version: Long): ByteArray = ByteArray(10).also { bytes ->
        for (index in 0 until Long.SIZE_BYTES) {
            bytes[index] = (version ushr ((Long.SIZE_BYTES - index - 1) * Byte.SIZE_BITS)).toByte()
        }
    }

    private fun combineCursorSuccessor(cursor: ByteArray): ByteArray = cursor + byteArrayOf(0)
}
