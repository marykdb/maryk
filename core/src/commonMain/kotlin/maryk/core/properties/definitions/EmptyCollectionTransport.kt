package maryk.core.properties.definitions

import maryk.core.properties.IsPropertyContext
import maryk.core.models.migration.transportWireType
import maryk.core.models.migration.writesReleasedTransportForFingerprint
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.protobuf.WireType.BIT_32
import maryk.core.protobuf.WireType.BIT_64
import maryk.core.protobuf.WireType.VAR_INT
import maryk.core.query.writesMigrationSchemaIdentity

internal const val EMPTY_COLLECTION_TAG_OFFSET = 32768u
internal const val EMPTY_MULTI_TYPE_COLLECTION_TAG_OFFSET = 65536u

internal data class ResolvedCollection(
    val definition: IsSerializablePropertyDefinition<*, *>,
    val context: IsPropertyContext?,
    val injectedOnWrite: Boolean = false,
)

internal fun IsSerializablePropertyDefinition<*, *>.resolveTransportCollection(context: IsPropertyContext?): ResolvedCollection? = when (this) {
    is IsCollectionDefinition<*, *, *, *>, is IsMapDefinition<*, *, *> -> ResolvedCollection(this, context)
    is IsDefinitionWrapper<*, *, *, *> -> definition.resolveTransportCollection(context)
    is IsContextualEncodable<*, *> -> resolveContextualTransportCollection(context)
    else -> null
}

internal fun IsSerializablePropertyDefinition<*, *>.isTransportCollection(context: IsPropertyContext?): Boolean = when (this) {
    is IsCollectionDefinition<*, *, *, *>, is IsMapDefinition<*, *, *> -> true
    is IsDefinitionWrapper<*, *, *, *> -> definition.isTransportCollection(context)
    is IsContextualEncodable<*, *> -> resolveContextualTransportCollection(context) != null
    else -> false
}

internal fun IsSerializablePropertyDefinition<*, *>.needsEmptyCollectionMarker(value: Any, context: IsPropertyContext?): Boolean {
    if ((value !is Collection<*> || value.isNotEmpty()) && (value !is Map<*, *> || value.isNotEmpty())) return false
    val resolved = resolveTransportCollection(context) ?: return false
    // Let the injector decide what to write; the supplied placeholder may be empty.
    if (resolved.injectedOnWrite) return false
    // Generated Protobuf clients discard an empty packed occurrence when they re-encode.
    // Use the ordinary presence field for every data collection in the current codec.
    // Persisted migration identities retain the original schema bytes.
    if (!resolved.context.writesReleasedTransportForFingerprint() &&
        !resolved.context.writesMigrationSchemaIdentity()
    ) return true
    return when (val definition = resolved.definition) {
        is IsMapDefinition<*, *, *> -> true
        is IsCollectionDefinition<*, *, *, *> -> when ((definition.valueDefinition as? IsValueDefinition<*, *>)?.transportWireType(resolved.context)) {
            VAR_INT, BIT_32, BIT_64 -> false
            else -> true
        }
        else -> false
    }
}

@Suppress("UNCHECKED_CAST")
internal fun IsSerializablePropertyDefinition<*, *>.emptyTransportCollection(context: IsPropertyContext?): Any? {
    val resolved = resolveTransportCollection(context) ?: return null
    return when (val definition = resolved.definition) {
        is IsCollectionDefinition<*, *, *, *> ->
            (definition as IsCollectionDefinition<Any, Collection<Any>, IsPropertyContext, IsSubDefinition<Any, IsPropertyContext>>)
                .newMutableCollection(resolved.context)
        is IsMapDefinition<*, *, *> -> mutableMapOf<Any, Any>()
        else -> null
    }
}
