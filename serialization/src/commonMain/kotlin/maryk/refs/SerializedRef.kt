@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package maryk.refs

import kotlinx.serialization.KSerializer

/** Serialization metadata stays on the DTO side of the storage boundary. */
private class SerializedRef<M : Any, V> @OptIn(GeneratedRefApi::class) constructor(
    path: List<Step>, val codec: KSerializer<V>, read: (M) -> V
) : Ref<M, V>(path, read) {
    override val acceptsNull get() = codec.descriptor.isNullable
}

@GeneratedRefApi
@Suppress("FunctionName")
fun <M : Any, V> Ref(path: List<Step>, serializer: KSerializer<V>?, read: (M) -> V): Ref<M, V> =
    if (serializer == null) Ref(path, read) else SerializedRef(path, serializer, read)

val <M : Any, V> Ref<M, V>.serializer: KSerializer<V>?
    get() = (this as? SerializedRef<M, V>)?.codec
