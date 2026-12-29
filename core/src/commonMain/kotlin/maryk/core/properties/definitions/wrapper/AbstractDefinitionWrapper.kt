package maryk.core.properties.definitions.wrapper

import kotlinx.atomicfu.AtomicRef
import kotlinx.atomicfu.atomic
import kotlinx.collections.immutable.PersistentList
import maryk.core.properties.definitions.BooleanDefinition
import maryk.core.properties.definitions.DateDefinition
import maryk.core.properties.definitions.DateTimeDefinition
import maryk.core.properties.definitions.EmbeddedObjectDefinition
import maryk.core.properties.definitions.EmbeddedValuesDefinition
import maryk.core.properties.definitions.EnumDefinition
import maryk.core.properties.definitions.FixedBytesDefinition
import maryk.core.properties.definitions.FlexBytesDefinition
import maryk.core.properties.definitions.GeoPointDefinition
import maryk.core.properties.definitions.HasDefaultValueDefinition
import maryk.core.properties.definitions.InternalMultiTypeDefinition
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.ListDefinition
import maryk.core.properties.definitions.MapDefinition
import maryk.core.properties.definitions.MultiTypeDefinition
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.definitions.ReferenceDefinition
import maryk.core.properties.definitions.SetDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.TimeDefinition
import maryk.core.properties.definitions.ValueObjectDefinition

/** A missing value needs neither a default lookup nor a conversion. */
internal object MissingIsNull : HasDefaultValueDefinition<Any> {
    override val default: Any? = null
}

private fun defaultProvider(definition: IsPropertyDefinition<*>, convertsNull: Boolean): HasDefaultValueDefinition<*>? {
    if (definition !is HasDefaultValueDefinition<*>) return if (convertsNull) null else MissingIsNull

    // Only final definitions with a stored val can promise that an absent default stays absent.
    // Other providers may compute defaults per read. Never cache the default value itself.
    return when (definition) {
        is BooleanDefinition,
        is DateDefinition,
        is DateTimeDefinition,
        is EmbeddedObjectDefinition<*, *, *, *>,
        is EmbeddedValuesDefinition<*>,
        is EnumDefinition<*>,
        is FixedBytesDefinition,
        is FlexBytesDefinition,
        is GeoPointDefinition,
        is InternalMultiTypeDefinition<*, *, *>,
        is ListDefinition<*, *>,
        is MapDefinition<*, *, *>,
        is MultiTypeDefinition<*, *>,
        is NumberDefinition<*>,
        is ReferenceDefinition<*>,
        is SetDefinition<*, *>,
        is StringDefinition,
        is TimeDefinition,
        is ValueObjectDefinition<*, *>,
        -> if (definition.default == null) MissingIsNull else definition
        else -> definition
    }
}

private val regEx = Regex("[a-z]+[a-zA-Z0-9]*")

abstract class AbstractDefinitionWrapper private constructor(
    index: UInt,
    name: String,
    // Bind only the provider. Mutable defaults must still be copied separately for each row.
    internal val defaultSource: HasDefaultValueDefinition<*>?
) : CacheableReferenceCreator {
    constructor(index: UInt, name: String) : this(index, name, defaultSource = null)

    internal constructor(index: UInt, name: String, definition: IsPropertyDefinition<*>) :
        this(index, name, defaultSource = defaultProvider(definition, convertsNull = true))

    internal constructor(index: UInt, name: String, definition: IsPropertyDefinition<*>, convertsNull: Boolean) :
        this(index, name, defaultSource = defaultProvider(definition, convertsNull))

    init {
        require(index > 0u) { "Index of property $name should be larger than 0 for ProtoBuf support" }
        require(index !in 19000u..19999u) { "Index of property $name cannot be within 19000 to 19999 for ProtoBuf support" }
        require(index <= 536870911u) { "Index of property $name cannot be larger than 536,870,911 for ProtoBuf support" }
        require(name.matches(regEx)) { "Property name has to start with a lower case letter and can only contain letters and numbers" }
    }

    /** Cache for all references, so they are not created over and over */
    override val refCache: AtomicRef<PersistentList<RefCacheEntry>?> =
        atomic(null)
}
