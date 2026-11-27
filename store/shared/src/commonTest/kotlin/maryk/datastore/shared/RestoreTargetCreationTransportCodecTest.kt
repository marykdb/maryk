package maryk.datastore.shared

import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.properties.types.Key
import maryk.test.models.Log
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RestoreTargetCreationTransportCodecTest {
    @Test
    fun roundTripsFixedWidthKeysAndUnsignedVersions() {
        val versions = linkedMapOf(key(1) to 20uL, key(2) to (ULong.MAX_VALUE - 2uL))
        val payload = RestoreTargetCreationTransportCodec.encode(Log, versions, 128)
        assertEquals(versions, RestoreTargetCreationTransportCodec.decode(Log, payload, 128))
        assertFailsWith<RequestException> { RestoreTargetCreationTransportCodec.decode(Log, payload.dropLast(1).toByteArray(), 128) }
        assertFailsWith<RequestException> { RestoreTargetCreationTransportCodec.decode(Log, payload, payload.size - 1) }
    }

    @Test
    fun rejectsDuplicateKeysAndUnsafeVersions() {
        val first = key(1)
        val payload = RestoreTargetCreationTransportCodec.encode(Log, linkedMapOf(first to 20uL, key(2) to 30uL), 128)
        first.bytes.copyInto(payload, destinationOffset = first.size)
        assertFailsWith<RequestException> { RestoreTargetCreationTransportCodec.decode(Log, payload, 128) }
        assertFailsWith<RequestException> { RestoreTargetCreationTransportCodec.encode(Log, mapOf(first to ULong.MAX_VALUE), 128) }
    }

    @Test
    fun keepsEachCreationVersionPairedWithItsKeyRegardlessOfViewOrder() {
        val entries = linkedMapOf(key(1) to 20uL, key(2) to 30uL)
        val independentViews = object : Map<Key<IsRootDataModel>, ULong> by entries {
            override val values: Collection<ULong> get() = entries.values.reversed()
        }
        val payload = RestoreTargetCreationTransportCodec.encode(Log, independentViews, 128)
        assertEquals(entries, RestoreTargetCreationTransportCodec.decode(Log, payload, 128))
    }

    @Test
    fun restoreTargetVerificationOwnsTheInputsWhileWaitingForStorage() {
        val original = key(1)
        val keys = mutableListOf(original)
        val versions = mutableMapOf(original to 20uL)
        val request = VerifyRestoreTargetAbsenceRequest(Log, keys, versions)
        keys[0] = key(2)
        versions[original] = 30uL

        assertEquals(listOf(original), request.keys)
        assertEquals(mapOf(original to 20uL), request.creations)
    }

    private fun key(id: Byte) = Key<IsRootDataModel>(ByteArray(Log.Meta.keyByteSize) { id })
}
