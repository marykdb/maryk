package maryk.core.query.responses

import maryk.checkJsonConversion
import maryk.checkProtoBufConversion
import maryk.checkYamlConversion
import maryk.core.models.key
import maryk.core.models.testMarykModelObject
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.query.RequestContext
import maryk.core.query.changes.Change
import maryk.core.query.pairs.with
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.toRow
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalReason.SoftDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.core.values.ValueItem
import maryk.test.distinctFloat64Fixtures
import maryk.test.models.TestMarykModel
import maryk.json.JsonReader
import maryk.lib.exceptions.ParseException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.expect

class UpdatesResponseTest {
    private val key = TestMarykModel.key("AAACKwEAAg")

    private val updatesResponse = UpdatesResponse(
        TestMarykModel,
        listOf(
            OrderedKeysUpdate(listOf(key), 1234uL),
            AdditionUpdate(key, 1234uL, 1233uL, 0, false, testMarykModelObject),
            ChangeUpdate(key, 1235uL, 4, listOf(
                Change(
                    TestMarykModel.ref { string } with "ha 2"
                )
            )),
            RemovalUpdate(key, 1236uL, SoftDelete)
        ),
        dataFetchType = FetchByKey,
    )

    private val context = RequestContext(
        dataModels = mapOf(
            TestMarykModel.Meta.name to DataModelReference(TestMarykModel),
        ),
        dataModel = TestMarykModel
    )

    @Test
    fun orderedViewRefillRequiresDistinctRowsFromSurvivingLifetimes() {
        val otherKey = TestMarykModel.key("AAACKwEAAw")
        val row = AdditionUpdate(key, 6uL, 6uL, 0, false, testMarykModelObject).toRow()
        val events = listOf(
            OrderedKeysUpdate<TestMarykModel>(emptyList(), 9uL),
            RemovalUpdate(key, 5uL, HardDelete),
            RemovalUpdate(key, 2uL, HardDelete),
            RemovalUpdate(otherKey, 1uL, HardDelete),
        )
        fun materialize(view: InitialValuesUpdate<TestMarykModel>) = processUpdateResponse(
            UpdatesResponse(TestMarykModel, events, null, orderedView = view), emptyList(),
        )

        assertEquals(listOf(row), materialize(InitialValuesUpdate(9uL, listOf(row))))
        assertFailsWith<IllegalArgumentException> {
            materialize(InitialValuesUpdate(9uL, listOf(row.copy(firstVersion = 5uL))))
        }
        assertFailsWith<IllegalArgumentException> {
            materialize(InitialValuesUpdate(9uL, listOf(row, row)))
        }
    }

    @Test
    fun orderedViewSharesOnlyExactRowsAndPreservesRepeatedPositions() {
        val addition = AdditionUpdate(key, 1234uL, 1233uL, 0, false, testMarykModelObject)
        val shared = addition.toRow()
        val inline = shared.copy(lastVersion = 1235uL)
        val response = UpdatesResponse(
            TestMarykModel, listOf(OrderedKeysUpdate(listOf(key, key, key), 1235uL), addition), FetchByKey,
            orderedView = InitialValuesUpdate(1235uL, listOf(shared, inline, shared)),
        )
        checkProtoBufConversion(response, UpdatesResponse, { context })
        checkYamlConversion(response, UpdatesResponse, { context })
        val json = checkJsonConversion(response, UpdatesResponse, { context })
        assertContains(json, "sharedOrderedView")
        val positions = Regex(""""positions"\s*:\s*\[[^\]]*\]""")
        for (invalid in listOf("[1, 0, 2]", "[2, 0, 3]", "[2]", "[2, 0, 0]")) {
            val input = positions.replace(json, "\"positions\": $invalid")
            var offset = 0
            assertFailsWith<ParseException> {
                UpdatesResponse.Serializer.readJson(JsonReader { input.getOrNull(offset++) }, context).toDataObject()
            }
        }
    }

    @Test
    fun orderedViewPreservesDistinctFloatingPayloadBits() {
        for ((additionValue, snapshotValue) in distinctFloat64Fixtures) {
            val additionBits = additionValue.toRawBits()
            val snapshotBits = snapshotValue.toRawBits()
            assertNotEquals(additionBits, snapshotBits)
            val addition = AdditionUpdate(key, 1234uL, 1233uL, 0, false, TestMarykModel.create {
                double with additionValue
            })
            val snapshot = addition.toRow().copy(values = TestMarykModel.create {
                double with snapshotValue
            })
            val response = UpdatesResponse(
                TestMarykModel, listOf(OrderedKeysUpdate(listOf(key), 1234uL), addition), FetchByKey,
                orderedView = InitialValuesUpdate(1234uL, listOf(snapshot)),
            )
            checkProtoBufConversion(response, UpdatesResponse, { context }, checker = { converted, _ ->
                @Suppress("UNCHECKED_CAST")
                val typed = converted as UpdatesResponse<TestMarykModel>
                val decodedAddition = (typed.updates[1] as AdditionUpdate<TestMarykModel>).values
                assertEquals(additionBits, decodedAddition { double }?.toRawBits())
                assertEquals(snapshotBits, typed.orderedView!!.values.single().values { double }?.toRawBits())
            })
        }
    }

    @Test
    fun compactRowsHaveIndependentMutableValues() {
        val addition = AdditionUpdate(key, 1234uL, 1233uL, 0, false, TestMarykModel.create { string with "original" })
        val response = UpdatesResponse(
            TestMarykModel, listOf(OrderedKeysUpdate(listOf(key, key), 1234uL), addition), FetchByKey,
            orderedView = InitialValuesUpdate(1234uL, listOf(addition.toRow(), addition.toRow())),
        )
        checkProtoBufConversion(response, UpdatesResponse, { context }, checker = { converted, _ ->
            @Suppress("UNCHECKED_CAST")
            val typed = converted as UpdatesResponse<TestMarykModel>
            val rows = typed.orderedView!!.values
            rows[0].values.mutate { arrayOf(ValueItem(string.index, "edited cache")) }
            assertEquals("original", rows[1].values { string })
            val decodedAddition = (typed.updates[1] as AdditionUpdate<TestMarykModel>).values
            assertEquals("original", decodedAddition { string })
        })
    }

    @Test
    fun convertToProtoBufAndBack() {
        checkProtoBufConversion(updatesResponse, UpdatesResponse, { this.context })
    }

    @Test
    fun convertToJSONAndBack() {
        checkJsonConversion(updatesResponse, UpdatesResponse, { this.context })
    }

    @Test
    fun convertToYAMLAndBack() {
        expect(
            """
            dataModel: TestMarykModel
            updates:
            - !OrderedKeys
              keys: [AAACKwEAAg]
              version: 1234
            - !Addition
              key: AAACKwEAAg
              version: 1234
              firstVersion: 1233
              insertionIndex: 0
              isDeleted: false
              values:
                string: haas
                int: 4
                uint: 53
                double: 3.5555
                dateTime: 2017-12-05T12:40
                bool: true
                enum: V1(1)
            - !Change
              key: AAACKwEAAg
              version: 1235
              index: 4
              changes:
              - !Change
                string: ha 2
            - !Removal
              key: AAACKwEAAg
              version: 1236
              reason: SoftDelete
            dataFetchType: !Key

            """.trimIndent()
        ) {
            checkYamlConversion(updatesResponse, UpdatesResponse, { this.context })
        }
    }
}
