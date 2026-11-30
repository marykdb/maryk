package maryk.core.query.filters

import maryk.checkJsonConversion
import maryk.checkProtoBufConversion
import maryk.checkYamlConversion
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.query.RequestContext
import maryk.core.query.pairs.with
import maryk.test.models.TestMarykModel
import kotlin.test.Test
import kotlin.test.expect

class ValueInTest {
    private val valueIn = ValueIn(
        TestMarykModel.ref { string } with setOf("t1", "t2", "t3"),
        TestMarykModel.ref { int } with setOf(1, 2, 3)
    )

    private val context = RequestContext(
        mapOf(
            TestMarykModel.Meta.name to DataModelReference(TestMarykModel),
        ),
        dataModel = TestMarykModel
    )

    @Test
    fun collectionAlternativesRoundTrip() {
        val filter = ValueIn(TestMarykModel.ref { list } with setOf(listOf(1, 2), emptyList()))
        checkProtoBufConversion(filter, ValueIn, { context })
        checkJsonConversion(filter, ValueIn, { context })
        checkYamlConversion(filter, ValueIn, { context })
    }

    @Test
    fun wildcardAlternativesRoundTripAsScalarMembers() {
        val member = (TestMarykModel.ref { list.any() } with 1).reference
        val filter = ValueIn(member with setOf(1, 2))
        checkProtoBufConversion(filter, ValueIn, { context })
        checkJsonConversion(filter, ValueIn, { context })
        checkYamlConversion(filter, ValueIn, { context })
    }

    @Test
    fun convertToProtoBufAndBack() {
        checkProtoBufConversion(this.valueIn, ValueIn, { this.context })
    }

    @Test
    fun convertToJSONAndBack() {
        checkJsonConversion(this.valueIn, ValueIn, { this.context })
    }

    @Test
    fun convertToYAMLAndBack() {
        expect(
            """
            string: [t1, t2, t3]
            int: [1, 2, 3]

            """.trimIndent()
        ) {
            checkYamlConversion(this.valueIn, ValueIn, { this.context })
        }
    }
}
