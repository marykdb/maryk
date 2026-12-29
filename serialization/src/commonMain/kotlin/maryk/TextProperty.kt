package maryk

import kotlin.reflect.KProperty1
import maryk.core.models.IsRootDataModel
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsTransportablePropertyDefinitionType
import maryk.core.properties.definitions.wrapper.EmbeddedValuesDefinitionWrapper
import maryk.refs.Ref

/** Verify the exact child instance, including mappings with custom bindings. */
fun <M : Any, C : Any> DataModel<M>.embeddedField(
    property: KProperty1<M, C?>, child: Mapping<C>
) = embeddedField(property, child.model)

// Retain the former file facade for compiled callers. Source calls resolve to Core's extensions.
internal fun <M : Any> textProperty(model: DataModel<M>, field: Ref<M, out String?>) = model.textProperty(field)
internal fun <M : Any> textProperty(model: DataModel<M>, property: KProperty1<M, String?>) = model.textProperty(property)
internal fun <M : Any, C : Any> textProperty(
    model: DataModel<M>, parent: KProperty1<M, C?>, property: KProperty1<C, String?>
) = model.textProperty(parent, property)
internal fun <M : Any> text(
    wrapper: EmbeddedValuesDefinitionWrapper<DataModel<M>, IsPropertyContext>, field: Ref<M, out String?>
) = wrapper.text(field)
internal fun <M : Any, C : Any> embeddedProperty(model: DataModel<M>, property: KProperty1<M, C?>) =
    model.embeddedProperty(property)
internal fun <M : Any, D : IsRootDataModel> referenceProperty(
    model: DataModel<M>, property: KProperty1<M, String?>, target: D
) = model.referenceProperty(property, target)
internal fun <M : Any, T : Any> scalarField(
    model: DataModel<M>, property: KProperty1<M, T?>, definition: IsTransportablePropertyDefinitionType<T>
) = model.scalarField(property, definition)
