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

class PrefixTest {
    private val prefix = Prefix(
        TestMarykModel.ref { string } with "te"
    )

    private val context = RequestContext(
        mapOf(
            TestMarykModel.Meta.name to DataModelReference(TestMarykModel),
        ),
        dataModel = TestMarykModel
    )

    @Test
    fun wildcardPrefixRoundTripsAsScalarMember() {
        val filter = Prefix(TestMarykModel.ref { listOfString.any() } with "te")
        checkProtoBufConversion(filter, Prefix, { context })
        checkJsonConversion(filter, Prefix, { context })
        checkYamlConversion(filter, Prefix, { context })
    }

    @Test
    fun convertToProtoBufAndBack() {
        checkProtoBufConversion(this.prefix, Prefix, { this.context })
    }

    @Test
    fun convertToJSONAndBack() {
        checkJsonConversion(this.prefix, Prefix, { this.context })
    }

    @Test
    fun convertToYAMLAndBack() {
        expect(
            """
            string: te

            """.trimIndent()
        ) {
            checkYamlConversion(this.prefix, Prefix, { this.context })
        }
    }
}
