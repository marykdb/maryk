package maryk

import kotlinx.serialization.Serializable
import maryk.refs.ref
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class StorageLayoutTest {
    @Serializable private data class Child(val label: String, val enabled: Boolean = true)
    @Serializable private data class Envelope(val child: Child, val note: String? = null)

    @Test fun defaultsMustBeAccountedFor() {
        val missing = assertFailsWith<IllegalArgumentException> {
            storage(Child.serializer()) { string(1u, Child::label) }
        }
        assertTrue("enabled" in missing.message.orEmpty())
        assertFailsWith<IllegalArgumentException> {
            storage(Envelope.serializer()) { embed(1u, Envelope::child) }
        }
        assertFailsWith<IllegalArgumentException> {
            storage(Child.serializer()) {
                string(1u, Child::label)
                boolean(1u, Child::enabled)
            }
        }
        assertFailsWith<IllegalArgumentException> {
            storage(Child.serializer()) {
                parent(Child::label)
                boolean(2u, Child::enabled)
            }
        }
    }

    @Test fun localMappingPreservesDefaultsAndNestedValues() {
        val child = storage(Child.serializer()) {
            string(1u, Child::label)
            boolean(7u, Child::enabled, useDefaultWhenMissing = true, omitDefault = true)
        }
        val parent = storage(Envelope.serializer()) {
            include(child)
            embed(3u, Envelope::child)
            string(5u, Envelope::note)
        }
        val mapping = parent.mapping()
        for (dto in listOf(Envelope(Child("A")), Envelope(Child("B", false), "note"))) {
            assertEquals(dto, mapping.decode(mapping.encode(dto)))
        }
        assertEquals(5u, parent.ref(Envelope::note).path.single().index)
    }
}
