package maryk.core.models.getters

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import maryk.core.models.ObjectDataModel
import maryk.core.models.mappedConstructor
import maryk.core.models.asValues
import maryk.core.properties.definitions.string as nativeString
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.requests.AtomicCapabilities
import maryk.core.query.requests.TransactionCapabilities

class ObjectFieldsTest {
    private data class Entry(val id: UInt, val note: String?, val unused: String? = null)

    private object Entries : ObjectDataModel<Entry, Entries>(
        Entry::class,
        mappedConstructor { Entry(id = it[Entry::id], note = it[Entry::note]) }
    ) {
        val id by number(1u, UInt32, Entry::id, minValue = 1u)
        val description by string(7u, Entry::note, maxSize = 12u)
    }

    private object Legacy : ObjectDataModel<Entry, Legacy>(Entry::class) {
        val id by number(1u, UInt32, Entry::id, minValue = 1u)
        val description by nativeString(7u, Entry::note, required = false, maxSize = 12u)
        val unused by nativeString(8u, Entry::unused)
    }

    @Test
    fun objectGetterPreservesSchemaAndNullableType() {
        assertTrue(Entries.id.required)
        assertFalse(Entries.description.required)
        assertTrue(Legacy.unused.required)
        assertEquals(Legacy.description.definition, Entries.description.definition)
        assertSame<Any?>(Entries.description, Entries[7u])
        assertEquals("description", Entries.description.name)
        val row = Entries.asValues(Entry(1u, null))
        val id: UInt = row[Entry::id]
        val note: String? = row[Entry::note]
        assertEquals(1u, id)
        assertNull(note)
        assertFailsWith<IllegalArgumentException> { row[Entry::unused] }
        assertFails { Entries.create(setDefaults = false) {}[Entry::id] }
        val value = Entry(2u, "hello")
        assertEquals(value, Entries.asValues(value).toDataObject())
    }

    @Test
    fun nativeDefaultsAndEmbeddedObjectsRoundTrip() {
        val row = AtomicCapabilities.create {}
        assertEquals(AtomicCapabilities(), row.toDataObject())
        assertNull(row[AtomicCapabilities::maxRetries])
        val limits = TransactionCapabilities(AtomicCapabilities(maxRetries = 4u))
        val nested = TransactionCapabilities.asValues(limits)
        assertEquals(limits.storage, nested[TransactionCapabilities::storage])
        assertEquals(limits, nested.toDataObject())
    }
}
