package maryk.core.query.filters

import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.DecimalDefinition
import maryk.core.properties.definitions.decimal
import maryk.core.properties.definitions.list
import maryk.core.properties.types.Decimal
import maryk.core.query.ValueRange
import maryk.core.query.pairs.with
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

private object DecimalFilterValues : RootDataModel<DecimalFilterValues>() {
    val amount by decimal(1u, scale = 2u)
    val items by list(2u, valueDefinition = DecimalDefinition(scale = 2u))
}

class DecimalFilterTest {
    private val stored = Decimal.parse("1.20")
    private val equivalent = Decimal.parse("1.2")
    private val reference = DecimalFilterValues.amount.ref()
    private val values = DecimalFilterValues.create {
        amount with stored
        items with listOf(stored)
    }

    @Test
    fun equalAmountsMatchWithoutChangingDecimalObjectEquality() {
        assertNotEquals(stored, equivalent)
        assertTrue(values.matches(Equals(reference with equivalent)))
        assertTrue(values.matches(ValueIn(reference with setOf(Decimal.parse("1.19"), equivalent))))
        assertFalse(values.matches(Equals(reference with Decimal.parse("1.201"))))
        assertTrue(values.matches(Equals(DecimalFilterValues.ref { items } with listOf(equivalent))))
        assertTrue(values.matches(Equals(DecimalFilterValues.ref { items.any() } with equivalent)))
    }

    @Test
    fun openIntervalsExcludeNumericallyEqualEndpoints() {
        val lower = ValueRange(equivalent, Decimal.parse("2"), inclusiveFrom = false)
        val upper = ValueRange(Decimal.parse("-2"), equivalent, inclusiveTo = false)
        for (interval in listOf(lower, upper)) {
            assertFalse(stored in interval)
            assertFalse(values.matches(Range(reference with interval)))
            assertTrue(values.matches(Range(reference with interval.copy(inclusiveFrom = true, inclusiveTo = true))))
        }
    }
}
