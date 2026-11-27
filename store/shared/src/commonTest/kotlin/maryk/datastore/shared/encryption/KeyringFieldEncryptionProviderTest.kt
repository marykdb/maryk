package maryk.datastore.shared.encryption

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KeyringFieldEncryptionProviderTest {
    @Test
    fun activeEnvelopeMustAuthenticateBeforeTheCursorCanAdvance() = runTest {
        val cipher = AesGcmHmacSha256EncryptionProvider(ByteArray(32) { 5 }, ByteArray(32) { 6 })
        val keyring = KeyringFieldEncryptionProvider("active", mapOf("active" to cipher))
        val first = FieldEncryptionContext(7u, byteArrayOf(1), byteArrayOf(3))
        val payload = FieldEncryptionEnvelope.Contextual.magic + keyring.encrypt(first, byteArrayOf(42))
        val state = ReEncryptionState(targetKeyId = "active")
        var checkpoint: ReEncryptionState? = null
        suspend fun run(recordKey: ByteArray) = runReEncryptionBatch(
            provider = keyring,
            state = state,
            read = { ReEncryptionBatch(listOf(EncryptedFieldRecord(byteArrayOf(1), 7u, recordKey, byteArrayOf(3), payload)), null) },
            write = { _, _ -> error("A current envelope must never be rewritten") },
            persistState = { checkpoint = it },
        )
        assertFails { run(byteArrayOf(2)) }
        assertNull(checkpoint)
        assertEquals(ReEncryptionStatus.Completed, run(byteArrayOf(1)).status)
        assertEquals(1uL, checkpoint?.processed)
    }

    @Test
    fun payloadKeyCanRotateWithoutChangingLookupTokens() = runTest {
        val keys = mapOf("old" to XorProvider(1), "new" to XorProvider(2))
        val tokenKey = XorProvider(3)
        val old = KeyringFieldEncryptionProvider(tokenKey, "old", keys)
        val rotated = KeyringFieldEncryptionProvider(tokenKey, "new", keys)
        val plain = byteArrayOf(99)
        val ref = byteArrayOf(42)

        assertEquals("new", rotated.keyId(rotated.encrypt(plain)))
        assertContentEquals(plain, rotated.decrypt(old.encrypt(plain)))
        val oldToken = old.deriveDeterministicToken(1u, ref, plain)
        assertContentEquals(oldToken, rotated.deriveDeterministicToken(1u, ref, plain))
        assertContentEquals(oldToken, rotated.deriveDeterministicTokenCandidates(1u, ref, plain).single())
    }

    @Test
    fun unencodableKeyIdsCannotProduceUnreadableCiphertext() {
        for (code in listOf(0xD800, 0xDC00)) {
            val id = charArrayOf(code.toChar()).concatToString()
            assertEquals(code, id.single().code)
            assertFailsWith<IllegalArgumentException> {
                KeyringFieldEncryptionProvider(id, mapOf(id to XorProvider(1)))
            }
        }
    }

    @Test
    fun malformedKeyIdBytesCannotSelectAReplacementCharacterKey() = runTest {
        val keyring = KeyringFieldEncryptionProvider("\uFFFD", mapOf("\uFFFD" to XorProvider(1)))
        val envelope = keyring.encrypt(byteArrayOf(42))
        // Three bytes still occupy the declared key-id length, but no longer form UTF-8.
        val keyIdOffset = envelope.size - 1 - "\uFFFD".encodeToByteArray().size
        envelope[keyIdOffset] = 0xED.toByte()
        envelope[keyIdOffset + 1] = 0xA0.toByte()
        envelope[keyIdOffset + 2] = 0x80.toByte()
        assertNull(keyring.keyId(envelope))
        assertFailsWith<IllegalArgumentException> { keyring.decrypt(envelope) }
    }

    @Test
    fun contextualCiphertextsRejectMalformedKeyIds() = runTest {
        val cipher = AesGcmHmacSha256EncryptionProvider(ByteArray(32) { 1 }, ByteArray(32) { 2 })
        val keyring = KeyringFieldEncryptionProvider("\uFFFD", mapOf("\uFFFD" to cipher))
        val context = FieldEncryptionContext(1u, byteArrayOf(2), byteArrayOf(3))
        val plain = byteArrayOf(42)
        val envelope = keyring.encrypt(context, plain)
        assertContentEquals(plain, keyring.decrypt(context, envelope))
        val offset = envelope.size - cipher.encrypt(context, plain).size - "\uFFFD".encodeToByteArray().size
        envelope[offset] = 0xED.toByte()
        envelope[offset + 1] = 0xA0.toByte()
        envelope[offset + 2] = 0x80.toByte()
        assertNull(keyring.keyId(envelope))
        assertFailsWith<IllegalArgumentException> { keyring.decrypt(context, envelope) }
    }

    @Test
    fun tokenReadKeyConfigurationIsOwned() = runTest {
        val reads = mutableListOf("old")
        val keyring = KeyringFieldEncryptionProvider("current", mapOf(
            "old" to XorProvider(1), "current" to XorProvider(2),
        ), tokenReadKeyIds = reads)
        reads.clear()
        val candidates = keyring.deriveDeterministicTokenCandidates(1u, byteArrayOf(1), byteArrayOf(42))
        assertEquals(2, candidates.size)
        assertContentEquals(byteArrayOf(1), candidates.last())
    }

    @Test
    fun readsLegacyAndPreviousKeysAndWritesActiveKey() = runTest {
        val old = XorProvider(1)
        val current = XorProvider(2)
        val keyring = KeyringFieldEncryptionProvider(
            activeKeyId = "current",
            providers = mapOf("old" to old, "current" to current),
            legacyProvider = old,
        )
        val plain = "secret".encodeToByteArray()
        val legacy = old.encrypt(plain)
        val oldEnvelope = KeyringFieldEncryptionProvider(
            activeKeyId = "old",
            providers = mapOf("old" to old),
        ).encrypt(plain)
        val currentEnvelope = keyring.encrypt(plain)

        assertContentEquals(plain, keyring.decrypt(legacy))
        assertContentEquals(plain, keyring.decrypt(oldEnvelope))
        assertContentEquals(plain, keyring.decrypt(currentEnvelope))
        assertTrue(keyring.needsReEncryption(legacy))
        assertTrue(keyring.needsReEncryption(oldEnvelope))
        assertFalse(keyring.needsReEncryption(currentEnvelope))
        assertEquals("current", keyring.keyId(currentEnvelope))
        val tokenCandidates = keyring.deriveDeterministicTokenCandidates(1u, byteArrayOf(1), plain)
        assertEquals(2, tokenCandidates.size)
        assertContentEquals(byteArrayOf(2), tokenCandidates.first())
    }

    @Test
    fun legacyPayloadStartingWithVersionByteIsNotMisclassified() = runTest {
        val legacy = XorProvider(1)
        val keyring = KeyringFieldEncryptionProvider(
            activeKeyId = "current",
            providers = mapOf("current" to XorProvider(2)),
            legacyProvider = legacy,
        )
        val plain = byteArrayOf(3, 9, 12)
        val legacyPayload = legacy.encrypt(plain)

        assertEquals(2.toByte(), legacyPayload.first())
        assertContentEquals(plain, keyring.decrypt(legacyPayload))
        assertContentEquals(byteArrayOf(), keyring.decrypt(byteArrayOf()))
    }

    @Test
    fun readsUnwrappedLegacyContextualCiphertext() = runTest {
        val legacy = AesGcmHmacSha256EncryptionProvider(
            encryptionKey = ByteArray(32) { 1 },
            tokenKey = ByteArray(32) { 2 },
        )
        val current = AesGcmHmacSha256EncryptionProvider(
            encryptionKey = ByteArray(32) { 3 },
            tokenKey = ByteArray(32) { 4 },
        )
        val keyring = KeyringFieldEncryptionProvider(
            activeKeyId = "current",
            providers = mapOf("current" to current),
            legacyProvider = legacy,
        )
        val context = FieldEncryptionContext(1u, byteArrayOf(2), byteArrayOf(3))
        val plain = "legacy contextual".encodeToByteArray()
        val unwrappedCiphertext = legacy.encrypt(context, plain)

        assertContentEquals(plain, keyring.decrypt(context, unwrappedCiphertext))
        assertTrue(keyring.needsReEncryption(unwrappedCiphertext))
    }

    @Test
    fun reEncryptionStateResumesByCursor() = runTest {
        val old = XorProvider(1)
        val current = XorProvider(2)
        val oldEnvelope = KeyringFieldEncryptionProvider("old", mapOf("old" to old))
            .encrypt("secret".encodeToByteArray())
        val persistedOldEnvelope = FieldEncryptionEnvelope.Legacy.magic + oldEnvelope
        val keyring = KeyringFieldEncryptionProvider(
            activeKeyId = "current",
            providers = mapOf("old" to old, "current" to current),
        )
        var written: ByteArray? = null
        var persisted: ReEncryptionState? = null
        val result = runReEncryptionBatch(
            provider = keyring,
            state = ReEncryptionState(targetKeyId = "current"),
            read = {
                ReEncryptionBatch(
                    listOf(
                        EncryptedFieldRecord(
                            id = byteArrayOf(1),
                            modelId = 1u,
                            recordKey = byteArrayOf(2),
                            reference = byteArrayOf(3),
                            payload = persistedOldEnvelope,
                        )
                    ),
                    null,
                )
            },
            write = { _, payload -> written = payload },
            persistState = { persisted = it },
        )

        assertEquals(ReEncryptionStatus.Completed, result.status)
        assertEquals(1uL, result.processed)
        assertEquals(result, persisted)
        val rotated = requireNotNull(written)
        val envelopeSize = FieldEncryptionEnvelope.Contextual.magic.size
        assertContentEquals(
            "secret".encodeToByteArray(),
            keyring.decrypt(
                FieldEncryptionContext(1u, byteArrayOf(2), byteArrayOf(3)),
                rotated,
                envelopeSize,
                rotated.size - envelopeSize,
            ),
        )
    }

    @Test
    fun reEncryptionRotatesContextualPersistedFieldEnvelope() = runTest {
        val oldProvider = AesGcmHmacSha256EncryptionProvider(
            encryptionKey = ByteArray(32) { 1 },
            tokenKey = ByteArray(32) { 2 },
        )
        val currentProvider = AesGcmHmacSha256EncryptionProvider(
            encryptionKey = ByteArray(32) { 3 },
            tokenKey = ByteArray(32) { 4 },
        )
        val oldKeyring = KeyringFieldEncryptionProvider("old", mapOf("old" to oldProvider))
        val keyring = KeyringFieldEncryptionProvider(
            activeKeyId = "current",
            providers = mapOf("old" to oldProvider, "current" to currentProvider),
        )
        val modelId = 42u
        val recordKey = byteArrayOf(1, 2, 3)
        val reference = byteArrayOf(4, 5)
        val context = FieldEncryptionContext(modelId, recordKey, reference)
        val plain = "persisted secret".encodeToByteArray()
        val oldPersistedPayload = FieldEncryptionEnvelope.Contextual.magic + oldKeyring.encrypt(context, plain)
        var written: ByteArray? = null

        runReEncryptionBatch(
            provider = keyring,
            state = ReEncryptionState(targetKeyId = "current"),
            read = {
                ReEncryptionBatch(
                    records = listOf(
                        EncryptedFieldRecord(
                            id = byteArrayOf(9),
                            modelId = modelId,
                            recordKey = recordKey,
                            reference = reference,
                            payload = oldPersistedPayload,
                        )
                    ),
                    nextCursor = null,
                )
            },
            write = { _, payload -> written = payload },
            persistState = {},
        )

        val rotated = requireNotNull(written)
        assertEquals(FieldEncryptionEnvelope.Contextual, FieldEncryptionEnvelope.fromSensitiveValue(rotated))
        val envelopeSize = FieldEncryptionEnvelope.Contextual.magic.size
        assertEquals("current", keyring.keyId(rotated, envelopeSize, rotated.size - envelopeSize))
        assertContentEquals(
            plain,
            keyring.decrypt(context, rotated, envelopeSize, rotated.size - envelopeSize),
        )
    }
}

private class XorProvider(private val mask: Byte) : ContextualFieldEncryptionProvider, SensitiveIndexTokenProvider {
    override suspend fun encrypt(value: ByteArray, offset: Int, length: Int): ByteArray =
        value.copyOfRange(offset, offset + length).also { bytes ->
            bytes.indices.forEach { bytes[it] = (bytes[it].toInt() xor mask.toInt()).toByte() }
        }

    override suspend fun decrypt(value: ByteArray, offset: Int, length: Int): ByteArray =
        encrypt(value, offset, length)

    override suspend fun encrypt(
        context: FieldEncryptionContext,
        value: ByteArray,
        offset: Int,
        length: Int,
    ): ByteArray = encrypt(value, offset, length)

    override suspend fun decrypt(
        context: FieldEncryptionContext,
        value: ByteArray,
        offset: Int,
        length: Int,
    ): ByteArray = decrypt(value, offset, length)

    override suspend fun deriveDeterministicToken(
        modelId: UInt,
        reference: ByteArray,
        value: ByteArray,
        offset: Int,
        length: Int,
    ): ByteArray = byteArrayOf(mask)
}
