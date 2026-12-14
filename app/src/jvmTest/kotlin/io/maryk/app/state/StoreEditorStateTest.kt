package io.maryk.app.state

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import io.maryk.app.config.StoreDefinition
import io.maryk.app.config.StoreKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StoreEditorStateTest {
    @Test
    fun firstInvalidFieldChangesAsTheUserCorrectsTheForm() {
        val form = StoreEditorState(null, StoreKind.ROCKS_DB)
        assertFalse(form.hasChanges())
        assertNull(form.validatedStore())
        val issue = assertNotNull(form.issue)
        assertTrue(issue.appliesTo(form.name))
        form.name.setTextAndPlaceCursorAtEnd("  My library  ")
        assertTrue(form.hasChanges())
        assertFalse(issue.appliesTo(form.name))
        assertNull(form.validatedStore())
        assertTrue(assertNotNull(form.issue).appliesTo(form.directory))
        form.directory.setTextAndPlaceCursorAtEnd(" library.db ")
        val store = assertNotNull(form.validatedStore())
        assertNull(form.issue)
        assertEquals("My library", store.name)
        assertEquals(" library.db ", store.directory)
    }

    @Test
    fun switchingTypesPreservesDraftLocationsButOnlySavesApplicableSettings() {
        val existing = StoreDefinition(
            id = "test",
            name = "Test",
            type = StoreKind.FOUNDATION_DB,
            directory = "maryk/example",
            clusterFile = "/etc/fdb.cluster",
        )
        val form = StoreEditorState(existing, existing.type)
        assertFalse(form.hasChanges())
        form.selectType(StoreKind.ROCKS_DB)
        assertTrue(form.directory.text.isEmpty())
        form.directory.setTextAndPlaceCursorAtEnd("people.db")
        assertEquals(existing.copy(type = StoreKind.ROCKS_DB, directory = "people.db", clusterFile = null), form.validatedStore())
        form.selectType(StoreKind.FOUNDATION_DB)
        assertTrue(form.hasChanges())
        assertEquals(existing, form.validatedStore())
        form.directory.setTextAndPlaceCursorAtEnd(" / / ")
        assertNull(form.validatedStore())
        assertTrue(assertNotNull(form.issue).appliesTo(form.directory))
    }

    @Test
    fun connectionErrorsStayWithTheirFieldsAndChangesPreserveExistingSettings() {
        val existing = StoreDefinition(
            id = "test",
            name = "Library",
            type = StoreKind.REMOTE,
            directory = "http://127.0.0.1:8210",
            sshHost = "example.test",
            sshUser = "reader",
            sshPort = 22,
            sshLocalPort = 5555,
            sshIdentityFile = "/config/identity",
            bearerTokenFile = "/config/token",
        )
        val form = StoreEditorState(existing, existing.type)
        assertFalse(form.hasChanges())
        assertEquals(existing, form.validatedStore())
        form.directory.setTextAndPlaceCursorAtEnd("invalid")
        assertNull(form.validatedStore())
        assertTrue(assertNotNull(form.issue).appliesTo(form.directory))
        form.directory.setTextAndPlaceCursorAtEnd(existing.directory)
        form.sshHost.setTextAndPlaceCursorAtEnd("")
        assertNull(form.validatedStore())
        assertTrue(assertNotNull(form.issue).appliesTo(form.sshHost))
        form.sshHost.setTextAndPlaceCursorAtEnd("example.test")
        for (invalidPort in listOf("two", "0", "65536")) {
            form.sshPort.setTextAndPlaceCursorAtEnd(invalidPort)
            assertNull(form.validatedStore())
            assertTrue(assertNotNull(form.issue).appliesTo(form.sshPort))
        }
        form.sshPort.setTextAndPlaceCursorAtEnd("")
        assertEquals(existing.copy(sshPort = null), form.validatedStore())
        form.enableSsh(false)
        val direct = assertNotNull(form.validatedStore())
        assertEquals(existing.bearerTokenFile, direct.bearerTokenFile)
        assertNull(direct.sshHost)
        assertNull(direct.sshUser)
        assertNull(direct.sshPort)
        assertNull(direct.sshLocalPort)
        assertNull(direct.sshIdentityFile)
    }
}
