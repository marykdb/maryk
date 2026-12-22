package maryk.datastore.shared

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import maryk.core.models.key
import maryk.core.query.changes.Change
import maryk.core.query.changes.Check
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.responses.AddResponse
import maryk.core.query.responses.AtomicFailureCode
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.DeleteResponse
import maryk.core.query.responses.TransactionResponse
import maryk.core.query.responses.TransactionStatus
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.datastore.shared.encryption.AesGcmHmacSha256EncryptionProvider
import maryk.test.models.SimpleMarykModel

class CompactReceiptTest {
    private val model = SimpleMarykModel
    private val codec = AtomicReceiptCodec(mapOf(1u to model))
    private val row = model.create { value with "ha-compact" }
    private val keys = List(3) { model.key(row) }

    @Test
    fun mixedGroupsPreserveClocksAndRejectPartialMatches() = runTest {
        val ref = model.ref { value }
        val edit = model.change(keys[0].change(Change(ref with "ha-next")))
        for (atomic in listOf(false, true)) {
            val remove = if (atomic) model.delete(keys[1]) else model.delete(keys[1], keys[2])
            val members = if (atomic) listOf(edit, remove)
                else listOf(model.get(keys[1]), edit, model.get(keys[0]), remove, model.get(keys[2]))
            val request = TransactionRequest("mixed", members, commit = true, initialStateChecks = atomic)
            val fingerprint = codec.transactionFingerprint(request)
            val changeVersion = if (atomic) 42uL else 39uL
            val deleteVersion = if (atomic) 42uL else 41uL
            val changed = ChangeResponse(model, listOf(ChangeSuccess(changeVersion, null)))
            val deleted = DeleteResponse(model, List(remove.keys.size) { DeleteSuccess(deleteVersion) })
            val result = TransactionResponse(TransactionStatus.Committed, listOf(changed, deleted), version = 42uL)
            val compact = codec.transactionReceipt(fingerprint, result, request)
            assertEquals(CompactReceiptVersion, transactionReceiptVersion(compact))
            assertEquals(result, codec.replayTransaction(compact, fingerprint, request))
            for (responses in listOf(
                listOf(changed), listOf(deleted, changed), listOf(changed, deleted, deleted),
                listOf(changed.copy(statuses = listOf(ChangeSuccess(1uL, null))), deleted),
                listOf(changed.copy(statuses = listOf(ChangeSuccess(changeVersion, emptyList()))), deleted),
                listOf(changed, deleted.copy(statuses = emptyList())),
                listOf(changed, deleted.copy(statuses = List(remove.keys.size) { DeleteSuccess(1uL) }))
            )) {
                val unexpected = result.copy(responses = responses)
                assertEquals(CurrentReceiptVersion, transactionReceiptVersion(codec.transactionReceipt(fingerprint, unexpected, request)))
            }
            if (!atomic) assertFails { request.expandCompactReceipt(result.copy(version = 3uL, responses = emptyList())) }
        }
        val check = TransactionRequest("check", listOf(model.change(keys[0].change(Check(ref with "ha-next")))), commit = true)
        assertFails { check.expandCompactReceipt(TransactionResponse(TransactionStatus.Committed, version = 42uL)) }
    }

    @Test
    fun fullAndCompactFormatsPreserveExactKeysGroupingAndClocks() = runTest {
        for (atomic in listOf(false, true)) {
            val groups = keys.chunked(if (atomic) 1 else 2)
            val request = TransactionRequest("compact", groups.map { group ->
                model.add(*group.map { it to row }.toTypedArray())
            }, commit = true, initialStateChecks = atomic)
            val response = TransactionResponse(TransactionStatus.Committed, groups.mapIndexed { i, group ->
                AddResponse(model, group.map { AddSuccess(it, if (atomic) 42uL else 41uL + i.toULong(), emptyList()) })
            }, version = 42uL)
            val fingerprint = codec.transactionFingerprint(request)
            val full = codec.transactionReceipt(fingerprint, response)
            val compact = codec.transactionReceipt(fingerprint, response, request)
            assertEquals(CurrentReceiptVersion, transactionReceiptVersion(full))
            assertEquals(CompactReceiptVersion, transactionReceiptVersion(compact))
            assertTrue(compact.size < full.size)
            for (bytes in listOf(full, compact)) {
                assertEquals(42uL, readCommittedTransactionReceiptVersion(bytes))
                val selected = codec.transactionFingerprints(request, bytes)
                assertEquals(null, selected.released)
                assertContentEquals(fingerprint, selected.current)
                assertEquals(response, codec.replayTransaction(bytes, selected, request))
                val other = fingerprint.copyOf().apply { this[0] = (this[0].toInt() xor 1).toByte() }
                assertEquals(AtomicFailureCode.ChangeSetMismatch, codec.replayTransaction(bytes, other, request).failure?.code)
            }
            assertEquals(response, codec.replayTransaction(full.copyOfRange(TransactionReceiptHeaderSize, full.size), fingerprint, request))
            assertFails { codec.replayTransaction(compact.copyOf(TransactionReceiptHeaderSize + 32), fingerprint, request) }
            assertFails { codec.replayTransaction(tagCompactReceipt(full.copyOfRange(TransactionReceiptHeaderSize, full.size)), fingerprint, request) }
        }
    }

    @Test
    fun changesAndUnexpectedVersionsStayFull() = runTest {
        val request = TransactionRequest("full", listOf(model.add(keys[0] to row)), commit = true)
        val fingerprint = codec.transactionFingerprint(request)
        for (status in listOf(AddSuccess(keys[0], 41uL, emptyList()), AddSuccess(keys[0], 42uL, listOf(ObjectCreate)))) {
            val reply = TransactionResponse(TransactionStatus.Committed, listOf(AddResponse(model, listOf(status))), version = 42uL)
            assertContentEquals(codec.transactionReceipt(fingerprint, reply), codec.transactionReceipt(fingerprint, reply, request))
        }
    }

    @Test
    fun encryptedCompactReceiptBindsTheOriginalIdAndClock() = runTest {
        val request = TransactionRequest("protected", listOf(model.add(keys[0] to row)), commit = true)
        val fingerprint = codec.transactionFingerprint(request)
        val response = TransactionResponse(TransactionStatus.Committed,
            listOf(AddResponse(model, listOf(AddSuccess(keys[0], 42uL, emptyList())))), version = 42uL)
        val plain = codec.transactionReceipt(fingerprint, response, request)
        val material = AesGcmHmacSha256EncryptionProvider.generateKeyMaterial()
        val provider = AesGcmHmacSha256EncryptionProvider(material.encryptionKey, material.tokenKey)
        val encrypted = protectTransactionReceipt(plain, request.transactionId, 42uL, provider, true)
        assertEquals(42uL, readCommittedTransactionReceiptVersion(encrypted))
        val opened = openTransactionReceipt(encrypted, request.transactionId, provider)
        assertEquals(response, codec.replayTransaction(opened, fingerprint, request))
        assertFails { openTransactionReceipt(encrypted, "other", provider) }
        val wrongClock = protectTransactionReceipt(plain, request.transactionId, 43uL, provider, true)
        assertFails { openTransactionReceipt(wrongClock, request.transactionId, provider) }
    }
}
