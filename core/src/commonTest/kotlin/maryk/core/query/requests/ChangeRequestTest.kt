package maryk.core.query.requests

import maryk.checkJsonConversion
import maryk.checkProtoBufConversion
import maryk.checkYamlConversion
import maryk.core.exceptions.RequestException
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.properties.types.Key
import maryk.core.query.RequestContext
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.pairs.with
import maryk.test.models.SimpleMarykModel
import maryk.test.models.TestMarykModel
import maryk.test.requests.changeRequest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.expect

class ChangeRequestTest {
    private val context = RequestContext(mapOf(
        SimpleMarykModel.Meta.name to DataModelReference(SimpleMarykModel)
    ))

    @Test
    fun embeddedFieldOperandsBelongToTheChildModel() {
        val model = TestMarykModel
        val key = Key<TestMarykModel>(ByteArray(model.Meta.keyByteSize))
        // Both wrappers are string field 1. Only the embedded model's field is meaningful here.
        val wrong = model.ref { embeddedValues { TestMarykModel.string } }
        val own = model.ref { embeddedValues { value } }
        assertFailsWith<RequestException> { model.change(key.change(Change(wrong with "changed"))) }
        assertFailsWith<RequestException> { model.get(key, where = Equals(wrong with "changed")).copyWithOwnedFetch() }
        model.change(key.change(Change(own with "changed")))
        model.get(key, where = Equals(own with "changed")).copyWithOwnedFetch()
    }

    @Test
    fun rejectTooManyObjects() {
        assertFailsWith<RequestException> {
            ChangeRequest(
                dataModel = SimpleMarykModel,
                objects = List((MAX_REQUEST_BATCH_SIZE + 1u).toInt()) { changeRequest.objects.first() }
            )
        }
    }

    @Test
    fun testChangeRequest() {
        expect(2) { changeRequest.objects.size }
        expect(SimpleMarykModel) { changeRequest.dataModel }
    }

    @Test
    fun convertToProtoBufAndBack() {
        checkProtoBufConversion(changeRequest, ChangeRequest, { this.context })
    }

    @Test
    fun convertToJSONAndBack() {
        checkJsonConversion(changeRequest, ChangeRequest, { this.context })
    }

    @Test
    fun convertToYAMLAndBack() {
        expect(
            """
            to: SimpleMarykModel
            objects:
            - key: MYc6LBYcT38nWxoE1ahNxA
              changes: []
            - key: lneV6ioyQL0vnbkLqwVw-A
              changes: []

            """.trimIndent()
        ) {
            checkYamlConversion(changeRequest, ChangeRequest, { this.context })
        }
    }
}
