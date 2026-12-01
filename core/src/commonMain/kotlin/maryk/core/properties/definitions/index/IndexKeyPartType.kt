package maryk.core.properties.definitions.index

import maryk.core.exceptions.ContextNotFoundException
import maryk.core.models.BaseDataModel
import maryk.core.properties.definitions.EmbeddedObjectDefinition
import maryk.core.properties.definitions.IsValueDefinition
import maryk.core.properties.definitions.contextual.ContextualPropertyReferenceDefinition
import maryk.core.properties.definitions.contextual.ContextValueTransformDefinition
import maryk.core.properties.enum.IndexedEnumDefinition
import maryk.core.properties.enum.IndexedEnumImpl
import maryk.core.properties.enum.IsCoreEnum
import maryk.core.properties.enum.TypeEnum
import maryk.core.properties.references.IsIndexablePropertyReference
import maryk.core.properties.references.SimpleTypedValueReference
import maryk.core.query.DefinitionsConversionContext
import maryk.json.ArrayType
import maryk.json.MapType
import maryk.json.TokenType
import maryk.json.ValueType
import maryk.json.ValueType.IsNullValueType
import maryk.core.properties.definitions.index.AnyOf as AnyOfInstance
import maryk.core.properties.definitions.index.Multiple as MultipleInstance
import maryk.core.properties.definitions.index.Normalize as NormalizeInstance
import maryk.core.properties.definitions.index.Split as SplitInstance
import maryk.core.properties.definitions.index.Reversed as ReversedInstance
import maryk.core.properties.definitions.index.ReferenceToMax as ReferenceToMaxInstance
import maryk.core.properties.definitions.index.GeoHash as GeoHashInstance

/** Indexed type of property definitions */
sealed class IndexKeyPartType<out T: IsIndexable>(
    index: UInt
) : IndexedEnumImpl<IndexKeyPartType<*>>(index), TokenType, IsCoreEnum, TypeEnum<T> {
    object UUIDv4 : IndexKeyPartType<UUIDv4Key>(1u), IsNullValueType
    object Reference : ValueType<String>, IndexKeyPartType<IsIndexablePropertyReference<*>>(2u) {
        override val name = "Ref"
    }
    object Reversed : IndexKeyPartType<ReversedInstance<*>>(3u), ValueType<String>
    object Multiple : IndexKeyPartType<MultipleInstance>(4u), ArrayType
    object ReferenceToMax : IndexKeyPartType<ReferenceToMaxInstance<*>>(5u), ValueType<String> {
        override val name = "RefToMax"
    }
    object UUIDv7 : IndexKeyPartType<UUIDv7Key>(6u), IsNullValueType
    object Normalize : IndexKeyPartType<NormalizeInstance>(7u), ValueType<String>
    object Split : IndexKeyPartType<SplitInstance>(8u), ValueType<String>
    object AnyOf : IndexKeyPartType<AnyOfInstance>(9u), MapType
    object GeoHash : IndexKeyPartType<GeoHashInstance>(10u), ValueType<String>
    object NormalizeV2 : IndexKeyPartType<NormalizeInstance>(11u), ValueType<String>
    object MultipleV2 : IndexKeyPartType<MultipleInstance>(12u), ArrayType
    object TypedBranch : IndexKeyPartType<SimpleTypedValueReference<*, *, *>>(13u), ValueType<String>
    object NormalizeV3 : IndexKeyPartType<NormalizeInstance>(14u), ValueType<String>

    companion object : IndexedEnumDefinition<IndexKeyPartType<*>>(
        IndexKeyPartType::class, {
            listOf(UUIDv4, Reference, Reversed, Multiple, ReferenceToMax, UUIDv7, Normalize, Split, AnyOf, GeoHash, NormalizeV2, MultipleV2, TypedBranch, NormalizeV3)
        }
    )
}

