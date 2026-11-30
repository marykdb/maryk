package maryk.core.values

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.index.AnyOf
import maryk.core.properties.definitions.map
import maryk.core.properties.definitions.set
import maryk.core.properties.definitions.string
import maryk.core.query.filters.And
import maryk.core.query.filters.Matches
import maryk.core.query.filters.MatchesPrefix
import maryk.core.query.filters.MatchesRegEx
import maryk.core.query.pairs.with

private object CollectionSearchRecord : RootDataModel<CollectionSearchRecord>(indexes = {
    val model = CollectionSearchRecord
    listOf(AnyOf("terms", model.ref { entries.anyKey() }, model.ref { tags.any() }, model.label.ref()))
}) {
    val entries by map(1u, keyDefinition = StringDefinition(), valueDefinition = StringDefinition(), required = false)
    val tags by set(2u, valueDefinition = StringDefinition(), required = false)
    val label by string(3u, required = false)
}

class NamedCollectionSearchTest {
    @Test
    fun searchesEachCollectionMemberAndTheScalarBranch() {
        val values = CollectionSearchRecord.create {
            entries with linkedMapOf("first-key" to "not-a-key", "later-key" to "other-value")
            tags with linkedSetOf("first-tag", "later-tag")
            label with "plain"
        }

        assertTrue(values.matches(And(
            Matches("terms" with "later-key"),
            MatchesPrefix("terms" with "later-ta"),
            MatchesRegEx("terms" with Regex("pl.*")),
        )))
        assertTrue(values.matches(Matches("terms" with "later-tag")))
        assertTrue(values.matches(MatchesPrefix("terms" with "first-k")))
        assertTrue(values.matches(MatchesRegEx("terms" with Regex(".*-tag"))))
        assertFalse(values.matches(Matches("terms" with "not-a-key")))
        assertFalse(values.matches(MatchesPrefix("terms" with "missing")))
        assertFalse(values.matches(MatchesRegEx("terms" with Regex("other.*"))))
        assertFalse(CollectionSearchRecord.create { }.matches(Matches("terms" with "later-tag")))
    }
}
