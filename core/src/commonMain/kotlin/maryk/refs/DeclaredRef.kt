@file:OptIn(GeneratedRefApi::class)

package maryk.refs

import kotlin.reflect.KProperty
import maryk.core.models.IsValuesDataModel
import maryk.core.properties.definitions.wrapper.DefinitionWrapperDelegateLoader
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.definitions.wrapper.IsReferenceCreator
import maryk.core.properties.references.IsPropertyReference
import maryk.core.values.Values as Row

/** One stable query field, backed by the very wrapper registered with the native model. */
class DeclaredRef<D : IsValuesDataModel, T : Any, V : T?, R : IsPropertyReference<*, *, *>, W>
internal constructor(owner: D, val property: W, read: (Row<D>) -> V) :
    NativeRef<D, V>(owner, property.definition, listOf(Step(property.index, property.name)), read),
    IsReferenceCreator<R> by property
    where W : IsDefinitionWrapper<T, T, *, Any>, W : IsReferenceCreator<R> {
    fun ref(): R = ref(null)
    val index get() = property.index
    val required get() = property.required
    val name get() = property.name
    infix fun with(value: V) = property.with(value)
    operator fun getValue(thisRef: D, key: KProperty<*>) = this
}

class RefDelegate<T : Any, V : T?, R : IsPropertyReference<*, *, *>, W> internal constructor(
    private val loader: DefinitionWrapperDelegateLoader<W>,
    private val required: Boolean,
    private val result: (T?) -> V
) where W : IsDefinitionWrapper<T, T, *, Any>, W : IsReferenceCreator<R> {
    /** Allow an explicit required read only if the underlying definition is required. */
    fun required() = loader.requiredRef()

    operator fun <D : IsValuesDataModel> provideDelegate(owner: D, key: KProperty<*>): DeclaredRef<D, T, V, R, W> {
        val property = loader.provideDelegate(owner, key)
        require(owner[property.index] === property) { "Foreign property ${property.name}" }
        require(!required || property.required) { "Optional field ${property.name}" }
        val wrapper: IsDefinitionWrapper<T, T, *, Any> = property
        return DeclaredRef(owner, property) { row ->
            require(row.dataModel === owner) { "Foreign row for ${property.name}" }
            result(row[wrapper.ref()])
        }
    }
}

/** Safe for nullable fields and partial rows. */
fun <T : Any, R : IsPropertyReference<*, *, *>, W> DefinitionWrapperDelegateLoader<W>.asRef(): RefDelegate<T, T?, R, W>
    where W : IsDefinitionWrapper<T, T, *, Any>, W : IsReferenceCreator<R> =
    RefDelegate(this, false) { it }

/** Assert the native required flag once at registration and reject missing values on read. */
fun <T : Any, R : IsPropertyReference<*, *, *>, W> DefinitionWrapperDelegateLoader<W>.requiredRef(): RefDelegate<T, T, R, W>
    where W : IsDefinitionWrapper<T, T, *, Any>, W : IsReferenceCreator<R> =
    RefDelegate(this, true) { checkNotNull(it) { "Missing required value" } }
