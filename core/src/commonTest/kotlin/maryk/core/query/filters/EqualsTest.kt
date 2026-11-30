package maryk.core.query.filters

import maryk.checkJsonConversion
import maryk.checkProtoBufConversion
import maryk.checkYamlConversion
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.properties.references.dsl.any
import maryk.core.properties.references.dsl.at
import maryk.core.query.RequestContext
import maryk.core.query.pairs.with
import maryk.test.models.AnyValueIncMapIndexModel
import maryk.test.models.AnyValueMapIndexModel
import maryk.test.models.AnyValueSetIndexModel
import maryk.test.models.ComplexModel
import maryk.test.models.TestMarykModel
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.expect

class EqualsTest {
    private val equals = Equals(
        TestMarykModel.ref { string } with "test",
        TestMarykModel.ref { int } with 5
    )

    private val context = RequestContext(
        mapOf(
            TestMarykModel.Meta.name to DataModelReference(TestMarykModel),
        ),
        dataModel = TestMarykModel
    )

    @Test
    fun wildcardFiltersRoundTripScalarOperands() {
        val wildcardFilters = listOf(
            AnyValueSetIndexModel to Equals(AnyValueSetIndexModel.ref { setValues.any() } with "member"),
            AnyValueMapIndexModel to Equals(
                AnyValueMapIndexModel.ref { mapValues.anyKey() } with "key",
                AnyValueMapIndexModel.ref { mapValues.anyValue() } with "value",
            ),
            AnyValueIncMapIndexModel to Equals(AnyValueIncMapIndexModel.ref { incMapValues.anyKey() } with 2u),
            TestMarykModel to Equals(TestMarykModel.ref { list.any() } with 42),
            ComplexModel to Equals(
                ComplexModel.ref { mapWithList.at("labels") { ::anyItemRef } } with "member",
                ComplexModel.ref { mapWithList.at("labels") } with listOf("member"),
                ComplexModel.ref { mapIntObject.any { value } } with "embedded",
            ),
        )
        for ((model, filter) in wildcardFilters) {
            val newContext = {
                RequestContext(mapOf(model.Meta.name to DataModelReference(model)), dataModel = model)
            }
            checkProtoBufConversion(filter, Equals, newContext)
            checkJsonConversion(filter, Equals, newContext)
            checkYamlConversion(filter, Equals, newContext)
        }
    }

    @Test
    fun singleReference() {
        assertNotNull(
            equals.singleReference { it == TestMarykModel.ref { int } }
        )

        assertNull(
            equals.singleReference { it == TestMarykModel.ref { uint } }
        )

        assertNotNull(
            Equals(
                TestMarykModel.ref { embeddedValues { value } } with "test"
            ).singleReference { it == TestMarykModel.ref { embeddedValues } }
        )
    }

    @Test
    fun convertToProtoBufAndBack() {
        checkProtoBufConversion(this.equals, Equals, { this.context })
    }

    @Test
    fun convertToJSONAndBack() {
        expect(
            """
            {
              "string": "test",
              "int": 5
            }
            """.trimIndent()
        ) {
            checkJsonConversion(this.equals, Equals, { this.context })
        }
    }

    @Test
    fun convertToYAMLAndBack() {
        expect(
            """
            string: test
            int: 5

            """.trimIndent()
        ) {
            checkYamlConversion(this.equals, Equals, { this.context })
        }
    }
}
