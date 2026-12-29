package maryk.refs.dsl

import kotlin.reflect.KProperty
import maryk.core.models.IsValuesDataModel
import maryk.core.properties.definitions.wrapper.DefinitionWrapperDelegateLoader
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.definitions.wrapper.IsReferenceCreator
import maryk.core.properties.references.IsPropertyReference
import maryk.refs.asRef
import maryk.refs.requiredRef

/** Delay the native definition until requiredness is known. Only one wrapper is registered. */
class FieldDeclaration<T : Any, R : IsPropertyReference<*, *, *>, W> internal constructor(
    private val create: (Boolean) -> DefinitionWrapperDelegateLoader<W>
) where W : IsDefinitionWrapper<T, T, *, Any>, W : IsReferenceCreator<R> {
    operator fun <D : IsValuesDataModel> provideDelegate(owner: D, key: KProperty<*>) =
        create(true).requiredRef().provideDelegate(owner, key)

    fun optional() = requiredIf(false)

    /** Keep reads nullable when a runtime flag determines the storage constraint. */
    fun requiredIf(required: Boolean) = create(required).asRef()
}
