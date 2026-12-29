package maryk.core.query.changes

import maryk.core.properties.definitions.validateValueWithRef
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.ReferenceValuePairsDataModel
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsChangeableValueDefinition
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.exceptions.ValidationException
import maryk.core.properties.graph.projectSelectionValue
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.references.IsPropertyReferenceForValues
import maryk.core.properties.references.MapValueReference
import maryk.core.properties.types.TypedValue
import maryk.core.query.pairs.IsReferenceValueOrNullPair
import maryk.core.query.pairs.ReferenceValuePair
import maryk.core.query.pairs.ReferenceNullPair
import maryk.core.values.ObjectValues
import maryk.core.values.Values
import maryk.core.values.construct

/** Defines changes to properties defined by [referenceValuePairs] */
data class Change internal constructor(
    val referenceValuePairs: List<IsReferenceValueOrNullPair<Any>>
) : IsChange {
    override val changeType = ChangeType.Change

    @Suppress("UNCHECKED_CAST")
    constructor(vararg referenceValuePair: IsReferenceValueOrNullPair<*>?) : this(referenceValuePair.filterNotNull() as List<ReferenceNullPair<Any>>)

    override fun filterWithSelect(select: RootPropRefGraph<out IsRootDataModel>): Change? {
        val filtered = referenceValuePairs.mapNotNull { pair ->
            val value = pair.value
            if (!select.contains(pair.reference)) null
            else if (value == null) pair
            else {
                @Suppress("UNCHECKED_CAST")
                val reference = pair.reference as IsPropertyReference<Any, IsChangeableValueDefinition<Any, IsPropertyContext>, *>
                ReferenceValuePair(reference, projectSelectionValue(value, reference, select))
            }
        }
        return if (filtered.isEmpty()) null else Change(filtered)
    }

    override fun validate(addException: (e: ValidationException) -> Unit) {
        for (pair in referenceValuePairs) {
            try {
                @Suppress("UNCHECKED_CAST")
                (pair.reference as IsPropertyReference<Any, IsPropertyDefinition<Any>, *>).comparablePropertyDefinition.validateValueWithRef(null, pair.value) {
                    pair.reference as IsPropertyReference<Any, IsPropertyDefinition<Any>, *>
                }
            } catch (e: ValidationException) {
                addException(e)
            }
        }
    }

    override fun changeValues(objectChanger: (IsPropertyReferenceForValues<*, *, *, *>, (Any?, Any?) -> Any?) -> Unit) {
        val mutableReferenceList = mutableListOf<AnyPropertyReference>()

        for (referenceValuePair in referenceValuePairs) {
            referenceValuePair.reference.unwrap(mutableReferenceList)
            var referenceIndex = 0

            if (referenceValuePair is ReferenceNullPair) {
                fun valueDeleter(originalValue: Any?, newValue: Any?): Any? {
                    val savedReferenceIndex = referenceIndex
                    try {
                        val currentRef = mutableReferenceList.getOrNull(referenceIndex++)

                        return if (currentRef != null) {
                            try {
                                deepValueChanger(
                                    originalValue,
                                    newValue,
                                    currentRef,
                                    ::valueDeleter
                                )
                                null // Deeper change so no overwrite
                            } catch (_: SubObjectChangeException) { null } // Nothing exists at this reference to delete
                        } else Unit // Set the deletion as Unit
                    } finally {
                        referenceIndex = savedReferenceIndex
                    }
                }

                when (val ref = mutableReferenceList[referenceIndex++]) {
                    is IsPropertyReferenceForValues<*, *, *, *> -> objectChanger(ref, ::valueDeleter)
                    else -> throw RequestException("Unsupported reference type: $ref")
                }
            } else {
                val replacement = referenceValuePair.value
                val initializesMap = replacement is Map<*, *> || replacement is List<*> || replacement is Set<*> ||
                    replacement is Values<*> || replacement is TypedValue<*, *>
                fun valueChanger(originalValue: Any?, newValue: Any?): Any? {
                    val savedReferenceIndex = referenceIndex
                    try {
                        val currentRef = mutableReferenceList.getOrNull(referenceIndex++)

                        return if (currentRef == null) {
                            replacement?.let {
                                referenceValuePair.reference.comparablePropertyDefinition.withStoredValues(it)
                            }
                        } else if (initializesMap && currentRef is MapValueReference<*, *, *> &&
                            referenceIndex == mutableReferenceList.size && (newValue == null || newValue == Unit)
                        ) {
                            // A complete entry may create its immediate map, but not a more distant parent.
                            mutableMapOf<Any, Any>().also { deepValueChanger(null, it, currentRef, ::valueChanger) }
                        } else {
                            deepValueChanger(
                                originalValue,
                                newValue,
                                currentRef,
                                ::valueChanger
                            )
                            null // Deeper change so no overwrite
                        }
                    } finally {
                        referenceIndex = savedReferenceIndex
                    }
                }

                when (val ref = mutableReferenceList[referenceIndex++]) {
                    is IsPropertyReferenceForValues<*, *, *, *> -> objectChanger(ref, ::valueChanger)
                    else -> throw RequestException("Unsupported reference type: $ref")
                }
            }
        }

    }

    override fun toString() = "Change[${referenceValuePairs.joinToString()}]"

    companion object : ReferenceValuePairsDataModel<Change, Companion, IsReferenceValueOrNullPair<Any>, Any, Any>(
        pairGetter = Change::referenceValuePairs,
        pairModel = IsReferenceValueOrNullPair,
    ) {
        override fun invoke(values: ObjectValues<Change, Companion>) =
            values.construct(referenceValuePairs, ::Change)
    }
}
