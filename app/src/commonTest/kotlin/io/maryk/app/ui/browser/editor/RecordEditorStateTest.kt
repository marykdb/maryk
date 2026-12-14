package io.maryk.app.ui.browser.editor

import maryk.core.models.IsRootDataModel
import maryk.core.models.DataModel
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.embed
import maryk.core.properties.definitions.incrementingMap
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.map
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.string
import maryk.core.properties.references.IncMapReference
import maryk.core.properties.types.numeric.UInt32
import maryk.core.properties.types.numeric.SInt32
import maryk.core.query.changes.Change
import maryk.core.query.changes.IncMapChange
import maryk.core.query.pairs.with
import maryk.core.values.Values
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RecordEditorStateTest {
    @Test
    fun keyHintNamesTheSourceFieldOrGeneratedKeyType() {
        assertEquals("Leave blank to use id", keyPlaceholder(EditorStateModel))
        assertEquals("Leave blank to generate a UUIDv4 key", keyPlaceholder(GeneratedKeyModel))
    }

    @Test
    fun buildChangesReturnsEmptyWithoutUpdates() {
        val initialValues = EditorStateModel.create {
            id with 1u
            title with "old"
        }
        @Suppress("UNCHECKED_CAST")
        val state = RecordEditState(
            EditorStateModel,
            initialValues as Values<IsRootDataModel>,
            allowFinalEdit = true,
        )

        assertTrue(state.buildChanges().isEmpty())
    }

    @Test
    fun buildChangesContainsValueAndIncMapChanges() {
        val initialValues = EditorStateModel.create {
            id with 1u
            title with "old"
        }
        @Suppress("UNCHECKED_CAST")
        val state = RecordEditState(
            EditorStateModel,
            initialValues as Values<IsRootDataModel>,
            allowFinalEdit = true,
        )
        state.updateValue(EditorStateModel.title.ref(), "new")
        val incMapRef = EditorStateModel.incMap.ref(null)
        val path = incMapRef.completeName
        @Suppress("UNCHECKED_CAST")
        state.addIncMapValue(path, incMapRef as IncMapReference<Comparable<Any>, Any, *>, "aa")

        val changes = state.buildChanges()

        assertEquals(2, changes.size)
        assertTrue(changes.any { it is Change })
        assertTrue(changes.any { it is IncMapChange })
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun createMaterializesPendingIncrementingMapEntriesInInsertionOrder() {
        val initialValues = EditorStateModel.create {
            id with 1u
            incMap with mapOf(4u to "existing")
            child with NestedEmbeddedModel.create { name with "nested" }
        }
        val state = RecordEditState(EditorStateModel, initialValues as Values<IsRootDataModel>, allowFinalEdit = true)
        val root = EditorStateModel.incMap.ref()
        val nested = NestedEmbeddedModel.signedEntries.ref(EditorStateModel.child.ref())
        val rootBatch = root as IncMapReference<Comparable<Any>, Any, *>
        val nestedBatch = nested as IncMapReference<Comparable<Any>, Any, *>
        state.addIncMapValue(root.completeName, rootBatch, "first")
        state.addIncMapValue(root.completeName, rootBatch, "second")
        state.addIncMapValue(nested.completeName, nestedBatch, "nested first")

        assertTrue(state.validateAll(), "Map errors: ${state.errorFor(root.completeName)}, ${state.errorFor(nested.completeName)}, parent: ${state.errorFor("child")}")
        val values = state.serializableValues()
        assertEquals<Any?>(mapOf(4u to "existing", 5u to "first", 6u to "second"), values[root])
        assertEquals<Any?>(mapOf((Int.MIN_VALUE + 1) to "nested first"), values[nested])

        state.updateValue(root, null)
        assertTrue(state.pendingIncMapValues(root.completeName).isEmpty())
        assertNull(state.serializableValues()[root])
    }

    @Test
    fun setErrorStoresOnlyLiveErrorsUntilValidation() {
        val initialValues = RequiredStateModel.create {
            id with 1u
        }
        @Suppress("UNCHECKED_CAST")
        val state = RecordEditState(
            RequiredStateModel,
            initialValues as Values<IsRootDataModel>,
            allowFinalEdit = true,
        )

        state.setError("name", "Required.")
        assertNull(state.errorFor("name"))

        state.setError("name", "Invalid format.")
        assertEquals("Invalid format.", state.errorFor("name"))
    }

    @Test
    fun setErrorStoresRequiredAfterValidateAll() {
        val initialValues = RequiredStateModel.create {
            id with 1u
        }
        @Suppress("UNCHECKED_CAST")
        val state = RecordEditState(
            RequiredStateModel,
            initialValues as Values<IsRootDataModel>,
            allowFinalEdit = true,
        )

        assertFalse(state.validateAll())
        assertEquals("Required.", state.errorFor("name"))
        assertEquals(listOf("name"), state.invalidFields)
        state.setError("manual", "Required.")

        assertEquals("Required.", state.errorFor("manual"))
    }

    @Test
    fun validateAllReportsNestedListMapAndEmbeddedErrors() {
        val initialValues = NestedStateModel.create {
            id with 1u
        }
        @Suppress("UNCHECKED_CAST")
        val state = RecordEditState(
            NestedStateModel,
            initialValues as Values<IsRootDataModel>,
            allowFinalEdit = true,
        )
        state.updateValue(
            NestedStateModel.child.ref(),
            NestedEmbeddedModel.create {
                name with ""
            },
        )
        state.updateValue(NestedStateModel.tags.ref(), listOf(""))
        state.updateValue(NestedStateModel.attributes.ref(), mapOf("k" to ""))

        assertFalse(state.validateAll())
        assertNotNull(state.errorFor("child.name"))
        assertNotNull(state.errorFor("tags[0]"))
        assertNotNull(state.errorFor("attributes[k].value"))
        assertEquals(listOf("child", "tags", "attributes"), state.invalidFields)
        state.discard("child")
        assertEquals(listOf("tags", "attributes"), state.invalidFields)
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun invalidInputAndRejectedAssignmentsSurviveSiblingEditsAndSaveValidation() {
        val initialValues = NestedStateModel.create {
            id with 1u
            tags with listOf("first", "second")
        }
        val state = RecordEditState(NestedStateModel, initialValues as Values<IsRootDataModel>, allowFinalEdit = false)
        assertFalse(state.hasUnsubmittedChanges)
        state.setError("tags[0]", "Invalid format.")
        state.setAssignmentError("tags[1]", "Item already exists.")
        state.setError("tags[1]", null)
        assertFalse(state.hasChanges)
        assertTrue(state.hasUnsubmittedChanges)

        state.updateValue(NestedStateModel.tags.ref(), listOf("first", "changed"))
        assertFalse(state.validateAll())
        assertEquals("Invalid format.", state.errorFor("tags[0]"))
        assertEquals("Item already exists.", state.errorFor("tags[1]"))

        state.discard("tags[0]")
        assertNull(state.errorFor("tags[0]"))
        assertTrue(state.hasDraftError("tags[1]"))
        state.setAssignmentError("tags[1]", null)
        assertTrue(state.validateAll())
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun anAutomaticallyInitializedFieldDoesNotCountAsAnUnsavedEdit() {
        val initialValues = NestedStateModel.create { id with 1u }
        val state = RecordEditState(NestedStateModel, initialValues as Values<IsRootDataModel>, allowFinalEdit = true)
        val initialChild = NestedEmbeddedModel.create { name with "default" }
        state.initializeRequiredValue(NestedStateModel.child.ref(), initialChild)
        assertFalse(state.hasUnsubmittedChanges)

        state.updateValue(NestedStateModel.child.ref(), NestedEmbeddedModel.create { name with "edited" })
        assertTrue(state.hasUnsubmittedChanges)
        state.updateValue(NestedStateModel.child.ref(), initialChild)
        assertFalse(state.hasUnsubmittedChanges)
    }

    @Test
    fun pendingIncMapFocusLifecycleClearsOnConsumeAndFinalRemove() {
        val initialValues = EditorStateModel.create {
            id with 1u
        }
        @Suppress("UNCHECKED_CAST")
        val state = RecordEditState(
            EditorStateModel,
            initialValues as Values<IsRootDataModel>,
            allowFinalEdit = true,
        )
        val incMapRef = EditorStateModel.incMap.ref(null)
        val path = incMapRef.completeName
        @Suppress("UNCHECKED_CAST")
        state.addIncMapValue(path, incMapRef as IncMapReference<Comparable<Any>, Any, *>, "aa")

        assertEquals(path, state.pendingIncMapFocusPath)
        state.consumeIncMapFocus("other")
        assertEquals(path, state.pendingIncMapFocusPath)
        state.consumeIncMapFocus(path)
        assertNull(state.pendingIncMapFocusPath)

        state.addIncMapValue(path, incMapRef, "bb")
        assertEquals(path, state.pendingIncMapFocusPath)
        state.removeIncMapValue(path, 0)
        state.removeIncMapValue(path, 0)
        assertTrue(state.pendingIncMapValues(path).isEmpty())
        assertNull(state.pendingIncMapFocusPath)
    }

    @Test
    fun hasChangesTracksPendingIncMapAdds() {
        val initialValues = EditorStateModel.create {
            id with 1u
        }
        @Suppress("UNCHECKED_CAST")
        val state = RecordEditState(
            EditorStateModel,
            initialValues as Values<IsRootDataModel>,
            allowFinalEdit = true,
        )
        val incMapRef = EditorStateModel.incMap.ref(null)
        val path = incMapRef.completeName

        assertFalse(state.hasChanges)
        @Suppress("UNCHECKED_CAST")
        state.addIncMapValue(path, incMapRef as IncMapReference<Comparable<Any>, Any, *>, "aa")
        assertTrue(state.hasChanges)
        state.removeIncMapValue(path, 0)
        assertFalse(state.hasChanges)
    }
}

private object GeneratedKeyModel : RootDataModel<GeneratedKeyModel>() {
    val title by string(1u)
}

private object EditorStateModel : RootDataModel<EditorStateModel>(
    keyDefinition = {
        EditorStateModel.run { id.ref() }
    },
) {
    val id by number(index = 1u, type = UInt32, final = true)
    val title by string(index = 2u, required = false)
    val incMap by incrementingMap(
        index = 3u,
        keyNumberDescriptor = UInt32,
        valueDefinition = StringDefinition(minSize = 2u),
        required = false,
    )
    val child by embed(index = 4u, dataModel = { NestedEmbeddedModel }, required = false)
}

private object RequiredStateModel : RootDataModel<RequiredStateModel>(
    keyDefinition = {
        RequiredStateModel.run { id.ref() }
    },
) {
    val id by number(index = 1u, type = UInt32, final = true)
    val name by string(index = 2u)
}

private object NestedEmbeddedModel : DataModel<NestedEmbeddedModel>() {
    val name by string(
        index = 1u,
        minSize = 2u,
    )
    val signedEntries by incrementingMap(
        index = 2u,
        keyNumberDescriptor = SInt32,
        valueDefinition = StringDefinition(),
        required = false,
    )
}

private object NestedStateModel : RootDataModel<NestedStateModel>(
    keyDefinition = {
        NestedStateModel.run { id.ref() }
    },
) {
    val id by number(index = 1u, type = UInt32, final = true)
    val child by embed(
        index = 2u,
        dataModel = { NestedEmbeddedModel },
        required = false,
    )
    val tags by list(
        index = 3u,
        required = false,
        valueDefinition = StringDefinition(minSize = 2u),
    )
    val attributes by map(
        index = 4u,
        required = false,
        keyDefinition = StringDefinition(minSize = 1u),
        valueDefinition = StringDefinition(minSize = 2u),
    )
}
