package maryk.core.models.migration

import maryk.core.models.IsRootDataModel
import maryk.core.properties.definitions.index.AnyOf
import maryk.core.properties.definitions.index.GeoHash
import maryk.core.properties.definitions.index.IndexKeyPartType
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.properties.definitions.index.LegacyNormalize
import maryk.core.properties.definitions.index.LegacyNormalizeV2
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.definitions.index.Normalize
import maryk.core.properties.definitions.index.ReferenceToMax
import maryk.core.properties.definitions.index.Reversed
import maryk.core.properties.definitions.index.Split
import maryk.core.properties.definitions.index.descriptorKeyPartType
import maryk.core.properties.references.SimpleTypedValueReference

/** Source definitions are decoded for migration, but must never be installed as active definitions. */
fun IsRootDataModel.requireCurrentIndexFormats() {
    Meta.keyDefinition.legacyFormat()?.let { format ->
        throw MigrationException("Model ${Meta.name} configures a legacy primary key ($format). Supply the current key definition and migrate changed record keys and references before opening.")
    }
    for (index in Meta.indexes.orEmpty()) {
        index.legacyFormat()?.let { format ->
            throw MigrationException("Model ${Meta.name} configures a legacy secondary index ($format). Supply a current index definition so the index can be rebuilt from retained records.")
        }
    }
}

private fun IsIndexable.legacyFormat(): String? {
    if (descriptorKeyPartType == IndexKeyPartType.Multiple) return "Multiple"
    return when (this) {
        is Split -> if (usesLegacyRows) "Split rowFormat=1" else reference.legacyFormat()
        is GeoHash -> if (usesInputCoordinates) "GeoHash coordinateFormat=1" else reference.legacyFormat()
        is Multiple -> references.firstNotNullOfOrNull { it.legacyFormat() }
        is SimpleTypedValueReference<*, *, *> -> "Ref for a typed branch".takeIf { descriptorKeyPartType == IndexKeyPartType.Reference }
        is LegacyNormalize -> "Normalize"
        is LegacyNormalizeV2 -> "NormalizeV2"
        is AnyOf -> references.firstNotNullOfOrNull { it.legacyFormat() }
        is Normalize -> reference.legacyFormat()
        is ReferenceToMax<*> -> reference.legacyFormat()
        is Reversed<*> -> reference.legacyFormat()
        else -> null
    }
}
