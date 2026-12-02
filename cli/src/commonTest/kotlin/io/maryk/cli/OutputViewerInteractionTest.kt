package io.maryk.cli

import com.varabyte.kotter.foundation.input.Keys
import kotlinx.coroutines.runBlocking
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.string
import maryk.core.query.requests.add
import maryk.core.query.responses.statuses.AddSuccess
import maryk.datastore.memory.InMemoryDataStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class OutputViewerInteractionTest {
    @Test
    fun pagingCountsWrappedTerminalRows() {
        val entries = (1..8).map { "entry $it" }
        val viewer = OutputViewerInteraction(
            lines = entries,
            terminalHeight = 10,
            asOfVersion = null,
            outputViewport = { OutputViewport(10) { if (it.startsWith("entry ")) 2 else 1 } },
        )
        fun visibleEntries() = viewer.promptLines().filter { it.startsWith("entry ") }

        assertEquals(entries.take(3), visibleEntries())
        viewer.onKeyPressed(Keys.PageDown)
        assertEquals(entries.subList(3, 6), visibleEntries())
        viewer.onKeyPressed(Keys.PageUp)
        assertEquals(entries.take(3), visibleEntries())
        viewer.onKeyPressed(Keys.End)
        assertEquals(entries.takeLast(3), visibleEntries())
    }

    @Test
    fun pagingUsesTheCurrentTerminalHeightAfterResize() {
        var height = 12
        val entries = (1..25).map { "entry $it" }
        val viewer = OutputViewerInteraction(
            lines = entries,
            terminalHeight = height,
            asOfVersion = null,
            outputViewport = { OutputViewport(height) { 1 } },
        )
        height = 9
        assertEquals(entries.take(5), viewer.promptLines().filter { it.startsWith("entry ") })
        viewer.onKeyPressed(Keys.PageDown)
        assertEquals(entries.subList(5, 10), viewer.promptLines().filter { it.startsWith("entry ") })
    }

    @Test
    fun blankConfirmationKeepsTheHardDeleteTargetVisibleUntilCancelled() {
        val viewer = OutputViewerInteraction(
            lines = listOf("Short record"),
            terminalHeight = 18,
            deleteContext = DeleteContext("ViewerRecord key") { error("The record must remain untouched") },
        )
        val requested = assertIs<InteractionResult.Stay>(viewer.onInput("delete --hard")).lines
        assertEquals(listOf("Delete ViewerRecord key (hard)? Type yes or no."), requested)
        assertEquals(requested, assertIs<InteractionResult.Stay>(viewer.onInput(" ")).lines)
        assertEquals(listOf("Delete cancelled."), assertIs<InteractionResult.Stay>(viewer.onInput("no")).lines)
        assertIs<InteractionResult.Complete>(viewer.onInput("q"))
    }

    @Test
    fun enablesPagingWhenAnEditExpandsTheDisplayedRecord() = runBlocking {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to ViewerRecord))
        try {
            val saved = ViewerRecord.create { content with "before" }
            val add = assertIs<AddSuccess<*>>(store.execute(ViewerRecord.add(saved)).statuses.single())
            val key = ViewerRecord.key(add.key.toString())
            val load = LoadContext("ViewerRecord", ViewerRecord, key, store).withDisplayedVersion(add.version)
            val viewer = OutputViewerInteraction(
                lines = listOf("Short record"),
                terminalHeight = 18,
                loadContext = load,
                showChrome = false,
                asOfVersion = null,
                outputViewport = { OutputViewport(18) { 1 } },
            )
            val multiline = (1..30).joinToString("\n") { "row-$it" }
            val edited = assertIs<InteractionResult.Stay>(viewer.onInput("set content '$multiline'"))
            assertTrue(edited.lines.single().startsWith("Updated"), edited.lines.toString())
            viewer.onKeyPressed(Keys.End)
            assertTrue(viewer.promptLines().any { "row-30" in it })
        } finally {
            store.close()
        }
    }
}

private object ViewerRecord : RootDataModel<ViewerRecord>() {
    val content by string(1u)
}
