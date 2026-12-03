package maryk.datastore.shared

import kotlinx.coroutines.test.runTest
import maryk.core.query.responses.TransactionResponse
import maryk.core.query.responses.TransactionStatus
import maryk.datastore.shared.encryption.AesGcmHmacSha256EncryptionProvider
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class ProtectedTransactionReceiptTest {
    @Test
    fun sensitiveReceiptsProtectTheFingerprintAndBindTheTransactionIdentity() = runTest {
        val keys = AesGcmHmacSha256EncryptionProvider.generateKeyMaterial()
        val provider = AesGcmHmacSha256EncryptionProvider(keys.encryptionKey, keys.tokenKey)
        val fingerprint = ByteArray(32) { 0x41 }
        val plain = AtomicReceiptCodec(emptyMap()).transactionReceipt(
            fingerprint, TransactionResponse(TransactionStatus.Committed, version = 123uL),
        )
        val protected = protectTransactionReceipt(plain, "receipt-a", 123uL, provider, required = true)
        assertEquals(123uL, readCommittedTransactionReceiptVersion(protected))
        assertFalse(protected.asList().windowed(fingerprint.size).any { it == fingerprint.asList() })
        assertContentEquals(plain, openTransactionReceipt(protected, "receipt-a", provider))
        assertFailsWith<Throwable> { openTransactionReceipt(protected, "receipt-b", provider) }
        val alteredClock = protected.copyOf().also { it[6] = (it[6].toInt() xor 1).toByte() }
        assertFailsWith<Throwable> { openTransactionReceipt(alteredClock, "receipt-a", provider) }
    }
}
