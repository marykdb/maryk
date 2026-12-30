package maryk.sync

/** A device needs only the transport serializer and stable field numbers. */
@Deprecated("Use maryk.serialization.PayloadCodec", ReplaceWith("PayloadCodec", "maryk.serialization.PayloadCodec"))
interface PayloadCodec<T : Any> {
    fun packValue(value: T): String
    fun unpack(payload: String): T
}