/** Versioned wire and storage descriptors are independent of the public index kind. */
internal val IsIndexable.descriptorKeyPartType: IndexKeyPartType<IsIndexable>
    get() = when (this) {
        is MultipleInstance -> versionedDescriptorType
        is NormalizeInstance -> versionedDescriptorType
        is SimpleTypedValueReference<*, *, *> -> versionedDescriptorType
        else -> indexKeyPartType
    }

private val indexPropertyReferenceDefinition = ContextualPropertyReferenceDefinition<DefinitionsConversionContext>(
    contextualResolver = { it?.propertyDefinitions as? BaseDataModel<*> ?: throw ContextNotFoundException() },
)

internal val mapOfSimpleIndexKeyPartDefinitions: Map<IndexKeyPartType<IsIndexable>, IsValueDefinition<*, DefinitionsConversionContext>> =
    mapOf(
        IndexKeyPartType.UUIDv4 to EmbeddedObjectDefinition(dataModel = { UUIDv4Key.Model }),
        IndexKeyPartType.Reference to ContextValueTransformDefinition(indexPropertyReferenceDefinition) { _, reference ->
            if (reference is SimpleTypedValueReference<*, *, *>) reference.withLegacyIndexDescriptor() else reference
        },
        IndexKeyPartType.TypedBranch to indexPropertyReferenceDefinition,
        IndexKeyPartType.Reversed to EmbeddedObjectDefinition(dataModel = { ReversedInstance.Model }),
        IndexKeyPartType.ReferenceToMax to EmbeddedObjectDefinition(dataModel = { ReferenceToMaxInstance.Model }),
        IndexKeyPartType.UUIDv7 to EmbeddedObjectDefinition(dataModel = { UUIDv7Key.Model }),
        IndexKeyPartType.Normalize to EmbeddedObjectDefinition(dataModel = { LegacyNormalize.Model }),
        IndexKeyPartType.NormalizeV2 to EmbeddedObjectDefinition(dataModel = { LegacyNormalizeV2.Model }),
        IndexKeyPartType.NormalizeV3 to EmbeddedObjectDefinition(dataModel = { NormalizeInstance.Model }),
        IndexKeyPartType.Split to EmbeddedObjectDefinition(dataModel = { SplitInstance.Model }),
        IndexKeyPartType.GeoHash to EmbeddedObjectDefinition(dataModel = { GeoHashInstance.Model }),
    )

internal val mapOfIndexKeyPartDefinitions: Map<IndexKeyPartType<*>, IsValueDefinition<*, DefinitionsConversionContext>> =
    mapOfSimpleIndexKeyPartDefinitions.plus(
        mapOf(
            IndexKeyPartType.Multiple to EmbeddedObjectDefinition(dataModel = { MultipleInstance.LegacyModel }),
            IndexKeyPartType.MultipleV2 to EmbeddedObjectDefinition(dataModel = { MultipleInstance.Model }),
            IndexKeyPartType.AnyOf to EmbeddedObjectDefinition(dataModel = { AnyOfInstance.Model })
        )
    )

internal val mapOfStringIndexKeyPartDefinitions: Map<IndexKeyPartType<*>, IsValueDefinition<*, DefinitionsConversionContext>> =
    mapOf(
        IndexKeyPartType.Reference to mapOfSimpleIndexKeyPartDefinitions.getValue(IndexKeyPartType.Reference),
        IndexKeyPartType.TypedBranch to indexPropertyReferenceDefinition,
        IndexKeyPartType.Normalize to EmbeddedObjectDefinition(dataModel = { LegacyNormalize.Model }),
        IndexKeyPartType.NormalizeV2 to EmbeddedObjectDefinition(dataModel = { LegacyNormalizeV2.Model }),
        IndexKeyPartType.NormalizeV3 to EmbeddedObjectDefinition(dataModel = { NormalizeInstance.Model }),
        IndexKeyPartType.Split to EmbeddedObjectDefinition(dataModel = { SplitInstance.Model }),
    )
