package maryk.datastore.shared

import maryk.core.properties.definitions.DecimalDefinition
import maryk.core.properties.definitions.GeoPointDefinition
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.IsStorageBytesEncodable
import maryk.core.properties.definitions.IsTimeDefinition
import maryk.core.properties.types.Decimal

/** Compare persisted scalars, including quantized values and raw NaN payloads. */
fun <T : Any> areSameStoredScalarValues(definition: IsPropertyDefinition<T>, left: T?, right: T?): Boolean {
    if (left == null || right == null) return left == right
    if (definition is DecimalDefinition && left is Decimal && right is Decimal) {
        return left.compareTo(right) == 0
    }
    // Time and geographic coordinates can encode identically at their stored precision.
    if (left != right && definition !is IsTimeDefinition<*> && definition !is GeoPointDefinition) return false

    @Suppress("UNCHECKED_CAST")
    val storageDefinition = definition as? IsStorageBytesEncodable<T> ?: return true
    return storageDefinition.toStorageBytes(left).contentEquals(storageDefinition.toStorageBytes(right))
}
