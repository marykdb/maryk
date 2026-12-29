package maryk.sync

/** A device needs only the transport serializer and stable field numbers. */
interface PayloadCodec<T : Any> {
    fun packValue(value: T): String
    fun unpack(payload: String): T
}
