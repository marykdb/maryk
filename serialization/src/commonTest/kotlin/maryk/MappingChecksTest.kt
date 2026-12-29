package maryk

import kotlinx.serialization.Serializable
import maryk.core.models.ObjectDataModel
import maryk.core.models.migration.MigrationStatus
import kotlin.test.*

class MappingChecksTest {
    @Serializable private data class Note(val text: String, val label: String? = null)
    private object Complete : ObjectDataModel<Note, Complete>(mappedLayout("Note")) {
        val text by string(1u, Note::text)
        val label by string(2u, Note::label)
    }
    private object Incomplete : ObjectDataModel<Note, Incomplete>(mappedLayout("Note")) {
        val text by string(1u, Note::text)
    }
    private object Marked : ObjectDataModel<Note, Marked>(mappedLayout("Note", presenceIndex = 3u)) {
        val text by string(1u, Note::text)
        val label by string(2u, Note::label)
    }
    @Serializable private data class OldNote(val text: String)
    private object Previous : ObjectDataModel<OldNote, Previous>(mappedLayout("Note")) {
        val text by string(1u, OldNote::text)
    }

    @Test fun checkDefaultsAndPresenceWithoutGeneratingDtos() {
        Complete.validateMapping()
        assertIs<MigrationStatus.OnlySafeAdds>(Complete.mapping.checkCompatibility(Previous.mapping))
        assertFailsWith<IllegalArgumentException> { Incomplete.validateMapping() }
        assertFailsWith<IllegalArgumentException> { Marked.mapping.checkCompatibility(Complete.mapping) }
    }
}
