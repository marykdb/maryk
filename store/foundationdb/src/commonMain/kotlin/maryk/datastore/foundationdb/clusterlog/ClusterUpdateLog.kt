package maryk.datastore.foundationdb.clusterlog

import maryk.core.clock.HLC
import maryk.datastore.shared.updates.UpdateStreamGapException
import maryk.core.models.migration.hasLegacyTransportStorage
import maryk.core.models.migration.readLegacyTransportStorage
import maryk.core.models.IsRootDataModel
import maryk.core.models.serializers.IsDataModelSerializer
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.protobuf.WriteCache
import maryk.core.query.DefinitionsContext
import maryk.core.query.RequestContext
import maryk.core.query.changes.VersionedChanges
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.helpers.nextBlocking
import maryk.datastore.shared.isSkippableDataError
import maryk.datastore.shared.updates.Update
import maryk.datastore.foundationdb.shardForModelKey
import maryk.foundationdb.FdbFuture
import maryk.foundationdb.KeyValue
import maryk.foundationdb.async.CloseableAsyncIterator
import maryk.foundationdb.MutationType
import maryk.foundationdb.Range
import maryk.foundationdb.Transaction
import maryk.foundationdb.tuple.Tuple
import maryk.foundationdb.tuple.Versionstamp
import maryk.lib.bytes.combineToByteArray
import maryk.lib.extensions.compare.compareTo
import maryk.lib.extensions.compare.matchesRangePart
import maryk.lib.exceptions.ParseException
import kotlin.text.CharacterCodingException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

private const val maxUShortLength = 0xFFFF
private const val maxChunkValueSize = 90_000
// Leaves transaction budget for the primary value writes and optional history/index mutations.
private const val maxChunkedValueSize = 3_000_000
private val nextKeySuffix = byteArrayOf(0)
private const val retentionIndexMarker = "retention-v2"
private const val replayRetentionIndexMarker = "retention-replay-v1"
private const val replayDeliveryClockMarker = "replay-delivery-v1"
private const val prunedThroughMarker = "cluster-log-pruned-through-v1"
private const val cursorMarker = "cluster-log-cursor-v2"
private const val chunkKeyMarker = "cluster-log-chunk-v1"
private val chunkManifestMagic = byteArrayOf(0x43, 0x4c, 0x43, 0x01)

internal class ClusterLogIntegrityException(detail: String, cause: Throwable? = null) :
    UpdateStreamGapException("Cannot read FoundationDB cluster update: $detail. Resubscribe to obtain a fresh snapshot.", cause)

internal class ClusterLogRetentionGapException(val resumeCursor: ByteArray) :
    UpdateStreamGapException("FoundationDB pruned unread cluster updates. Resubscribe to obtain a fresh snapshot.")

