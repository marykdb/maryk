package maryk.core.query

import maryk.core.properties.definitions.wrapper.ConstructorArgument
import maryk.core.properties.definitions.wrapper.ListDefinitionWrapper
import maryk.core.properties.types.TypedValue
import maryk.core.query.requests.RequestType

/** Decode the tagged members of an atomic operation or a transaction in wire order. */
internal inline fun <D : Any, reified T : Any> ListDefinitionWrapper<TypedValue<RequestType, Any>, *, *, D>.members() =
    ConstructorArgument(this) {
        invoke<List<TypedValue<RequestType, Any>>>(this@members.index).map { it.value as T }
    }
