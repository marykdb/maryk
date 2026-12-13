package maryk.core.query.responses

import maryk.checkJsonConversion
import maryk.checkProtoBufConversion
import maryk.checkYamlConversion
import maryk.core.models.key
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.properties.exceptions.InvalidValueException
import maryk.core.properties.exceptions.ValidationUmbrellaException
import maryk.core.query.RequestContext
import maryk.core.query.changes.IncMapAddition
import maryk.core.query.changes.IncMapKeyAdditions
import maryk.core.query.responses.statuses.AuthFail
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DoesNotExist
import maryk.core.query.responses.statuses.RequestFail
import maryk.core.query.responses.statuses.ServerFail
import maryk.core.query.responses.statuses.ValidationFail
import maryk.core.query.responses.statuses.VersionMismatch
import maryk.test.models.CompleteMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.expect

class ChangeResponseTest {
    private val key = CompleteMarykModel.key("-1xO4zD4R5R5R5sEIMcS94D3dpXTZEA")

    private val changeResponse = ChangeResponse(
        CompleteMarykModel,
        listOf(
            ChangeSuccess(
                32352uL,
                listOf(
                    IncMapAddition(
                        IncMapKeyAdditions(
                            CompleteMarykModel.ref { incMap },
                            listOf(
                                22u,
                                23u
                            )
                        )
                    )
                )
            ),
            DoesNotExist(key),
            ValidationFail(
                ValidationUmbrellaException(
                    null, listOf(
                        InvalidValueException(CompleteMarykModel.ref { string }, "wrong")
                    )
                )
            ),
            RequestFail("Request was wrong"),
            AuthFail(),
            ServerFail("Something went wrong")
        )
    )

    private val context = RequestContext(mapOf(
        CompleteMarykModel.Meta.name to DataModelReference(CompleteMarykModel),
    ))

    @Test
    fun versionGuardRoundTripsWithoutReclassifyingOrdinaryValidation() {
        val mismatch = VersionMismatch(ULong.MAX_VALUE, 0uL)
        val legacy = ValidationFail<CompleteMarykModel>(InvalidValueException(null, "unrelated"))
        assertEquals(null, legacy.copy().versionMismatch)
        val response = ChangeResponse(CompleteMarykModel, listOf(legacy, ValidationFail(mismatch, "guard failed")))
        checkProtoBufConversion(response, ChangeResponse, { context })
        checkJsonConversion(response, ChangeResponse, { context })
        checkYamlConversion(response, ChangeResponse, { context })
    }

    @Test
    fun generatedKeysFollowTheOrderOfOperations() {
        val map = CompleteMarykModel.ref { incMap }
        fun added(keys: List<UInt>) = IncMapAddition(IncMapKeyAdditions(map, keys))
        val result = ChangeSuccess<CompleteMarykModel>(1uL, listOf(added(listOf(1u, 2u)), added(listOf(7u))))
        val keys: List<UInt> = result.addedKeys(map)
        assertEquals(listOf(1u, 2u, 7u), keys)
        assertFailsWith<IllegalArgumentException> { result.singleAddedKey(map) }
        assertEquals(emptyList(), result.copy(changes = null).addedKeys(map))
        assertFailsWith<NoSuchElementException> { result.copy(changes = null).singleAddedKey(map) }
    }

    @Test
    fun convertToProtoBufAndBack() {
        checkProtoBufConversion(this.changeResponse, ChangeResponse, { this.context })
    }

    @Test
    fun convertToJSONAndBack() {
        checkJsonConversion(this.changeResponse, ChangeResponse, { this.context })
    }

    @Test
    fun convertToYAMLAndBack() {
        expect(
            """
            dataModel: CompleteMarykModel
            statuses:
            - !CHANGE_SUCCESS
              version: 32352
              changes:
              - !IncMapAddition
                incMap:
                  addedKeys: [22, 23]
            - !DOES_NOT_EXIST
              key: -1xO4zD4R5R5R5sEIMcS94D3dpXTZEA
            - !VALIDATION_FAIL
              exceptions:
              - !INVALID_VALUE
                reference: string
                value: wrong
            - !REQUEST_FAIL
              reason: Request was wrong
            - !AUTH_FAIL
            - !SERVER_FAIL
              reason: Something went wrong

            """.trimIndent()
        ) {
            checkYamlConversion(this.changeResponse, ChangeResponse, { this.context })
        }
    }
}