internal class ClusterUpdateLog(
    private val logPrefix: ByteArray,
    private val consumerPrefix: ByteArray,
    private val headPrefix: ByteArray?,
    private val headGroupCount: Int,
    private val shardCount: Int,
    originId: String,
    private val dataModelsById: Map<UInt, IsRootDataModel>,
    private val consumerId: String,
    private val retention: Duration,
    private val allowDeletedAdditions: Boolean = false,
) {
    private val originBytes = originId.encodeToByteArray(throwOnInvalidSequence = true)
    private val migratedTransportModels = dataModelsById.filterValues { it.hasLegacyTransportStorage() }.keys

    init {
        require(shardCount > 0) { "shardCount should be positive" }
        require(originBytes.size <= maxUShortLength) { "originId encoded length should fit in 16 bits" }
    }

    private val definitionsContext = DefinitionsContext(
        dataModels = dataModelsById.values
            .associateBy { it.Meta.name }
            .mapValues { DataModelReference(it.value) }
            .toMutableMap()
    )

    fun append(tr: Transaction, modelId: UInt, update: ClusterLogUpdate, replayed: Boolean = false) {
        require(update !is ClusterLogAddition || !update.isDeleted || allowDeletedAdditions) {
            "Deleted cluster-log additions require clusterUpdateLogAllowDeletedAdditions after all consumers are upgraded"
        }
        val shard = shardFor(modelId, update.keyBytes.bytes)
        val hlcBytes = update.version.toBigEndianBytes()
        val versionstamp = Versionstamp.incomplete()
        val key = buildLogKey(modelId, update, versionstamp)
        // Replay retains the source revision in the main log key and payload.
        val resentAt = if (replayed) HLC().timestamp.takeIf { it > update.version } else null
        val retentionKey = buildRetentionKey(shard, modelId, hlcBytes, update.keyBytes.bytes, originBytes, versionstamp, resentAt)
        if (resentAt != null) {
            val deliveryKey = replayDeliveryKey(shard, modelId, update.version, update.keyBytes.bytes, originBytes, versionstamp)
            tr.mutate(MutationType.SET_VERSIONSTAMPED_KEY, deliveryKey, resentAt.toBigEndianBytes())
        }
        val value = encodeValue(modelId, update, dataModelsById.getValue(modelId))
        if (value.size <= maxChunkValueSize) {
            tr.mutate(MutationType.SET_VERSIONSTAMPED_KEY, key, value)
        } else {
            require(value.size <= maxChunkedValueSize) {
                "Cluster-log update exceeds the bounded chunk format: ${value.size} bytes"
            }
            val chunkCount = (value.size + maxChunkValueSize - 1) / maxChunkValueSize
            tr.mutate(MutationType.SET_VERSIONSTAMPED_KEY, key, encodeChunkManifest(value.size, chunkCount))
            for (index in 0 until chunkCount) {
                val start = index * maxChunkValueSize
                val end = minOf(start + maxChunkValueSize, value.size)
                tr.mutate(
                    MutationType.SET_VERSIONSTAMPED_KEY,
                    buildChunkKey(shard, modelId, hlcBytes, update.keyBytes.bytes, originBytes, versionstamp, index),
                    value.copyOfRange(start, end),
                )
            }
        }
        tr.mutate(MutationType.SET_VERSIONSTAMPED_KEY, retentionKey, byteArrayOf())

        // Wake up tailers without polling (optional).
        if (headPrefix != null && headGroupCount > 0) {
            val group = shard % headGroupCount
            tr.mutate(MutationType.SET_VERSIONSTAMPED_VALUE, headKey(group), versionstampedValuePlaceholder())
        }
    }

    fun tailOnce(
        tr: Transaction,
        shard: Int,
        modelId: UInt,
        cursorKey: ByteArray?,
        limit: Int,
        useNativeSnapshotBoundary: Boolean = false,
    ): TailResult {
        require(limit > 0) { "Tail limit should be positive" }
        val shardModelPrefix = shardModelPrefix(shard, modelId)
        val shardModelRange = Range.startsWith(shardModelPrefix)
        val v2RangeStart = v2RangeStart(shard, modelId)
        var cursor = decodeCursor(cursorKey, shard, modelId)
        val resume = cursorAfterPrunedRegion(tr, shard, modelId, cursor, cursor.v2Active)
        if (resume != null) throw ClusterLogRetentionGapException(encodeCursor(resume))
        val updates = ArrayList<DecodedUpdate>(minOf(limit, 256))
        // A manifest is tiny even when it represents a multi-megabyte update.
        // Allow one maximum-size entry and stop before advancing past the next one.
        var remainingBytes = maxChunkedValueSize
        val range = if (cursor.v2Active) {
            val begin = cursor.v2Key?.let { combineToByteArray(it, nextKeySuffix) } ?: v2RangeStart
            Range(begin, shardModelRange.end)
        } else {
            val begin = cursor.legacyKey?.let { combineToByteArray(it, nextKeySuffix) } ?: shardModelRange.begin
            Range(begin, v2RangeStart)
        }
        val entries = tr.getRange(range, limit, false).iterator()
        var processed = 0
        try {
            while (entries.hasNext()) {
                val kv = entries.nextBlocking()
                val identity = decodeEntryIdentity(kv.key)?.takeIf { it.shard == shard && it.modelId == modelId }
                if (cursor.v2Active && identity == null) {
                    throw ClusterLogIntegrityException("invalid commit-ordered update key")
                }
                if (identity != null && (useNativeSnapshotBoundary && cursor.v2Active || isWithinDeliveryWindow(tr, identity, cursor))) {
                    val manifest = if (kv.value.isChunkManifest()) {
                        decodeChunkManifest(kv.value) ?: throw ClusterLogIntegrityException("invalid manifest")
                    } else null
                    val size = manifest?.totalSize ?: kv.value.size
                    if (size > remainingBytes && updates.isNotEmpty()) break
                    updates += decodeStoredEntry(tr, kv.key, kv.value, identity, manifest)
                    remainingBytes -= size
                }
                cursor = if (cursor.v2Active) cursor.copy(v2Key = kv.key) else cursor.copy(legacyKey = kv.key)
                processed++
            }
        } finally {
            if (entries is CloseableAsyncIterator<KeyValue>) entries.close() else entries.cancel()
        }

        val activatedV2 = !cursor.v2Active && processed == 0
        if (activatedV2) cursor = cursor.copy(v2Active = true)

        return TailResult(
            lastKey = if (processed > 0 || activatedV2) encodeCursor(cursor) else null,
            decoded = updates
        )
    }

    /** The commit-ordered region follows all legacy entries, including during a released cursor's cutover. */
    fun resumeAfterPruning(tr: Transaction, shard: Int, modelId: UInt, cursorKey: ByteArray?): ByteArray? {
        val cursor = decodeCursor(cursorKey, shard, modelId)
        val resume = cursorAfterPrunedRegion(tr, shard, modelId, cursor, v2 = true)
            ?: if (cursor.v2Active) null else cursorAfterPrunedRegion(tr, shard, modelId, cursor, v2 = false)
        return resume?.let(::encodeCursor)
    }

    private fun cursorAfterPrunedRegion(
        tr: Transaction,
        shard: Int,
        modelId: UInt,
        cursor: ClusterLogCursor,
        v2: Boolean,
    ): ClusterLogCursor? {
        val floor = tr.get(prunedThroughKey(shard, modelId, v2)).awaitResult() ?: return null
        try {
            validateRegionCursor(floor, shard, modelId, expectsV2 = v2)
        } catch (error: IllegalArgumentException) {
            throw ClusterLogIntegrityException("invalid retention marker", error)
        }
        val position = if (v2) cursor.v2Key else cursor.legacyKey
        if (position != null && position >= floor) return null
        return if (v2) cursor.copy(v2Key = floor, v2Active = true) else cursor.copy(legacyKey = floor)
    }

    fun readCursorKey(tr: Transaction, shard: Int, modelId: UInt): ByteArray? =
        tr.get(cursorKey(shard, modelId)).awaitResult()?.also {
            try {
                validateStoredCursor(it, shard, modelId)
            } catch (error: IllegalArgumentException) {
                throw ClusterLogIntegrityException("invalid stored consumer cursor", error)
            }
        }

    internal fun validateStoredCursor(key: ByteArray, shard: Int, modelId: UInt) {
        decodeCursor(key, shard, modelId)
    }

    fun writeCursorKey(tr: Transaction, shard: Int, modelId: UInt, lastKey: ByteArray) {
        tr.set(cursorKey(shard, modelId), lastKey)
    }

    fun clearBefore(
        tr: Transaction,
        shard: Int,
        modelId: UInt,
        cutoff: ULong,
        limit: Int = 128,
        maxAffectedKeyBytes: Int = 1_048_576,
    ): Boolean {
        require(limit > 0) { "Retention clear limit should be positive" }
        require(maxAffectedKeyBytes > 0) { "Retention clear byte limit should be positive" }
        val legacyRange = Range(shardModelPrefix(shard, modelId), minimalKeyAtOrAfter(shard, modelId, cutoff))
        val newestLegacy = tr.getRange(legacyRange, 1, true).iterator()
        try {
            if (newestLegacy.hasNext()) {
                recordPrunedThrough(tr, shard, modelId, v2 = false, newestLegacy.nextBlocking().key)
                tr.clear(legacyRange)
            }
        } finally {
            if (newestLegacy is CloseableAsyncIterator<KeyValue>) newestLegacy.close() else newestLegacy.cancel()
        }

        var cleared = 0
        var affectedKeyBytes = 0
        var greatestPruned: ByteArray? = null
        try {
            for (marker in listOf(retentionIndexMarker, replayRetentionIndexMarker)) {
                if (cleared == limit) return true
                val range = retentionRangeBefore(marker, shard, modelId, cutoff)
                val entries = tr.getRange(range, limit - cleared, false).iterator()
                try {
                    while (entries.hasNext()) {
                        val retentionKey = entries.nextBlocking().key
                        val mainKey = mainLogKeyFromRetentionKey(retentionKey, marker)
                        val deliveryKey = if (marker == replayRetentionIndexMarker) {
                            mainKey?.let(::decodeEntryIdentity)?.let(::replayDeliveryKey)
                        } else null
                        val entryBytes = retentionKey.size + (mainKey?.size ?: 0) + (deliveryKey?.size ?: 0)
                        if (cleared > 0 && affectedKeyBytes + entryBytes > maxAffectedKeyBytes) return true
                        if (mainKey != null) {
                            tr.clear(mainKey)
                            chunkRangeForMainKey(mainKey)?.also(tr::clear)
                            if (greatestPruned?.let { it < mainKey } != false) greatestPruned = mainKey
                        }
                        deliveryKey?.let(tr::clear)
                        tr.clear(retentionKey)
                        cleared++
                        affectedKeyBytes += entryBytes
                    }
                } finally {
                    if (entries is CloseableAsyncIterator<KeyValue>) entries.close() else entries.cancel()
                }
            }
            return cleared == limit
        } finally {
            greatestPruned?.let { recordPrunedThrough(tr, shard, modelId, v2 = true, it) }
        }
    }

    private fun prunedThroughKey(shard: Int, modelId: UInt, v2: Boolean): ByteArray =
        combineToByteArray(logPrefix, Tuple.from(prunedThroughMarker, shard, modelId.toLong(), v2).pack())

    private fun recordPrunedThrough(tr: Transaction, shard: Int, modelId: UInt, v2: Boolean, lastRemoved: ByteArray) {
        val key = prunedThroughKey(shard, modelId, v2)
        val previous = tr.get(key).awaitResult()
        if (previous == null || previous < lastRemoved) tr.set(key, lastRemoved)
    }

    internal fun chunkRange(shard: Int, modelId: UInt): Range = Range.startsWith(
        combineToByteArray(logPrefix, Tuple.from(chunkKeyMarker, shard, modelId.toLong()).pack())
    )

    fun initialCursorAtOrAfter(shard: Int, modelId: UInt, cutoff: ULong): ByteArray = encodeCursor(
        ClusterLogCursor(
            legacyKey = minimalKeyAtOrAfter(shard, modelId, cutoff),
            minimumHlc = cutoff,
        )
    )

    fun shardModelPrefix(shard: Int, modelId: UInt): ByteArray =
        combineToByteArray(logPrefix, Tuple.from(shard, modelId.toLong()).pack())

    fun cursorKey(shard: Int, modelId: UInt): ByteArray =
        combineToByteArray(consumerPrefix, Tuple.from(modelId.toLong(), shard).pack())

    fun minimalKeyAtOrAfter(shard: Int, modelId: UInt, hlc: ULong): ByteArray =
        combineToByteArray(logPrefix, Tuple.from(shard, modelId.toLong(), hlc.toBigEndianBytes()).pack())

    fun headKey(group: Int): ByteArray {
        require(headPrefix != null) { "headPrefix missing" }
        return combineToByteArray(headPrefix, Tuple.from(group).pack())
    }

    data class TailResult(
        val lastKey: ByteArray?,
        val decoded: List<DecodedUpdate>,
    )

    data class DecodedUpdate(
        val header: ClusterLogHeader,
        val update: ClusterLogUpdate,
        val commitVersion: Long? = null,
    ) {
        fun toInternalUpdate(dataModel: IsRootDataModel): Update<*> {
            return when (update) {
                is ClusterLogAddition -> {
                    @Suppress("UNCHECKED_CAST")
                    val values = update.values as maryk.core.values.Values<IsRootDataModel>
                    Update.Addition(
                        dataModel = dataModel,
                        key = Key(update.keyBytes.bytes),
                        version = update.version,
                        values = values,
                        isDeleted = update.isDeleted,
                        firstVersion = update.firstVersion,
                    )
                }
                is ClusterLogChange -> Update.Change(
                    dataModel = dataModel,
                    key = Key(update.keyBytes.bytes),
                    version = update.version,
                    changes = update.changes
                )
                is ClusterLogDeletion -> Update.Deletion(
                    dataModel = dataModel,
                    key = Key(update.keyBytes.bytes),
                    version = update.version,
                    isHardDelete = update.hardDelete
                )
            }
        }
    }

    internal fun encodeValue(modelId: UInt, update: ClusterLogUpdate, dataModel: IsRootDataModel): ByteArray {
        val originLen = originBytes.size
        val keyBytes = update.keyBytes.bytes
        val keyLen = keyBytes.size
        require(keyLen <= maxUShortLength) { "key encoded length should fit in 16 bits" }

        val payloadBytes = when (update) {
            is ClusterLogAddition -> encodeValuesBytes(dataModel, update.values)
            is ClusterLogChange -> encodeChangesBytes(dataModel, update.changes)
            is ClusterLogDeletion -> byteArrayOf(if (update.hardDelete) 1 else 0)
        }

        // A restored addition can append its creation revision after the deletion flag.
        val addition = update as? ClusterLogAddition
        val distinctCreation = addition?.firstVersion?.takeIf { it != update.version }
        require(distinctCreation == null || distinctCreation <= update.version)
        val hasAdditionFlags = addition?.isDeleted == true || distinctCreation != null
        val total =
            (if (hasAdditionFlags) 1 else 0) + (if (distinctCreation != null) ULong.SIZE_BYTES else 0) +
            2 + originLen + // origin
                4 + // modelId
                1 + // type
                8 + // version
                2 + keyLen + // key
                4 + payloadBytes.size // payload length + bytes

        val out = ByteArray(total)
        var o = 0

        out[o++] = ((originLen ushr 8) and 0xFF).toByte()
        out[o++] = (originLen and 0xFF).toByte()
        originBytes.copyInto(out, o)
        o += originLen

        val mid = modelId.toInt()
        out[o++] = ((mid ushr 24) and 0xFF).toByte()
        out[o++] = ((mid ushr 16) and 0xFF).toByte()
        out[o++] = ((mid ushr 8) and 0xFF).toByte()
        out[o++] = (mid and 0xFF).toByte()

        // Reuse a reserved type bit; no per-record or extra log-envelope bytes.
        out[o++] = (update.type.toInt() or if (modelId in migratedTransportModels && update.type != ClusterLogUpdate.TYPE_DELETION) 0x40 else 0).toByte()

        val v = update.version
        out[o++] = ((v shr 56) and 0xFFu).toByte()
        out[o++] = ((v shr 48) and 0xFFu).toByte()
        out[o++] = ((v shr 40) and 0xFFu).toByte()
        out[o++] = ((v shr 32) and 0xFFu).toByte()
        out[o++] = ((v shr 24) and 0xFFu).toByte()
        out[o++] = ((v shr 16) and 0xFFu).toByte()
        out[o++] = ((v shr 8) and 0xFFu).toByte()
        out[o++] = (v and 0xFFu).toByte()

        out[o++] = ((keyLen ushr 8) and 0xFF).toByte()
        out[o++] = (keyLen and 0xFF).toByte()
        keyBytes.copyInto(out, o)
        o += keyLen

        val pl = payloadBytes.size
        out[o++] = ((pl ushr 24) and 0xFF).toByte()
        out[o++] = ((pl ushr 16) and 0xFF).toByte()
        out[o++] = ((pl ushr 8) and 0xFF).toByte()
        out[o++] = (pl and 0xFF).toByte()
        payloadBytes.copyInto(out, o)
        val trailingOffset = o + payloadBytes.size
        if (addition?.isDeleted == true) out[trailingOffset] = 1
        distinctCreation?.toBigEndianBytes()?.copyInto(out, trailingOffset + 1)

        return out
    }

    internal fun decodeValue(value: ByteArray): DecodedUpdate? {
        if (value.size < 2 + 4 + 1 + 8 + 2 + 4) return null
        var o = 0

        val originLen = ((value[o++].toInt() and 0xFF) shl 8) or (value[o++].toInt() and 0xFF)
        if (originLen < 0 || value.size < o + originLen + 4 + 1 + 8 + 2 + 4) return null
        val origin = try {
            value.decodeToString(o, o + originLen, throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            return null
        }
        o += originLen

        val modelId = (
            ((value[o++].toInt() and 0xFF) shl 24) or
                ((value[o++].toInt() and 0xFF) shl 16) or
                ((value[o++].toInt() and 0xFF) shl 8) or
                (value[o++].toInt() and 0xFF)
            ).toUInt()

        val dataModel = dataModelsById[modelId] ?: return null
        val ctx = RequestContext(definitionsContext, dataModel = dataModel)

        val encodedType = value[o++].toInt() and 255
        val type = (encodedType and 0x40.inv()).toByte()
        val legacyTransport = modelId in migratedTransportModels && encodedType and 0x40 == 0
        if (value.size < o + 8 + 2 + 4) return null

        val version =
            ((value[o++].toULong() and 0xFFuL) shl 56) or
                ((value[o++].toULong() and 0xFFuL) shl 48) or
                ((value[o++].toULong() and 0xFFuL) shl 40) or
                ((value[o++].toULong() and 0xFFuL) shl 32) or
                ((value[o++].toULong() and 0xFFuL) shl 24) or
                ((value[o++].toULong() and 0xFFuL) shl 16) or
                ((value[o++].toULong() and 0xFFuL) shl 8) or
                (value[o++].toULong() and 0xFFuL)

        val keyLen = ((value[o++].toInt() and 0xFF) shl 8) or (value[o++].toInt() and 0xFF)
        if (keyLen < 0 || value.size < o + keyLen + 4) return null
        val keyBytes = Bytes(value.copyOfRange(o, o + keyLen))
        o += keyLen

        val payloadLen = (
            ((value[o++].toInt() and 0xFF) shl 24) or
                ((value[o++].toInt() and 0xFF) shl 16) or
                ((value[o++].toInt() and 0xFF) shl 8) or
                (value[o++].toInt() and 0xFF)
            )
        if (payloadLen < 0 || payloadLen > value.size - o) return null
        val trailingLength = value.size - o - payloadLen
        val isDeletedAddition = if (trailingLength == 0) {
            false
        } else {
            if (type != ClusterLogUpdate.TYPE_ADDITION || trailingLength != 1 && trailingLength != 1 + ULong.SIZE_BYTES) return null
            when (value[o + payloadLen].toInt()) {
                0 -> false
                1 -> true
                else -> return null
            }
        }
        var firstVersion = version
        if (trailingLength == 1 + ULong.SIZE_BYTES) {
            firstVersion = 0uL
            for (index in o + payloadLen + 1 until value.size) {
                firstVersion = (firstVersion shl 8) or value[index].toUByte().toULong()
            }
            if (firstVersion > version) return null
        }
        fun readPayload(): ClusterLogUpdate? {
            return when (type) {
                ClusterLogUpdate.TYPE_ADDITION -> {
                    val valuesDecoded = decodeValuesBytes(ctx, dataModel, value, o, payloadLen)
                        ?: return null
                    ClusterLogAddition(keyBytes, version, valuesDecoded, isDeletedAddition, firstVersion)
                }
                ClusterLogUpdate.TYPE_CHANGE -> {
                    val changes = decodeChangesBytes(ctx, value, o, payloadLen) ?: return null
                    ClusterLogChange(keyBytes = keyBytes, version = version, changes = changes)
                }
                ClusterLogUpdate.TYPE_DELETION -> {
                    if (payloadLen != 1) return null
                    val hardDelete = when (value[o].toInt()) {
                        0 -> false
                        1 -> true
                        else -> return null
                    }
                    ClusterLogDeletion(keyBytes = keyBytes, version = version, hardDelete = hardDelete)
                }
                else -> return null
            }
        }

        val decodedUpdate = if (legacyTransport) ctx.readLegacyTransportStorage(::readPayload) else readPayload()
        if (decodedUpdate == null) return null
        return DecodedUpdate(
            header = ClusterLogHeader(origin = origin, modelId = modelId),
            update = decodedUpdate
        )
    }

    internal fun decodeEntry(key: ByteArray, value: ByteArray): DecodedUpdate? =
        decodeEntryIdentity(key)?.let { decodeEntryPayload(it, value) }

    private class EntryIdentity(
        val shard: Int,
        val modelId: UInt,
        val version: ULong,
        val recordKey: ByteArray,
        val origin: ByteArray,
        val versionstamp: Versionstamp,
    )

    private fun decodeEntryIdentity(key: ByteArray): EntryIdentity? {
        val tuple = unpackLogTuple(key) ?: return null
        if (tuple.size != 6) return null
        val shard = tuple[0] as? Long ?: return null
        val modelId = tuple[1] as? Long ?: return null
        if (shard !in 0..Int.MAX_VALUE.toLong() || modelId !in 0..UInt.MAX_VALUE.toLong()) return null
        val v2 = tuple[2] is Versionstamp
        val versionstamp = tuple[if (v2) 2 else 5] as? Versionstamp ?: return null
        if (!versionstamp.isComplete) return null
        val clock = tuple[if (v2) 3 else 2] as? ByteArray ?: return null
        val recordKey = tuple[if (v2) 4 else 3] as? ByteArray ?: return null
        val origin = tuple[if (v2) 5 else 4] as? ByteArray ?: return null
        if (clock.size != ULong.SIZE_BYTES) return null

        return EntryIdentity(shard.toInt(), modelId.toUInt(), clock.readULongBigEndian(), recordKey, origin, versionstamp)
    }

    private fun decodeEntryPayload(identity: EntryIdentity, value: ByteArray): DecodedUpdate? {
        val decoded = decodeValue(value) ?: return null
        if (decoded.header.modelId != identity.modelId || decoded.update.version != identity.version ||
            !identity.recordKey.contentEquals(decoded.update.keyBytes.bytes) ||
            !identity.origin.contentEquals(decoded.header.origin.encodeToByteArray())
        ) return null
        return decoded.copy(commitVersion = identity.versionstamp.transactionVersion().readLongBigEndian())
    }

    private fun requireEntryPayload(identity: EntryIdentity, value: ByteArray, detail: String): DecodedUpdate {
        val decoded = try {
            decodeEntryPayload(identity, value)
        } catch (error: Exception) {
            if (!error.isSkippableDataError()) throw error
            throw ClusterLogIntegrityException(detail, error)
        }
        return decoded ?: throw ClusterLogIntegrityException(detail)
    }

    private fun decodeStoredEntry(
        tr: Transaction, key: ByteArray, value: ByteArray, identity: EntryIdentity, manifest: ClusterLogChunkManifest?,
    ): DecodedUpdate {
        if (manifest == null) {
            return requireEntryPayload(identity, value, "invalid inline update")
        }
        val chunkPrefix = chunkPrefixForMainKey(key) ?: throw ClusterLogIntegrityException("invalid chunked update key")
        val reconstructed = ByteArray(manifest.totalSize)
        var offset = 0
        // Bound the number of outstanding chunk reads, and release every future
        // even when an incomplete update stops the tail read.
        for (start in 0 until manifest.chunkCount step 8) {
            val reads = ArrayList<FdbFuture<ByteArray?>>(8)
            try {
                for (index in start until minOf(start + 8, manifest.chunkCount)) {
                    reads += tr.get(chunkKey(chunkPrefix, index))
                }
                for (chunkRead in reads) {
                    val chunk = chunkRead.awaitResult() ?: throw ClusterLogIntegrityException("missing chunk at offset $offset")
                    val expectedSize = minOf(maxChunkValueSize, manifest.totalSize - offset)
                    if (chunk.size != expectedSize) throw ClusterLogIntegrityException("invalid chunk size at offset $offset")
                    chunk.copyInto(reconstructed, offset)
                    offset += chunk.size
                }
            } finally {
                reads.forEach { it.cancel() }
            }
        }
        return requireEntryPayload(identity, reconstructed, "invalid reconstructed update")
    }

    internal fun buildLogKey(
        modelId: UInt,
        update: ClusterLogUpdate,
        versionstamp: Versionstamp,
    ): ByteArray = buildLogKey(
        shard = shardFor(modelId, update.keyBytes.bytes),
        modelId = modelId,
        hlcBytes = update.version.toBigEndianBytes(),
        keyBytes = update.keyBytes.bytes,
        origin = originBytes,
        versionstamp = versionstamp,
    )

    internal fun buildLegacyLogKey(modelId: UInt, update: ClusterLogUpdate): ByteArray =
        packVersionstampedTuple(
            Tuple.from(
                shardFor(modelId, update.keyBytes.bytes),
                modelId.toLong(),
                update.version.toBigEndianBytes(),
                update.keyBytes.bytes,
                originBytes,
                Versionstamp.incomplete(),
            )
        )

    private fun buildLogKey(
        shard: Int,
        modelId: UInt,
        hlcBytes: ByteArray,
        keyBytes: ByteArray,
        origin: ByteArray,
        versionstamp: Versionstamp,
    ): ByteArray = packVersionstampedTuple(
        Tuple.from(shard, modelId.toLong(), versionstamp, hlcBytes, keyBytes, origin),
    )

    private fun buildRetentionKey(
        shard: Int,
        modelId: UInt,
        hlcBytes: ByteArray,
        keyBytes: ByteArray,
        origin: ByteArray,
        versionstamp: Versionstamp,
        resentAt: ULong?,
    ): ByteArray = packVersionstampedTuple(
        if (resentAt == null) Tuple.from(retentionIndexMarker, shard, modelId.toLong(), hlcBytes, keyBytes, origin, versionstamp)
        else Tuple.from(replayRetentionIndexMarker, shard, modelId.toLong(), resentAt.toBigEndianBytes(), hlcBytes, keyBytes, origin, versionstamp),
    )

    private fun replayDeliveryKey(
        shard: Int, modelId: UInt, version: ULong, key: ByteArray, origin: ByteArray, stamp: Versionstamp,
    ): ByteArray = packVersionstampedTuple(
        Tuple.from(replayDeliveryClockMarker, shard, modelId.toLong(), stamp, version.toBigEndianBytes(), key, origin),
    )

    private fun replayDeliveryKey(identity: EntryIdentity): ByteArray =
        replayDeliveryKey(identity.shard, identity.modelId, identity.version, identity.recordKey, identity.origin, identity.versionstamp)

    private fun isWithinDeliveryWindow(tr: Transaction, identity: EntryIdentity, cursor: ClusterLogCursor): Boolean {
        val floor = cursor.minimumHlc ?: return true
        if (identity.version >= floor) return true
        if (!cursor.v2Active) return false
        val clock = tr.get(replayDeliveryKey(identity)).awaitResult() ?: return false
        if (clock.size != ULong.SIZE_BYTES) throw ClusterLogIntegrityException("invalid replay delivery clock")
        return clock.readULongBigEndian() >= floor
    }

    private fun buildChunkKey(
        shard: Int,
        modelId: UInt,
        hlcBytes: ByteArray,
        keyBytes: ByteArray,
        origin: ByteArray,
        versionstamp: Versionstamp,
        index: Int,
    ): ByteArray = packVersionstampedTuple(
        Tuple.from(chunkKeyMarker, shard, modelId.toLong(), versionstamp, hlcBytes, keyBytes, origin, index),
    )

    private fun chunkPrefixForMainKey(key: ByteArray): ByteArray? {
        val tuple = unpackLogTuple(key) ?: return null
        if (tuple.size < 6) return null
        val shard = tuple[0] as? Long ?: return null
        val modelId = tuple[1] as? Long ?: return null
        val versionstamp = tuple[2] as? Versionstamp ?: return null
        val hlcBytes = tuple[3] as? ByteArray ?: return null
        val keyBytes = tuple[4] as? ByteArray ?: return null
        val origin = tuple[5] as? ByteArray ?: return null
        if (!versionstamp.isComplete) return null
        return combineToByteArray(
            logPrefix,
            Tuple.from(chunkKeyMarker, shard, modelId, versionstamp, hlcBytes, keyBytes, origin).pack(),
        )
    }

    private fun chunkKey(prefix: ByteArray, index: Int): ByteArray =
        combineToByteArray(prefix, Tuple.from(index).pack())

    private fun chunkRangeForMainKey(key: ByteArray): Range? =
        chunkPrefixForMainKey(key)?.let(Range::startsWith)

    private fun packVersionstampedTuple(tuple: Tuple): ByteArray =
        if (tuple.items.any { it is Versionstamp && !it.isComplete }) {
            packWithAdjustedVersionstampOffset(logPrefix, tuple.packWithVersionstamp())
        } else {
            combineToByteArray(logPrefix, tuple.pack())
        }

    private fun versionstampFromLogKey(key: ByteArray): Versionstamp? {
        val tuple = unpackLogTuple(key) ?: return null
        if (tuple.size < 3) return null
        val orderField = tuple[2]
        val versionstamp = when (orderField) {
            is Versionstamp -> orderField
            is ByteArray -> if (tuple.size > 5) tuple[5] as? Versionstamp else null
            else -> null
        }
        return versionstamp?.takeIf { it.isComplete }
    }

    private fun v2RangeStart(shard: Int, modelId: UInt): ByteArray = combineToByteArray(
        logPrefix,
        Tuple.from(shard, modelId.toLong(), Versionstamp.complete(ByteArray(10))).pack(),
    )

    private fun decodeCursor(cursorKey: ByteArray?, shard: Int, modelId: UInt): ClusterLogCursor {
        if (cursorKey == null) return ClusterLogCursor()
        val encodedCursor = try {
            Tuple.fromBytes(cursorKey)
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: IndexOutOfBoundsException) {
            null
        }
        if (encodedCursor != null && encodedCursor.size > 0 && encodedCursor[0] == cursorMarker) {
            require(encodedCursor.size == 5) { "Invalid cluster-log cursor field count" }
            val legacyKey = encodedCursor[1]
            val v2Key = encodedCursor[2]
            val minimumHlcBytes = encodedCursor[3]
            val v2Active = encodedCursor[4]
            require(legacyKey == null || legacyKey is ByteArray) { "Invalid legacy cursor key" }
            require(v2Key == null || v2Key is ByteArray) { "Invalid V2 cursor key" }
            require(minimumHlcBytes == null || minimumHlcBytes is ByteArray) { "Invalid cursor HLC" }
            require(minimumHlcBytes == null || minimumHlcBytes.size == ULong.SIZE_BYTES) {
                "Invalid cursor HLC length"
            }
            require(v2Active is Boolean) { "Invalid cursor phase" }
            return ClusterLogCursor(
                legacyKey = legacyKey,
                v2Key = v2Key,
                minimumHlc = minimumHlcBytes?.readULongBigEndian(),
                v2Active = v2Active,
            ).also { validateCursor(it, shard, modelId) }
        }

        val logTuple = unpackLogTuple(cursorKey)
        return if (logTuple?.let { it.size >= 3 && it[2] is Versionstamp } == true) {
            ClusterLogCursor(v2Key = cursorKey, v2Active = true)
        } else {
            require(logTuple != null && logTuple.size >= 3 && logTuple[2] is ByteArray) {
                "Invalid unwrapped legacy cursor key"
            }
            ClusterLogCursor(legacyKey = cursorKey)
        }.also { validateCursor(it, shard, modelId) }
    }

    private fun validateCursor(cursor: ClusterLogCursor, shard: Int, modelId: UInt) {
        require(cursor.v2Active || cursor.v2Key == null) { "Commit-ordered cursor must be active" }
        cursor.legacyKey?.also { validateRegionCursor(it, shard, modelId, expectsV2 = false) }
        cursor.v2Key?.also { validateRegionCursor(it, shard, modelId, expectsV2 = true) }
    }

    private fun validateRegionCursor(key: ByteArray, shard: Int, modelId: UInt, expectsV2: Boolean) {
        if (!expectsV2) {
            // Legacy tailing and pruning can advance past a malformed row key.
            // The stored key is an exclusive seek position in this legacy range.
            require(key.matchesRangePart(0, shardModelPrefix(shard, modelId)) && key < v2RangeStart(shard, modelId)) {
                "Legacy cluster-log cursor lies outside its shard and model range"
            }
            return
        }
        val tuple = unpackLogTuple(key)
        require(tuple != null && tuple.size >= 3) { "Cluster-log cursor key is outside the log prefix" }
        require(tuple[0] == shard.toLong() && tuple[1] == modelId.toLong()) {
            "Cluster-log cursor key belongs to another shard or model"
        }
        require(tuple[2] is Versionstamp) { "Cluster-log cursor key belongs to the wrong format region" }
        require(decodeEntryIdentity(key) != null) { "Incomplete commit-ordered cursor identity" }
    }

    private fun encodeCursor(cursor: ClusterLogCursor): ByteArray = Tuple.from(
        cursorMarker,
        cursor.legacyKey,
        cursor.v2Key,
        cursor.minimumHlc?.toBigEndianBytes(),
        cursor.v2Active,
    ).pack()

    private data class ClusterLogCursor(
        val legacyKey: ByteArray? = null,
        val v2Key: ByteArray? = null,
        val minimumHlc: ULong? = null,
        // One-way transition: drain the persisted V1 backlog, then tail only commit-ordered V2 keys.
        // Operators must quiesce and upgrade every writer/reader before activation. Old binaries cannot
        // observe or enforce this marker, so concurrent V1 writes after activation are unsupported.
        val v2Active: Boolean = false,
    )

    private fun retentionRangeBefore(marker: String, shard: Int, modelId: UInt, cutoff: ULong): Range {
        val prefix = combineToByteArray(logPrefix, Tuple.from(marker, shard, modelId.toLong()).pack())
        val end = combineToByteArray(logPrefix, Tuple.from(marker, shard, modelId.toLong(), cutoff.toBigEndianBytes()).pack())
        return Range(prefix, end)
    }

    private fun mainLogKeyFromRetentionKey(key: ByteArray, marker: String): ByteArray? {
        val tuple = unpackLogTuple(key) ?: return null
        val revisionIndex = if (marker == replayRetentionIndexMarker) 4 else 3
        if (tuple.size != revisionIndex + 4 || tuple[0] != marker) return null
        val shard = tuple[1] as? Long ?: return null
        val modelId = tuple[2] as? Long ?: return null
        val hlcBytes = tuple[revisionIndex] as? ByteArray ?: return null
        val keyBytes = tuple[revisionIndex + 1] as? ByteArray ?: return null
        val origin = tuple[revisionIndex + 2] as? ByteArray ?: return null
        val versionstamp = tuple[revisionIndex + 3] as? Versionstamp ?: return null
        if (shard !in 0..Int.MAX_VALUE.toLong() || modelId !in 0..UInt.MAX_VALUE.toLong()) return null
        return buildLogKey(shard.toInt(), modelId.toUInt(), hlcBytes, keyBytes, origin, versionstamp)
    }

    private fun unpackLogTuple(key: ByteArray): Tuple? {
        if (key.size <= logPrefix.size || !key.startsWith(logPrefix)) return null
        return try {
            Tuple.fromBytes(key, logPrefix.size, key.size - logPrefix.size)
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: IndexOutOfBoundsException) {
            null
        }
    }

    private fun shardFor(modelId: UInt, keyBytes: ByteArray): Int = shardForModelKey(modelId, keyBytes, shardCount)

    private fun encodeValuesBytes(dataModel: IsRootDataModel, values: maryk.core.values.Values<*>): ByteArray {
        val ctx = RequestContext(definitionsContext, dataModel = dataModel)
        @Suppress("UNCHECKED_CAST")
        val typedValues = values as maryk.core.values.Values<IsRootDataModel>
        @Suppress("UNCHECKED_CAST")
        val serializer =
            dataModel.Serializer as IsDataModelSerializer<maryk.core.values.Values<IsRootDataModel>, IsRootDataModel, RequestContext>
        val cache = WriteCache()
        val len = serializer.calculateProtoBufLength(typedValues, cache, ctx)
        val out = ByteArray(len)
        var i = 0
        serializer.writeProtoBuf(typedValues, cache, { b -> out[i++] = b }, ctx)
        return out
    }

    private fun decodeValuesBytes(
        ctx: RequestContext,
        dataModel: IsRootDataModel,
        bytes: ByteArray,
        offset: Int,
        length: Int
    ): maryk.core.values.Values<*>? {
        var i = offset
        val end = offset + length
        @Suppress("UNCHECKED_CAST")
        val serializer =
            dataModel.Serializer as IsDataModelSerializer<maryk.core.values.Values<IsRootDataModel>, IsRootDataModel, RequestContext>
        return try {
            serializer.readProtoBuf(length, { bytes[i++] }, ctx).also {
                if (i != end) return null
            }
        } catch (_: ParseException) {
            null
        }
    }

    private fun encodeChangesBytes(dataModel: IsRootDataModel, changes: List<maryk.core.query.changes.IsChange>): ByteArray {
        val ctx = RequestContext(definitionsContext, dataModel = dataModel)
        val cache = WriteCache()
        val vc = VersionedChanges(version = 0uL, changes = changes)
        val serializer = VersionedChanges.Serializer
        val len = serializer.calculateObjectProtoBufLength(vc, cache, ctx)
        val out = ByteArray(len)
        var i = 0
        serializer.writeObjectProtoBuf(vc, cache, { b -> out[i++] = b }, ctx)
        return out
    }

    private fun decodeChangesBytes(
        ctx: RequestContext,
        bytes: ByteArray,
        offset: Int,
        length: Int
    ): List<maryk.core.query.changes.IsChange>? {
        var i = offset
        val end = offset + length
        return try {
            val serializer = VersionedChanges.Serializer
            val values = serializer.readProtoBuf(length, { bytes[i++] }, ctx).toDataObject()
            if (i != end) return null
            values.changes
        } catch (_: ParseException) {
            null
        }
    }

    companion object {
        fun retentionDefault(): Duration = 60.minutes
        fun skewMarginDefault(): Duration = 5.minutes

        fun cutoffTimestamp(retention: Duration): ULong {
            return cutoffTimestamp(retention, HLC().toPhysicalUnixTime())
        }

        internal fun cutoffTimestamp(retention: Duration, nowMs: ULong): ULong {
            // Keep a skew margin to avoid early deletion when writers/readers have clock drift.
            val retentionMs = (retention + skewMarginDefault()).inWholeMilliseconds.toULong()
            val cutoffMs = if (retentionMs >= nowMs) 0uL else nowMs - retentionMs
            return HLC(cutoffMs, 0u).timestamp
        }
    }
}

private fun versionstampedValuePlaceholder(): ByteArray {
    val vsLen = Versionstamp.LENGTH
    val out = ByteArray(vsLen + 4) { 0xFF.toByte() }
    out.writeIntLittleEndian(vsLen, 0)
    return out
}

private data class ClusterLogChunkManifest(
    val totalSize: Int,
    val chunkCount: Int,
)

private fun encodeChunkManifest(totalSize: Int, chunkCount: Int): ByteArray {
    require(totalSize > maxChunkValueSize) { "Chunked cluster-log value should exceed the inline limit" }
    require(chunkCount > 1) { "Chunked cluster-log value should use multiple chunks" }
    return ByteArray(chunkManifestMagic.size + Int.SIZE_BYTES * 2).also { bytes ->
        chunkManifestMagic.copyInto(bytes)
        bytes.writeIntBigEndian(chunkManifestMagic.size, totalSize)
        bytes.writeIntBigEndian(chunkManifestMagic.size + Int.SIZE_BYTES, chunkCount)
    }
}

private fun decodeChunkManifest(value: ByteArray): ClusterLogChunkManifest? {
    if (!value.isChunkManifest()) return null
    val totalSize = value.readIntBigEndian(chunkManifestMagic.size)
    val chunkCount = value.readIntBigEndian(chunkManifestMagic.size + Int.SIZE_BYTES)
    if (totalSize !in (maxChunkValueSize + 1)..maxChunkedValueSize || chunkCount <= 1) return null
    if (((totalSize - 1) / maxChunkValueSize) + 1 != chunkCount) return null
    return ClusterLogChunkManifest(totalSize, chunkCount)
}

private fun ByteArray.isChunkManifest(): Boolean =
    size == chunkManifestMagic.size + Int.SIZE_BYTES * 2 &&
        matchesRangePart(0, chunkManifestMagic)

internal fun packWithAdjustedVersionstampOffset(prefix: ByteArray, packedWithVersionstamp: ByteArray): ByteArray {
    require(packedWithVersionstamp.size >= 4) { "Versionstamped tuple must include 4-byte offset trailer" }
    val payloadLen = packedWithVersionstamp.size - 4
    val offset = packedWithVersionstamp.readIntLittleEndian(payloadLen)
    require(offset >= 0) { "Versionstamp offset cannot be negative: $offset" }
    require(offset <= Int.MAX_VALUE - prefix.size) { "Versionstamp offset exceeds Int range" }
    val newOffset = offset + prefix.size
    val outputSize = prefix.size
        .checkedClusterLogByteLengthPlus(payloadLen)
        .checkedClusterLogByteLengthPlus(4)

    val out = ByteArray(outputSize)
    prefix.copyInto(out, 0)
    packedWithVersionstamp.copyInto(out, prefix.size, 0, payloadLen)
    out.writeIntLittleEndian(prefix.size + payloadLen, newOffset)
    return out
}

internal fun Int.checkedClusterLogByteLengthPlus(addend: Int): Int {
    require(addend >= 0) { "Cluster log byte length cannot be negative: $addend" }
    require(this <= Int.MAX_VALUE - addend) { "Cluster log byte length exceeds Int range" }
    return this + addend
}

private fun ULong.toBigEndianBytes(): ByteArray {
    val out = ByteArray(8)
    out[0] = ((this shr 56) and 0xFFu).toByte()
    out[1] = ((this shr 48) and 0xFFu).toByte()
    out[2] = ((this shr 40) and 0xFFu).toByte()
    out[3] = ((this shr 32) and 0xFFu).toByte()
    out[4] = ((this shr 24) and 0xFFu).toByte()
    out[5] = ((this shr 16) and 0xFFu).toByte()
    out[6] = ((this shr 8) and 0xFFu).toByte()
    out[7] = (this and 0xFFu).toByte()
    return out
}

private fun ByteArray.readIntLittleEndian(offset: Int): Int {
    return (this[offset].toInt() and 0xFF) or
        ((this[offset + 1].toInt() and 0xFF) shl 8) or
        ((this[offset + 2].toInt() and 0xFF) shl 16) or
        ((this[offset + 3].toInt() and 0xFF) shl 24)
}

private fun ByteArray.writeIntLittleEndian(offset: Int, value: Int) {
    this[offset] = (value and 0xFF).toByte()
    this[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    this[offset + 2] = ((value ushr 16) and 0xFF).toByte()
    this[offset + 3] = ((value ushr 24) and 0xFF).toByte()
}

private fun ByteArray.readIntBigEndian(offset: Int): Int =
    ((this[offset].toInt() and 0xFF) shl 24) or
        ((this[offset + 1].toInt() and 0xFF) shl 16) or
        ((this[offset + 2].toInt() and 0xFF) shl 8) or
        (this[offset + 3].toInt() and 0xFF)

private fun ByteArray.writeIntBigEndian(offset: Int, value: Int) {
    this[offset] = ((value ushr 24) and 0xFF).toByte()
    this[offset + 1] = ((value ushr 16) and 0xFF).toByte()
    this[offset + 2] = ((value ushr 8) and 0xFF).toByte()
    this[offset + 3] = (value and 0xFF).toByte()
}

private fun ByteArray.readLongBigEndian(): Long {
    require(size >= Long.SIZE_BYTES) { "Transaction version should contain at least 8 bytes" }
    var value = 0L
    for (index in 0 until Long.SIZE_BYTES) {
        value = (value shl Byte.SIZE_BITS) or (this[index].toLong() and 0xFFL)
    }
    return value
}

private fun ByteArray.readULongBigEndian(): ULong {
    require(size >= ULong.SIZE_BYTES) { "HLC should contain at least 8 bytes" }
    var value = 0uL
    for (index in 0 until ULong.SIZE_BYTES) {
        value = (value shl Byte.SIZE_BITS) or (this[index].toULong() and 0xFFuL)
    }
    return value
}

private fun ByteArray.startsWith(prefix: ByteArray): Boolean {
    if (size < prefix.size) return false
    for (index in prefix.indices) {
        if (this[index] != prefix[index]) return false
    }
    return true
}
