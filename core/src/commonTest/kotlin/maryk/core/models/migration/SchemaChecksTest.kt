package maryk.core.models.migration

import maryk.core.exceptions.RequestException
import maryk.core.models.DataModel
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.embed
import maryk.core.properties.definitions.string
import maryk.core.properties.definitions.index.UUIDv7Key
import maryk.core.properties.definitions.index.Multiple
import maryk.core.query.filters.Equals
import maryk.core.query.pairs.with
import maryk.core.query.requests.scan
import maryk.core.query.orders.ascending
import maryk.core.query.orders.checkOrder
import kotlin.test.*

class SchemaChecksTest {
    private object Original : RootDataModel<Original>(name = "Item") {
        val title by string(1u)
    }
    private object Limited : RootDataModel<Limited>(name = "Item") {
        val title by string(1u, maxSize = 10u)
    }
    private object Extended : RootDataModel<Extended>(name = "Item") {
        val title by string(1u)
        val note by string(2u, required = false)
    }
    private object Indexed : RootDataModel<Indexed>(name = "Item", indexes = { listOf(Indexed.title.ref()) }) {
        val title by string(1u)
    }
    private object Grouped : RootDataModel<Grouped>(
        indexes = { listOf(Multiple(Grouped.group.ref(), Grouped.title.ref())) }
    ) {
        val group by string(1u)
        val title by string(2u)
    }
    private object NewKey : RootDataModel<NewKey>(name = "Item", keyDefinition = { UUIDv7Key }) {
        val title by string(1u)
    }
    private object Removed : RootDataModel<Removed>(name = "Item")
    private object Retired : RootDataModel<Retired>(
        name = "Item", reservedIndices = listOf(1u), reservedNames = listOf("title")
    )
    private object Broken : DataModel<Broken>() {
        val title by string(1u, minSize = 3u, maxSize = 2u)
    }
    private object Container : RootDataModel<Container>() {
        val child by embed(1u, dataModel = { Broken })
    }
    private object BadRange : DataModel<BadRange>() {
        val label by string(1u, minValue = "z", maxValue = "a")
    }
    private object BadList : DataModel<BadList>() {
        val tags by list(1u, valueDefinition = StringDefinition(minSize = 3u, default = "x"))
    }
    private object Cycle : DataModel<Cycle>() {
        val next by embed(1u, dataModel = { Cycle }, required = false)
    }

    @Test fun registrationPreservesIdentityAndReportsMigrationWork() {
        val old = mapOf(1u to Original)
        assertIs<MigrationStatus.UpToDate>(old.checkCompatibility(old)["Item"])
        assertIs<MigrationStatus.OnlySafeAdds>(mapOf(1u to Extended).checkCompatibility(old)["Item"])
        assertIs<MigrationStatus.NewIndicesOnExistingProperties>(mapOf(1u to Indexed).checkCompatibility(old)["Item"])
        assertFailsWith<IllegalArgumentException> { mapOf(2u to Original).checkCompatibility(old) }
        assertFailsWith<IllegalArgumentException> { mapOf(1u to NewKey).checkCompatibility(old) }
        assertFailsWith<IllegalArgumentException> { listOf(Original, Extended).validateSchema() }
    }

    @Test fun requireReservationsAndRejectLostModels() {
        val old = listOf(Original)
        assertFailsWith<IllegalArgumentException> { listOf(Removed).checkCompatibility(old) }
        assertIs<MigrationStatus.OnlySafeAdds>(listOf(Retired).checkCompatibility(old)["Item"])
        assertFailsWith<IllegalArgumentException> { emptyList<RootDataModel<*>>().checkCompatibility(old) }
        assertFailsWith<IllegalArgumentException> { old.checkCompatibility(listOf(Extended)) }
    }

    @Test fun followEmbeddedDefinitionsOnceAndValidateBounds() {
        listOf(Cycle).validateSchema()
        val failure = assertFailsWith<IllegalArgumentException> { listOf(Container).validateSchema() }
        assertContains(failure.message.orEmpty(), "Broken.title")
        assertFailsWith<IllegalArgumentException> { listOf(BadRange).validateSchema() }
        assertFailsWith<IllegalArgumentException> { listOf(BadList).validateSchema() }
    }

    @Test fun explicitlyReviewRelaxedConstraints() {
        val prior = mapOf(1u to Limited)
        val current = mapOf(1u to Original)
        assertTrue("Item" in current.checkCompatibility(prior))
        assertFailsWith<IllegalArgumentException> { prior.checkCompatibility(current) }
        assertFailsWith<IllegalArgumentException> {
            current.checkCompatibility(prior, requireUnchangedConstraints = true)
        }
    }

    @Test fun orderMatchesActualKeyOrIndex() {
        val order = Grouped.title.ref().ascending()
        Grouped.scan(where = Equals(Grouped.group.ref() with "tea"), order = order).checkOrder()
        assertFailsWith<RequestException> { Grouped.scan(order = order).checkOrder() }
        Indexed.checkOrder(Indexed.title.ref().ascending())
        assertFailsWith<RequestException> { Original.checkOrder(Original.title.ref().ascending()) }
    }
}
