package maryk.core.query.responses

import maryk.checkJsonConversion
import maryk.checkProtoBufConversion
import maryk.checkYamlConversion
import maryk.core.models.asValues
import maryk.core.models.key
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.properties.exceptions.InvalidValueException
import maryk.core.properties.exceptions.ValidationUmbrellaException
import maryk.core.properties.types.TypedValue
import maryk.core.query.RequestContext
import maryk.core.query.changes.Change
import maryk.core.query.pairs.with
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.AlreadyExists
import maryk.core.query.responses.statuses.AuthFail
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.statuses.ServerFail
import maryk.core.query.responses.statuses.ValidationFail
import maryk.core.values.SimpleObjectValues
import maryk.core.values.ValueItem
import maryk.core.values.ValueItems
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.expect

class AddResponseTest {
    private val key = SimpleMarykModel.key("T_sdrQBeRnYrRo1h7uhfQg")

    private val addResponse = AddResponse(
        SimpleMarykModel,
        listOf(
            AddSuccess(
                key, 32352uL, listOf(
                    Change(SimpleMarykModel.ref { value } with "new")
                )
            ),
            AlreadyExists(key),
            ValidationFail(
                ValidationUmbrellaException(
                    null, listOf(
                        InvalidValueException(SimpleMarykModel.ref { value }, "wrong")
                    )
                )
            ),
            AuthFail(),
            ServerFail("Something went wrong")
        )
    )

    private val context = RequestContext(mapOf(
        SimpleMarykModel.Meta.name to DataModelReference(SimpleMarykModel)
    ))

    @Test
    fun objectValuesRoundTripPreservesModelAndStatusVariants() {
        assertEquals(addResponse, AddResponse.asValues(addResponse).toDataObject())
    }

    @Test
    fun omittedStatusesAreEmptyButForeignVariantsAreRejected() {
        val model = ValueItem(AddResponse.dataModel.index, DataModelReference(SimpleMarykModel))
        fun row(vararg fields: ValueItem) = SimpleObjectValues<AddResponse<*>>(
            AddResponse, ValueItems(model, *fields), context
        )
        assertEquals(emptyList(), AddResponse(row()).statuses)
        val delete = DeleteSuccess<SimpleMarykModel>(1uL)
        val wrong = ValueItem(AddResponse.statuses.index, listOf(TypedValue(delete.statusType, delete)))
        assertFailsWith<IllegalArgumentException> { AddResponse(row(wrong)) }
    }

    @Test
    fun convertToProtoBufAndBack() {
        checkProtoBufConversion(this.addResponse, AddResponse, { this.context })
    }

    @Test
    fun convertToJSONAndBack() {
        checkJsonConversion(this.addResponse, AddResponse, { this.context })
    }

    @Test
    fun convertToYAMLAndBack() {
        expect(
            """
            dataModel: SimpleMarykModel
            statuses:
            - !ADD_SUCCESS
              key: T_sdrQBeRnYrRo1h7uhfQg
              version: 32352
              changes:
              - !Change
                value: new
            - !ALREADY_EXISTS
              key: T_sdrQBeRnYrRo1h7uhfQg
            - !VALIDATION_FAIL
              exceptions:
              - !INVALID_VALUE
                reference: value
                value: wrong
            - !AUTH_FAIL
            - !SERVER_FAIL
              reason: Something went wrong

            """.trimIndent()
        ) {
            checkYamlConversion(this.addResponse, AddResponse, { this.context })
        }
    }
}
