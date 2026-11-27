package maryk.core.properties.definitions

import maryk.core.values.copyValueWithOwnedContent

/**
 * Defines a definition which contains a default value
 */
interface HasDefaultValueDefinition<T : Any> {
    val default: T?
}

/** A record can edit its default independently of the model and other records. */
fun HasDefaultValueDefinition<*>.copyDefaultValue(): Any? = default?.let(::copyValueWithOwnedContent)
