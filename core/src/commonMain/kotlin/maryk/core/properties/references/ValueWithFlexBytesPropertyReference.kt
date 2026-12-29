package maryk.core.properties.references

import maryk.core.models.IsRootDataModel
import maryk.core.properties.definitions.IsStorageBytesEncodable
import maryk.core.properties.definitions.index.IndexKeyPartType
import maryk.core.properties.definitions.index.toReferenceStorageByteArray
import maryk.core.properties.definitions.wrapper.FlexBytesDefinitionWrapper
import maryk.core.properties.types.Bytes

/**
 * Reference to a value property containing values of type [T]. The property is defined by Property Definition Wrapper
 * [D] and referred by PropertyReference of type [P].
 */
open class ValueWithFlexBytesPropertyReference<
    T : Any,
    TO,
    out D : FlexBytesDefinitionWrapper<T, TO, *, *, *>,
    out P : AnyPropertyReference
> internal constructor(
    propertyDefinition: D,
    parentReference: P?
) :
    PropertyReferenceForValues<T, TO & Any, D, P>(propertyDefinition, parentReference),
    IsValuePropertyReference<T, TO & Any, D, P>,
    IsStorageBytesEncodable<T> by propertyDefinition {
    override val indexKeyPartType = IndexKeyPartType.Reference
    override val referenceStorageByteArray by lazy { Bytes(this.toReferenceStorageByteArray()) }
    override fun isCompatibleWithModel(dataModel: IsRootDataModel) =
        dataModel.compatibleWithReference(this)

    override fun toQualifierStorageByteArray() = this.toStorageByteArray()
}
