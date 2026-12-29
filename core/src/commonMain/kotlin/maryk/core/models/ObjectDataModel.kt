@file:OptIn(ExperimentalTypeInference::class)

package maryk.core.models

import kotlin.experimental.ExperimentalTypeInference
import kotlin.jvm.JvmName
import kotlin.reflect.KClass
import kotlin.reflect.KProperty1
import maryk.core.models.definitions.DataModelDefinition
import maryk.core.models.definitions.ObjectDataModelDefinition
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.wrapper.AnyTypedDefinitionWrapper
import maryk.core.properties.definitions.wrapper.IsReferenceCreator
import maryk.core.properties.references.AnyOutPropertyReference
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.references.dsl.ref as selectReference
import maryk.core.values.ObjectValues
import maryk.core.values.Values

/**
 * Object Data Model for defining custom Data Models which can serialize
 * to and from Kotlin objects of type [DO].
 */
abstract class ObjectDataModel<DO: Any, DM: IsObjectDataModel<DO>> private constructor(
    objClass: KClass<DO>?,
    private val constructor: MappedConstructor<DO>?,
    val objectLayout: MappedLayout<DO>?,
): TypedObjectDataModel<DO, DM, IsPropertyContext, IsPropertyContext>(),
    IsStorableDataModel<DO>, DtoModel<DO, ObjectValues<DO, DM>> {
    constructor(objClass: KClass<DO>, constructor: MappedConstructor<DO>?) : this(objClass, constructor, null)

    /** Use one numbered layout for the object serializer and datastore. */
    constructor(layout: MappedLayout<DO>) : this(null, null, layout)

    /** Existing object models keep their own invoke(ObjectValues) implementation. */
    constructor(objClass: KClass<DO>) : this(objClass, null)

    constructor(constructor: TypedConstructor<DO>) : this(constructor.type, constructor)

    // A legacy object getter defaults to required, even for nullable Kotlin properties.
    @PublishedApi
    internal fun requiredForGetter(nullable: Boolean) = constructor == null || !nullable

    /** Encode a datastore row using this object's native property definitions. */
    fun toValues(value: DO): Values<ObjectStorage<DO, DM>> = storedModel.encode(value)

    /** Decode only rows belonging to this declaration. */
    fun fromValues(values: Values<ObjectStorage<DO, DM>>): DO = storedModel.decode(values)

    @PublishedApi
    internal val storedModel by lazy {
        require(constructor != null || objectLayout != null) {
            "A hand-written object decoder needs an explicit storage mapping for ${Meta.name}"
        }
        ObjectStorage(this, constructor, storageDefinition ?: DataModelDefinition(Meta.name))
    }

    private val properties by lazy {
        val result = DtoBindings<DO, ObjectValues<DO, DM>>(
            this, constructor, writeRow = ::writeObject, validateObject = { validate(it) }
        )
        for (field in this) {
            val getter = field.getter
            if (getter is KProperty1<DO, *>) {
                result.register(field, getter) { row ->
                    row.process<Any?>(field, row.original(field.index), true) { true }
                }
            }
        }
        if (constructor != null) result.verify()
        result
    }

    override fun <V> field(getter: KProperty1<DO, V>) = objectLayout?.field(getter) ?: properties.field(getter)

    @Suppress("UNCHECKED_CAST")
    private fun writeObject(value: DO) = (this as DM).asValues(value)

    override fun encode(value: DO): ObjectValues<DO, DM> {
        if (objectLayout != null) return writeObject(value)
        if (constructor != null) return properties.encode(value)
        validate(value)
        return writeObject(value)
    }

    override fun decode(values: ObjectValues<DO, DM>): DO {
        require(values.dataModel === this) { "Foreign object values for ${Meta.name}" }
        return if (objectLayout != null) invoke(values) else invoke(values).also { validate(it) }
    }

    override fun invoke(values: ObjectValues<DO, DM>): DO {
        if (objectLayout == null) return properties.construct(values)
        require(values.dataModel === this) { "Foreign object values for ${Meta.name}" }
        return fromValues(Values(storedModel, values.values, values.context))
    }

    /** Select a typed property or embedded path without an extension import. */
    @OverloadResolutionByLambdaReturnType
    @Suppress("UNCHECKED_CAST")
    fun <R : IsPropertyReference<*, *, *>> ref(
        selector: DM.() -> IsReferenceCreator<R>
    ): R = (this as DM).selectReference(selector)

    /** Select a typed property below [parent] without an extension import. */
    @OverloadResolutionByLambdaReturnType
    @Suppress("UNCHECKED_CAST")
    fun <R : IsPropertyReference<*, *, *>> ref(
        parent: AnyOutPropertyReference?,
        selector: DM.() -> IsReferenceCreator<R>
    ): R = (this as DM).selectReference(parent, selector)

    /** Resolve a nested selection below [parent] without an extension import. */
    @JvmName("refFromReferenceGetterWithParent")
    @Suppress("UNCHECKED_CAST")
    fun <T : Any, D : IsPropertyDefinition<T>, R : IsPropertyReference<T, D, *>> ref(
        parent: AnyOutPropertyReference?,
        selector: DM.() -> (AnyOutPropertyReference?) -> R
    ): R = (this as DM).selectReference(parent, selector)

    /** Resolve a nested selection or a legacy callable-reference selector. */
    @JvmName("refFromReferenceGetter")
    @Suppress("UNCHECKED_CAST")
    fun <T : Any, D : IsPropertyDefinition<T>, R : IsPropertyReference<T, D, *>> ref(
        selector: DM.() -> (AnyOutPropertyReference?) -> R
    ): R = (this as DM).selectReference(selector)

    private val storageDefinition = objectLayout?.definition(requireNotNull(this::class.simpleName))
    override val Meta = ObjectDataModelDefinition(storageDefinition?.name ?: requireNotNull(objClass?.simpleName))

    // Layouts are complete only after Kotlin has installed all delegated properties.
    private val registered = objectLayout?.let {
        lazy { appendPropertyBatch(storedModel) }
    }
    override fun iterator() = registered?.value.let { super.iterator() }
    override val size get() = registered?.value.let { super.size }
    override val allWithDefaults get() = registered?.value.let { super.allWithDefaults }
    override fun isEmpty() = registered?.value.let { super.isEmpty() }
    override fun contains(element: AnyTypedDefinitionWrapper<DO>) = registered?.value.let { super.contains(element) }
    override fun containsAll(elements: Collection<AnyTypedDefinitionWrapper<DO>>) =
        registered?.value.let { super.containsAll(elements) }
    override fun get(name: String) = registered?.value.let { super.get(name) }
    override fun get(index: UInt) = registered?.value.let { super.get(index) }
}
