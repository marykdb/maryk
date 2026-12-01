package maryk.core.query.requests

import maryk.checkJsonConversion
import maryk.checkProtoBufConversion
import maryk.checkYamlConversion
import maryk.core.aggregations.Aggregations
import maryk.core.aggregations.IsAggregationRequest
import maryk.core.aggregations.bucket.DateHistogram
import maryk.core.aggregations.bucket.EnumValues
import maryk.core.aggregations.bucket.Types
import maryk.core.aggregations.metric.ValueCount
import maryk.core.exceptions.RequestException
import maryk.core.models.graph
import maryk.core.models.key
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.properties.graph.IsPropRefGraphNode
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.types.DateUnit
import maryk.core.query.RequestContext
import maryk.core.query.filters.Exists
import maryk.core.yaml.MarykYamlReader
import maryk.test.models.SimpleMarykModel
import maryk.test.models.TestMarykModel
import maryk.test.requests.getMaxRequest
import maryk.test.requests.getRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.expect

class GetRequestTest {
    @Test
    fun reusesOwnedPointInputsAndStillSnapshotsCallerLists() {
        val model = SimpleMarykModel
        val key = getRequest.keys.first()
        val projection = model.graph { listOf(value) }
        val point = model.get(key, select = projection)
        assertSame(point, point.copyWithOwnedFetch())

        val keys = mutableListOf(key)
        val nodes = mutableListOf<IsPropRefGraphNode<SimpleMarykModel>>(model.value)
        val callerRequest = GetRequest(
            dataModel = model,
            keys = keys,
            select = RootPropRefGraph(nodes),
            where = null,
            toVersion = null,
            filterSoftDeleted = true,
        )
        val owned = callerRequest.copyWithOwnedFetch()
        keys.clear()
        nodes.clear()
        assertEquals(point, owned)
    }

    @Test
    fun queuedReadsKeepTheirNamedAndNestedAggregations() {
        val model = TestMarykModel
        val count = ValueCount(model.ref { int })
        val children = mutableMapOf<String, IsAggregationRequest<*, *, *>>("count" to count)
        val tree = Aggregations(children)
        val named = mutableMapOf<String, IsAggregationRequest<*, *, *>>(
            "day" to DateHistogram(model.ref { dateTime }, DateUnit.Days, tree),
            "enum" to EnumValues(model.ref { enum }, tree),
            "type" to Types(model.ref { multi.type }, tree),
        )
        val input = Aggregations(named)
        val key = model.key(ByteArray(model.Meta.keyByteSize))
        val copiedGet = model.get(key, aggregations = input).copyWithOwnedFetch()
        val copiedScan = model.scan(allowTableScan = true, aggregations = input).copyWithOwnedFetch()

        children.clear()
        named.clear()

        val expectedChildren = Aggregations("count" to count)
        val expected = Aggregations(
            "day" to DateHistogram(model.ref { dateTime }, DateUnit.Days, expectedChildren),
            "enum" to EnumValues(model.ref { enum }, expectedChildren),
            "type" to Types(model.ref { multi.type }, expectedChildren),
        )
        assertEquals(expected, copiedGet.aggregations)
        assertEquals(expected, copiedScan.aggregations)
    }

    @Test
    fun rejectsCyclicAggregationRequests() {
        val named = mutableMapOf<String, IsAggregationRequest<*, *, *>>()
        val aggregations = Aggregations(named)
        named["cycle"] = DateHistogram(TestMarykModel.ref { dateTime }, DateUnit.Days, aggregations)
        val request = TestMarykModel.scan(allowTableScan = true, aggregations = aggregations)

        assertFailsWith<RequestException> { request.copyWithOwnedFetch() }
        assertFailsWith<RequestException> { request.validateRequestReferences() }
    }

    @Test
    fun preservesEmptyProjectionAcrossTransport() {
        val request = SimpleMarykModel.get(
            getRequest.keys.first(),
            select = SimpleMarykModel.graph { emptyList() },
        )
        checkProtoBufConversion(request, GetRequest, { RequestContext(mapOf(SimpleMarykModel.Meta.name to DataModelReference(SimpleMarykModel))) })
        checkJsonConversion(request, GetRequest, { context })
        checkYamlConversion(request, GetRequest, { context })
    }

    private val context = RequestContext(mapOf(
        SimpleMarykModel.Meta.name to DataModelReference(SimpleMarykModel)
    ))

    @Test
    fun rejectTooManyKeys() {
        assertFailsWith<RequestException> {
            GetRequest(
                dataModel = SimpleMarykModel,
                keys = List((MAX_REQUEST_BATCH_SIZE + 1u).toInt()) { getRequest.keys.first() },
                where = null,
                toVersion = null,
                filterSoftDeleted = true
            )
        }
    }

    @Test
    fun createAsMap() {
        expect(getRequest) {
            GetRequest.create(context) {
                from with SimpleMarykModel
                keys with listOf(getRequest.keys[0], getRequest.keys[1])
            }.toDataObject()
        }
    }

    @Test
    fun createAsMaxMap() {
        expect(getMaxRequest) {
            GetRequest.create(context) {
                from with SimpleMarykModel
                keys with listOf(getMaxRequest.keys[0], getMaxRequest.keys[1])
                where with Exists(SimpleMarykModel.ref { value })
                toVersion with 333uL
                filterSoftDeleted with true
                select with SimpleMarykModel.graph {
                    listOf(value)
                }
                aggregations with Aggregations(
                    namedAggregations = mapOf(
                        "totalValues" to ValueCount(SimpleMarykModel.ref { value })
                    )
                )
            }.toDataObject()
        }
    }

    @Test
    fun convertToProtoBufAndBack() {
        checkProtoBufConversion(getRequest, GetRequest, { this.context })
        checkProtoBufConversion(getMaxRequest, GetRequest, { this.context })
    }

    @Test
    fun convertToJSONAndBack() {
        checkJsonConversion(getRequest, GetRequest, { this.context })
        checkJsonConversion(getMaxRequest, GetRequest, { this.context })
    }

    @Test
    fun convertToYAMLAndBack() {
        expect(
            """
            from: SimpleMarykModel
            keys: [dR9gVdRcSPw2molM1AiOng, Vc4WgX_mQHYCSEoLtfLSUQ]
            filterSoftDeleted: true

            """.trimIndent()
        ) {
            checkYamlConversion(getRequest, GetRequest, { this.context })
        }

        expect(
            """
            from: SimpleMarykModel
            keys: [dR9gVdRcSPw2molM1AiOng, Vc4WgX_mQHYCSEoLtfLSUQ]
            select:
            - value
            where: !Exists value
            toVersion: 333
            filterSoftDeleted: true
            aggregations:
              totalValues: !ValueCount
                of: value

            """.trimIndent()
        ) {
            checkYamlConversion(getMaxRequest, GetRequest, { this.context })
        }
    }

    @Test
    fun convertBasicDefinitionFromYAML() {
        val simpleYaml = """
        from: SimpleMarykModel
        keys: [dR9gVdRcSPw2molM1AiOng, Vc4WgX_mQHYCSEoLtfLSUQ]
        where:
        select:
        - value

        """.trimIndent()

        var index = 0

        val reader = MarykYamlReader {
            simpleYaml.getOrNull(index++)
        }

        GetRequest.Serializer.readJson(reader, this.context)
            .toDataObject()
            .apply {
                expect(SimpleMarykModel) { dataModel }
                expect(null) { where }
            }
    }
}
