package maryk

import kotlin.reflect.KProperty1
import maryk.core.records.FieldLayout
import maryk.core.models.IsRootDataModel
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsTransportablePropertyDefinitionType
import maryk.core.properties.definitions.ReferenceDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.wrapper.EmbeddedValuesDefinitionWrapper
import maryk.core.properties.definitions.wrapper.FlexBytesDefinitionWrapper
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.definitions.wrapper.ReferenceDefinitionWrapper
import maryk.core.properties.definitions.wrapper.IsReferenceCreator
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.types.Key
import maryk.core.records.Field
import maryk.refs.Ref
import maryk.refs.Step

/** Bind a generated direct field for native queries. Validate the wire name and stable number. */
fun <M : Any> FieldLayout<M>.textProperty(property: Ref<M, out String?>) =
    storedText(property.path.single())

private fun FieldLayout<*>.storedText(step: Step): FlexBytesDefinitionWrapper<String, String, IsPropertyContext, StringDefinition, Any> {
    val field = field(step.index)
    require(field is Field.Text && field.name == step.name) { "Expected stored text at ${step.name}" }
    @Suppress("UNCHECKED_CAST")
    return this[field.index] as FlexBytesDefinitionWrapper<String, String, IsPropertyContext, StringDefinition, Any>
}

/** Preserve every native parent reference when indexing text through one or more embedded models. */
fun <M : Any> EmbeddedValuesDefinitionWrapper<FieldLayout<M>, IsPropertyContext>.text(
    field: Ref<M, out String?>
) = IsReferenceCreator { parent ->
    var model: FieldLayout<*> = definition.dataModel
    var ancestor: AnyPropertyReference = ref(parent)
    for (step in field.path.dropLast(1)) {
        val part = model.field(step.index)
        require(part is Field.Embedded<*, *> && part.name == step.name) { "Expected embedded ${step.name}" }
        val nested = requireNotNull(model[step.index])
        require(nested is EmbeddedValuesDefinitionWrapper<*, *> && nested.definition.dataModel === part.child)
        ancestor = nested.ref(ancestor)
        model = part.child
    }
    model.storedText(field.path.last()).ref(ancestor)
}

/** Select an embedded text property in a native Maryk reference or index. */
fun <M : Any> FieldLayout<M>.textProperty(
    property: KProperty1<M, String?>
): FlexBytesDefinitionWrapper<String, String, IsPropertyContext, StringDefinition, Any> {
    val field = field(property.name)
    require(field is Field.Text) { "Expected a stored text field named " + property.name }
    // FieldLayout registers every Field.Text with the native string delegate.
    @Suppress("UNCHECKED_CAST")
    return this[field.index]
        as FlexBytesDefinitionWrapper<String, String, IsPropertyContext, StringDefinition, Any>
}

/** Keep the nested model type when building a native index from a Kotlin property. */
fun <M : Any, C : Any> FieldLayout<M>.embeddedProperty(
    property: KProperty1<M, C?>
): EmbeddedValuesDefinitionWrapper<FieldLayout<C>, IsPropertyContext> {
    val field = field(property.name)
    require(field is Field.Embedded<*, *>) { "Expected a stored embedded field named " + property.name }
    @Suppress("UNCHECKED_CAST")
    return this[field.index] as EmbeddedValuesDefinitionWrapper<FieldLayout<C>, IsPropertyContext>
}

/** A two-segment text index. The second property must belong to the selected child. */
fun <M : Any, C : Any> FieldLayout<M>.textProperty(
    parent: KProperty1<M, C?>,
    property: KProperty1<C, String?>
) = embeddedProperty(parent).invoke { textProperty(property) }

/** Check the exact child layout when a Kotlin type occurs under several storage names. */
fun <M : Any, C : Any> FieldLayout<M>.embeddedField(
    property: KProperty1<M, C?>, child: FieldLayout<C>
): EmbeddedValuesDefinitionWrapper<FieldLayout<C>, IsPropertyContext> {
    // An explicit storageType can retain native options such as final on the embedded definition.
    val wrapper = this[property.name]
    require(wrapper is EmbeddedValuesDefinitionWrapper<*, *> && wrapper.definition.dataModel === child) {
        "Unexpected layout for " + property.name
    }
    @Suppress("UNCHECKED_CAST")
    return wrapper as EmbeddedValuesDefinitionWrapper<FieldLayout<C>, IsPropertyContext>
}

/** A string identifier stored as a native foreign key must point at this exact root. */
fun <M : Any, D : IsRootDataModel> FieldLayout<M>.referenceProperty(
    property: KProperty1<M, String?>, target: D
): ReferenceDefinitionWrapper<Key<D>, D, ReferenceDefinition<D>, Any> {
    val wrapper = requireNotNull(this[property.name])
    val definition = wrapper.definition
    require(definition is ReferenceDefinition<*> && definition.dataModel === target) {
        "Unexpected reference target for " + property.name
    }
    @Suppress("UNCHECKED_CAST")
    return wrapper as ReferenceDefinitionWrapper<Key<D>, D, ReferenceDefinition<D>, Any>
}

/** Select a scalar stored in its original native type. */
fun <M : Any, T : Any> FieldLayout<M>.scalarField(
    property: KProperty1<M, T?>, definition: IsTransportablePropertyDefinitionType<T>
): IsDefinitionWrapper<T, T, IsPropertyContext, Any> {
    val wrapper = requireNotNull(this[property.name])
    require(wrapper.definition == definition) { "Unexpected definition for " + property.name }
    @Suppress("UNCHECKED_CAST")
    return wrapper as IsDefinitionWrapper<T, T, IsPropertyContext, Any>
}

/** Infer the target from the property's key type. The registered root must match it. */
inline fun <M : Any, reified D : IsRootDataModel> FieldLayout<M>.referenceProperty(
    property: KProperty1<M, Key<D>?>
): ReferenceDefinitionWrapper<Key<D>, D, ReferenceDefinition<D>, Any> {
    val wrapper = requireNotNull(this[property.name])
    val definition = wrapper.definition
    require(definition is ReferenceDefinition<*> && definition.dataModel is D) {
        "Unexpected reference target for " + property.name
    }
    @Suppress("UNCHECKED_CAST")
    return wrapper as ReferenceDefinitionWrapper<Key<D>, D, ReferenceDefinition<D>, Any>
}
