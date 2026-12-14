package io.maryk.app.ui.browser.editor

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import maryk.core.models.IsRootDataModel
import maryk.core.models.IsValuesDataModel
import maryk.core.processors.datastore.ValueWriter
import maryk.core.processors.datastore.writeIncMapAdditionsToStorage
import maryk.core.properties.definitions.IsCollectionDefinition
import maryk.core.properties.definitions.IsEmbeddedValuesDefinition
import maryk.core.properties.definitions.IsMapDefinition
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.IsSimpleValueDefinition
import maryk.core.properties.definitions.IsSubDefinition
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.IncMapReference
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.references.IsPropertyReferenceForValues
import maryk.core.query.changes.Change
import maryk.core.query.changes.IncMapChange
import maryk.core.query.changes.IsChange
import maryk.core.query.changes.change
import maryk.core.query.pairs.IsReferenceValueOrNullPair
import maryk.core.values.Values
import maryk.datastore.shared.rethrowIfFatal
import maryk.datastore.shared.runCatchingNonFatal

internal interface FieldErrorController {
    operator fun invoke(path: String, message: String?)
    fun discard(path: String)
    fun hasDraftError(path: String): Boolean
    fun setAssignmentError(path: String, message: String?)
}

internal class RecordEditState(
    val dataModel: IsRootDataModel,
    initialValues: Values<IsRootDataModel>,
    val allowFinalEdit: Boolean,
) : FieldErrorController {
    val originalValues: Values<IsRootDataModel> = initialValues
    private var draftBaseline by mutableStateOf(initialValues)
    var currentValues by mutableStateOf(initialValues)
    private val errors = mutableStateMapOf<String, String>()
    private val assignmentErrors = mutableStateMapOf<String, String>()
    private val pendingIncMapAdds = mutableStateMapOf<String, MutableList<Any>>()
    private val pendingIncMapRefs = mutableStateMapOf<String, IncMapReference<Comparable<Any>, Any, *>>()
    var pendingIncMapFocusPath by mutableStateOf<String?>(null)
    private var showValidationErrors by mutableStateOf(false)

    val hasErrors: Boolean
        get() = errors.isNotEmpty() || assignmentErrors.isNotEmpty()

    /** Group nested problems under the fields the user can navigate to, in form order. */
    val invalidFields: List<String>
        get() = if (!hasErrors) emptyList() else buildList {
            dataModel.forEach { field ->
                if (errors.keys.any { it.isAtOrUnder(field.name) } ||
                    assignmentErrors.keys.any { it.isAtOrUnder(field.name) }
                ) add(field.name)
            }
        }

    val hasChanges: Boolean
        get() = currentValues != originalValues || pendingIncMapAdds.isNotEmpty()

    val hasUnsubmittedChanges: Boolean
        get() = currentValues != draftBaseline || pendingIncMapAdds.isNotEmpty() ||
            assignmentErrors.isNotEmpty() || errors.any { (path, message) -> isDraftError(path, message) }

    fun initializeRequiredValue(ref: AnyPropertyReference, value: Any) {
        val index = propertyIndex(ref)
        draftBaseline = copyWithValue(draftBaseline, index, value)
        updateValue(ref, value)
    }

    fun errorFor(path: String): String? = errors[path] ?: assignmentErrors[path]

    override fun invoke(path: String, message: String?) = setError(path, message)

    fun setError(path: String, message: String?) {
        if (message == null) {
            errors.remove(path)
        } else if (showValidationErrors || isDraftError(path, message)) {
            errors[path] = message
        }
    }

    private fun isDraftError(path: String, message: String): Boolean {
        return when (message) {
            "Invalid format.",
            "Invalid key.",
            "Unsupported value.",
            "Item already exists.",
            "Key already exists.",
            "No available key values for this map.",
            "No available unique values for this set." -> true
            "Required." -> path.contains('[') || path.contains(".^")
            else -> path.endsWith("].key")
        }
    }

    override fun setAssignmentError(path: String, message: String?) {
        if (message == null) assignmentErrors.remove(path) else assignmentErrors[path] = message
    }

    override fun hasDraftError(path: String): Boolean =
        errors.any { (child, message) -> child.isAtOrUnder(path) && isDraftError(child, message) } ||
            assignmentErrors.keys.any { it.isAtOrUnder(path) }

    override fun discard(path: String) {
        errors.keys.filter { it.isAtOrUnder(path) }.forEach { errors.remove(it) }
        assignmentErrors.keys.filter { it.isAtOrUnder(path) }.forEach { assignmentErrors.remove(it) }
        pendingIncMapAdds.keys.filter { it.isAtOrUnder(path) }.forEach { pendingPath ->
            pendingIncMapAdds.remove(pendingPath)
            pendingIncMapRefs.remove(pendingPath)
            if (pendingIncMapFocusPath == pendingPath) pendingIncMapFocusPath = null
        }
    }

    fun updateValue(
        ref: AnyPropertyReference,
        value: Any?,
    ) {
        val path = ref.completeName
        if (value == null) {
            discard(path)
        } else {
            errors.remove(path)
            clearSchemaErrors(path)
        }
        val index = propertyIndex(ref)
        currentValues = copyWithValue(currentValues, index, value)
    }

    fun pendingIncMapValues(path: String): List<Any> {
        return pendingIncMapAdds[path] ?: emptyList()
    }

    fun addIncMapValue(path: String, ref: IncMapReference<Comparable<Any>, Any, *>, value: Any) {
        clearSchemaErrors(path)
        val list = pendingIncMapAdds.getOrPut(path) { mutableStateListOf() }
        list.add(0, value)
        pendingIncMapRefs[path] = ref
        pendingIncMapFocusPath = path
    }

    fun removeIncMapValue(path: String, index: Int) {
        clearSchemaErrors(path)
        discard("$path.^$index")
        val list = pendingIncMapAdds[path] ?: return
        if (index in list.indices) {
            list.removeAt(index)
        }
        if (list.isEmpty()) {
            pendingIncMapAdds.remove(path)
            pendingIncMapRefs.remove(path)
            if (pendingIncMapFocusPath == path) {
                pendingIncMapFocusPath = null
            }
        }
    }

    fun updateIncMapValue(path: String, index: Int, value: Any) {
        clearSchemaErrors("$path.^$index")
        val list = pendingIncMapAdds[path] ?: return
        if (index in list.indices) {
            list[index] = value
        }
    }

    private fun clearSchemaErrors(path: String) = errors.entries
        .filter { (child, message) -> child.isAtOrUnder(path) && !isDraftError(child, message) }
        .forEach { errors.remove(it.key) }

    private fun String.isAtOrUnder(path: String): Boolean =
        path.isEmpty() || this == path || startsWith("$path.") || startsWith("$path[")

    fun consumeIncMapFocus(path: String) {
        if (pendingIncMapFocusPath == path) {
            pendingIncMapFocusPath = null
        }
    }

    fun validateAll(): Boolean {
        clearSchemaErrors("")
        showValidationErrors = true
        val values = valuesForSave() ?: return false
        dataModel.forEach { wrapper ->
            val ref = wrapper.ref(null)
            val value = resolvePropertyValue(ref, values)
            validateField(wrapper.name, wrapper.definition, ref, value)
        }
        validatePendingIncMapAdds()
        return !hasErrors
    }

    @Suppress("UNCHECKED_CAST")
    private fun validatePendingIncMapAdds() {
        pendingIncMapAdds.forEach { (path, values) ->
            val ref = pendingIncMapRefs[path] ?: return@forEach
            val valueDefinition = ref.propertyDefinition.definition.valueDefinition
            values.forEachIndexed { index, value ->
                validateItem("$path.^$index.value", valueDefinition, value)
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun validateField(
        path: String,
        definition: IsPropertyDefinition<*>,
        ref: AnyPropertyReference,
        value: Any?,
    ) {
        val error = try {
            (definition as IsPropertyDefinition<Any>).validateWithRef(null, value) {
                ref as? IsPropertyReference<Any, IsPropertyDefinition<Any>, *>
            }
            null
        } catch (e: Throwable) {
            e.rethrowIfFatal()
            formatValidationMessage(e)
        }
        if (error != null) {
            if (path !in errors) errors[path] = error
        }
        when (definition) {
            is IsEmbeddedValuesDefinition<*, *> -> {
                val embedded = value as? Values<IsValuesDataModel> ?: return
                definition.dataModel.forEach { child ->
                    val childRef = child.ref(null)
                    val childPath = "$path.${child.name}"
                    validateField(childPath, child.definition, childRef, resolvePropertyValue(childRef, embedded))
                }
            }
            is IsCollectionDefinition<*, *, *, *> -> {
                val items = value as? Collection<Any> ?: return
                items.forEachIndexed { index, item ->
                    val itemPath = "$path[$index]"
                    validateItem(itemPath, definition.valueDefinition, item)
                }
            }
            is IsMapDefinition<*, *, *> -> {
                val map = value as? Map<Any, Any> ?: return
                map.entries.forEach { (key, itemValue) ->
                    val keyText = (definition.keyDefinition as? IsSimpleValueDefinition<Any, *>)?.asString(key)
                        ?: key.toString()
                    val keyPath = "$path[$keyText]"
                    validateItem("$keyPath.key", definition.keyDefinition, key)
                    validateItem("$keyPath.value", definition.valueDefinition, itemValue)
                }
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun validateItem(path: String, definition: IsSubDefinition<*, *>, value: Any?) {
        val propertyDefinition = definition as? IsPropertyDefinition<*> ?: return
        val error = try {
            (propertyDefinition as IsPropertyDefinition<Any>).validateWithRef(null, value) { null }
            null
        } catch (e: Throwable) {
            e.rethrowIfFatal()
            formatValidationMessage(e)
        }
        if (error != null) {
            if (path !in errors) errors[path] = error
        }
    }

    private fun propertyIndex(ref: AnyPropertyReference): UInt {
        @Suppress("UNCHECKED_CAST")
        return (ref as IsPropertyReferenceForValues<Any, Any, *, *>).index
    }

    fun serializableValues(): Values<IsRootDataModel> {
        return sanitizeValuesForWrite(checkNotNull(valuesForSave()))
    }

    private fun valuesForSave(): Values<IsRootDataModel>? {
        if (!allowFinalEdit) return currentValues
        val ignoreWrite: ValueWriter<IsPropertyDefinition<*>> = { _, _, _, _ -> }
        var result = currentValues
        for ((path, additions) in pendingIncMapAdds) {
            val ref = pendingIncMapRefs.getValue(path)
            val definition = ref.propertyDefinition.definition
            val existing = result[ref].orEmpty()
            val keyDefinition = definition.keyDefinition
            val cursor = ByteArray(keyDefinition.byteSize) { -1 }
            existing.keys.maxOrNull()?.let { key ->
                var index = 0
                keyDefinition.writeStorageBytes(key) { cursor[index++] = it }
            }
            val ordered = additions.asReversed()
            val added = runCatchingNonFatal {
                writeIncMapAdditionsToStorage(cursor, ignoreWrite, definition, ordered)
            }.getOrElse { failure ->
                errors[path] = failure.message ?: "Could not allocate keys for new entries."
                return null
            }
            result = result.change(Change(buildReferencePair(ref, existing + added.zip(ordered))))
        }
        return result
    }

    fun buildChanges(): List<IsChange> {
        val pairs = mutableListOf<IsReferenceValueOrNullPair<Any>>()
        dataModel.forEach { wrapper ->
            val ref = wrapper.ref(null)
            val current = resolvePropertyValue(ref, currentValues)
            val original = resolvePropertyValue(ref, originalValues)
            if (current != original) {
                val sanitized = sanitizeValueForWrite(wrapper.definition, current)
                pairs += buildReferencePair(ref, sanitized)
            }
        }
        val changes = mutableListOf<IsChange>()
        if (pairs.isNotEmpty()) {
            val change = Change.create {
                referenceValuePairs with pairs
            }.toDataObject()
            changes += change
        }
        if (pendingIncMapAdds.isNotEmpty()) {
            pendingIncMapAdds.forEach { (path, values) ->
                if (values.isEmpty()) return@forEach
                val ref = pendingIncMapRefs[path] ?: return@forEach
                val valueDefinition = ref.propertyDefinition.definition.valueDefinition
                val addValues = values.asReversed().map { pending ->
                    @Suppress("UNCHECKED_CAST")
                    val definition = valueDefinition as IsPropertyDefinition<*>
                    sanitizeValueForWrite(definition, pending) ?: pending
                }
                changes += IncMapChange(ref.change(addValues = addValues))
            }
        }
        return changes
    }
}
