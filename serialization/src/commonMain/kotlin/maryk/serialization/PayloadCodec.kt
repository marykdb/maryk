package maryk.serialization

import maryk.sync.PayloadCodec as LegacyPayloadCodec

/** Encodes and decodes a value using a numbered payload. */
@Suppress("DEPRECATION")
interface PayloadCodec<T : Any> : LegacyPayloadCodec<T> {
    override fun packValue(value: T): String
    override fun unpack(payload: String): T
}
