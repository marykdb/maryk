package maryk.core.query.requests

import maryk.checkJsonConversion
import maryk.checkProtoBufConversion
import maryk.checkYamlConversion
import maryk.core.exceptions.RequestException
import maryk.core.models.DataModel
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.graph
import maryk.core.models.key
import maryk.core.models.definitions.DataModelDefinition
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.properties.definitions.embed
import maryk.core.properties.definitions.fixedBytes
import maryk.core.properties.definitions.map
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.set
import maryk.core.properties.definitions.string
import maryk.core.properties.definitions.index.AnyOf
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.definitions.index.ReferenceToMax
import maryk.core.properties.definitions.index.Split
import maryk.core.properties.definitions.index.SplitOn
import maryk.core.properties.definitions.index.UUIDv4Key
import maryk.core.properties.definitions.index.UUIDv7Key
import maryk.core.properties.graph.IsPropRefGraphNode
import maryk.core.properties.graph.graph
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.numeric.SInt32
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.filters.Equals
import maryk.core.query.orders.ascending
import maryk.core.query.pairs.with
import maryk.core.query.RequestContext
import maryk.test.models.Measurement
import maryk.test.models.SimpleMarykModel
import maryk.test.models.TestMarykModel
import maryk.test.requests.scanMaxRequest
import maryk.test.requests.scanOrdersRequest
import maryk.test.requests.scanRequest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.expect

private object CursorUuid4Model : RootDataModel<CursorUuid4Model>(
    name = "CursorLayoutModel",
    keyDefinition = { UUIDv4Key },
)

private object CursorUuid7Model : RootDataModel<CursorUuid7Model>(
    name = "CursorLayoutModel",
    keyDefinition = { UUIDv7Key },
)

private object CursorSameLayoutA : RootDataModel<CursorSameLayoutA>(
    name = "CursorSameLayoutModel",
    keyDefinition = { UUIDv4Key },
) {
    val label by string(index = 1u, maxSize = 20u, default = "first")
}

private object CursorSameLayoutB : RootDataModel<CursorSameLayoutB>(
    name = "CursorSameLayoutModel",
    keyDefinition = { UUIDv4Key },
) {
    val label by string(index = 1u, maxSize = 40u, default = "second")
}

private object CursorShortPeriod : RootDataModel<CursorShortPeriod>(
    name = "CursorPeriod",
    indexes = { listOf(ReferenceToMax(CursorShortPeriod.end.ref())) },
) {
    val end by number(1u, SInt32, required = false, maxValue = 30)
}

private object CursorLongPeriod : RootDataModel<CursorLongPeriod>(
    name = "CursorPeriod",
    indexes = { listOf(ReferenceToMax(CursorLongPeriod.end.ref())) },
) {
    val end by number(1u, SInt32, required = false, maxValue = 40)
}

private object CursorDeclarationOrderA : RootDataModel<CursorDeclarationOrderA>(
    name = "CursorDeclarationOrderModel",
    keyDefinition = { CursorDeclarationOrderA.identifier.ref() },
) {
    val identifier by fixedBytes(index = 1u, byteSize = 4, final = true)
    val label by string(index = 2u)
}

private object CursorDeclarationOrderB : RootDataModel<CursorDeclarationOrderB>(
    name = "CursorDeclarationOrderModel",
    keyDefinition = { CursorDeclarationOrderB.identifier.ref() },
) {
    val label by string(index = 2u)
    val identifier by fixedBytes(index = 1u, byteSize = 4, final = true)
}

private object CursorNestedSignedModel : DataModel<CursorNestedSignedModel>(
    meta = { DataModelDefinition(name = "CursorNestedModel") },
) {
    val value by number(index = 1u, type = SInt32)
}

private object CursorNestedUnsignedModel : DataModel<CursorNestedUnsignedModel>(
    meta = { DataModelDefinition(name = "CursorNestedModel") },
) {
    val value by number(index = 1u, type = UInt32)
}

private object CursorNestedIndexA : RootDataModel<CursorNestedIndexA>(
    name = "CursorNestedIndexModel",
    indexes = {
        listOf(CursorNestedIndexA.ref { nested { value } })
    },
) {
    val nested by embed(index = 1u, dataModel = { CursorNestedSignedModel })
}

private object CursorNestedIndexB : RootDataModel<CursorNestedIndexB>(
    name = "CursorNestedIndexModel",
    indexes = {
        listOf(CursorNestedIndexB.ref { nested { value } })
    },
) {
    val nested by embed(index = 1u, dataModel = { CursorNestedUnsignedModel })
}

private object CursorIndexOrderA : RootDataModel<CursorIndexOrderA>(
    name = "CursorIndexOrderModel",
    indexes = {
        listOf(
            CursorIndexOrderA.ref { first },
            CursorIndexOrderA.ref { second },
        )
    },
) {
    val first by number(index = 1u, type = SInt32)
    val second by string(index = 2u)
}

private object CursorIndexOrderB : RootDataModel<CursorIndexOrderB>(
    name = "CursorIndexOrderModel",
    indexes = {
        listOf(
            CursorIndexOrderB.ref { second },
            CursorIndexOrderB.ref { first },
        )
    },
) {
    val first by number(index = 1u, type = SInt32)
    val second by string(index = 2u)
}

private class DelegatingCursorModel(
    delegate: IsRootDataModel,
) : IsRootDataModel by delegate

private object CursorFanOutModel : RootDataModel<CursorFanOutModel>(
    indexes = {
        listOf(
            CursorFanOutModel.ref { setValues.any() },
            CursorFanOutModel.ref { mapValues.anyKey() },
        )
    },
) {
    val setValues by set(
        index = 1u,
        valueDefinition = StringDefinition(),
    )
    val mapValues by map(
        index = 2u,
        keyDefinition = StringDefinition(),
        valueDefinition = StringDefinition(),
    )
}

private object CursorAnyOfFanOutModel : RootDataModel<CursorAnyOfFanOutModel>(
    indexes = {
        listOf(
            AnyOf(
                CursorAnyOfFanOutModel.ref { setValues.any() },
                CursorAnyOfFanOutModel.ref { mapValues.anyKey() },
            )
        )
    },
) {
    val setValues by set(
        index = 1u,
        valueDefinition = StringDefinition(),
    )
    val mapValues by map(
        index = 2u,
        keyDefinition = StringDefinition(),
        valueDefinition = StringDefinition(),
    )
}

private object CursorFanOutLayoutA : RootDataModel<CursorFanOutLayoutA>(
    name = "CursorFanOutLayoutModel",
    indexes = { listOf(CursorFanOutLayoutA.ref { values.any() }) },
) {
    val values by set(
        index = 1u,
        valueDefinition = NumberDefinition(type = SInt32),
    )
}

private object CursorFanOutLayoutB : RootDataModel<CursorFanOutLayoutB>(
    name = "CursorFanOutLayoutModel",
    indexes = { listOf(CursorFanOutLayoutB.ref { values.any() }) },
) {
    val values by set(
        index = 1u,
        valueDefinition = NumberDefinition(type = UInt32),
    )
}

private object CursorPrefixModel : RootDataModel<CursorPrefixModel>(
    indexes = { listOf(CursorPrefixModel.owner.ref(), Multiple(CursorPrefixModel.owner.ref(), CursorPrefixModel.kind.ref())) }
) {
    val owner by string(1u)
    val kind by string(2u)
}

private object CursorTokenModel : RootDataModel<CursorTokenModel>(indexes = {
    listOf(
        Multiple(CursorTokenModel.owner.ref(), Split(CursorTokenModel.text.ref(), SplitOn.Whitespace)),
        CursorTokenModel.owner.ref(),
    )
}) {
    val owner by string(1u)
    val text by string(2u)
}

class ScanRequestTest {
    @Test
    fun rejectFormerTokenSuffixForOrderedPrefix() = with(CursorTokenModel) {
        val request = scan(order = owner.ref().ascending())
        // The old prefix match used (owner, Split(text)) even without a text filter.
        val previous = ScanCursor.Model.create {
            token with Bytes("TUtTQwIAEEN1cnNvclRva2VuTW9kZWzIQe5l67qCTJpnAO7lrnDKABAAAAAAAAAAAAAAAAAAAAAAAAAAHAD_YQAAAP9iAAAFBQAAAAAAAAAAAAAAAAAAAAA")
        }.toDataObject()
        assertFailsWith<RequestException> { request.copy(cursor = previous).resolveCursor() }
        Unit
    }

    @Test
    fun rejectFormerTokenBoundaryForWholeValueEquality() = with(CursorTokenModel) {
        val request = scan(where = Equals(owner.ref() with "a", text.ref() with "b"))
        // Generated before excluding split components, using the first index and an all-zero key.
        val previous = ScanCursor.Model.create {
            token with Bytes("TUtTQwIAEEN1cnNvclRva2VuTW9kZWwXifXr4yxl75pnAO7lrnDKABAAAAAAAAAAAAAAAAAAAAAAAAAAHAD_YQAAAP9iAAAFBQAAAAAAAAAAAAAAAAAAAAA")
        }.toDataObject()
        assertFailsWith<RequestException> { request.copy(cursor = previous).resolveCursor() }
        val key = key(ByteArray(16))
        val row = create { owner with "a"; text with "b" }
        val order = Meta.indexes!!.last().toStorageByteArraysForIndex(row, key.bytes).single()
        val current = request.createCursor(key, order)
        assertNotNull(request.copy(cursor = current).resolveCursor())
        Unit
    }

    @Test
    fun rejectShorterEqualityIndexBoundaryFrom0150() {
        // Generated with Maryk 0.15.0 for the same model, query and all-zero primary key.
        val request = CursorPrefixModel.scan(where = Equals(
            CursorPrefixModel.owner.ref() with "a",
            CursorPrefixModel.kind.ref() with "b",
        ))
        val oldIndex = ScanCursor.Model.create {
            token with Bytes("TUtTQwIAEUN1cnNvclByZWZpeE1vZGVsEW65vQzNMQdXxasfcIPXUQAQAAAAAAAAAAAAAAAAAAAAAAAAABYA_2EAAAUAAAAAAAAAAAAAAAAAAAAA")
        }.toDataObject()
        val oldTable = ScanCursor.Model.create {
            token with Bytes("TUtTQwIAEUN1cnNvclByZWZpeE1vZGVsEW65vQzNMQcPUraRCO0hbAAQAAAAAAAAAAAAAAAAAAAAAP____8")
        }.toDataObject()
        assertFailsWith<RequestException> { request.copy(cursor = oldIndex).resolveCursor() }
        assertNotNull(request.copy(cursor = oldTable).resolveCursor())
    }

    private val context = RequestContext(mapOf(
        SimpleMarykModel.Meta.name to DataModelReference(SimpleMarykModel)
    ))

    @Test
    fun submittedFlowRequestsOwnRootAndNestedProjectionLists() {
        val model = CursorNestedIndexA
        val expectedBranch = model.graph(model.nested) { listOf(value) }
        val children = expectedBranch.properties.toMutableList()
        val branches = mutableListOf<IsPropRefGraphNode<CursorNestedIndexA>>(expectedBranch.copy(properties = children))
        val expected = model.graph { listOf(expectedBranch) }
        val selected = expected.copy(properties = branches)
        val key = model.key(ByteArray(model.Meta.keyByteSize))
        val requests = listOf<IsFlowRequest<*, *>>(
            model.get(key, select = selected),
            model.getChanges(key, select = selected),
            model.getUpdates(key, select = selected),
            model.scan(select = selected),
            model.scanChanges(select = selected),
            model.scanUpdates(select = selected),
        ).map { it.copyWithOwnedQuery() }

        children.clear()
        assertEquals(List(requests.size) { expected }, requests.map { it.select })
        branches.clear()
        assertEquals(List(requests.size) { expected }, requests.map { it.select })
    }

    @Test
    fun rejectLimitAboveMaximum() {
        assertFailsWith<RequestException> {
            SimpleMarykModel.scan(limit = MAX_SCAN_LIMIT + 1u)
        }
    }

    @Test
    fun rejectZeroLimit() {
        assertFailsWith<RequestException> {
            SimpleMarykModel.scan(limit = 0u)
        }
    }

    @Test
    fun cursorRoundTripsAndIsBoundToQuery() {
        val base = scanMaxRequest.copy(startKey = null, includeStart = true)
        val key = SimpleMarykModel.key("Zk6m4QpZQegUg5s13JVYlQ")
        val orderKey = byteArrayOf(1, 2, 3, 4)
        val cursor = base.createCursor(key, orderKey)
        val request = base.copy(cursor = cursor)

        val continuation = assertNotNull(request.resolveCursor())
        assertContentEquals(key.bytes, continuation.key.bytes)
        assertContentEquals(orderKey, continuation.orderKey?.bytes)
        assertEquals(null, continuation.originalWindow)
        checkProtoBufConversion(request, ScanRequest, { this.context })
        checkJsonConversion(request, ScanRequest, { this.context })
        checkYamlConversion(request, ScanRequest, { this.context })

        assertFailsWith<RequestException> {
            request.copy(order = scanOrdersRequest.order).resolveCursor()
        }
        assertFailsWith<RequestException> {
            request.copy(startKey = key)
        }
    }

    @Test
    fun indexWindowRoundTripsAndRejectsMalformedBounds() {
        val key = SimpleMarykModel.key("Zk6m4QpZQegUg5s13JVYlQ")
        val base = scanMaxRequest.copy(startKey = key, includeStart = false)
        val orderKey = byteArrayOf(3, 4, 5)
        for (include in listOf(false, true)) {
            val window = IndexScanWindow(Bytes(byteArrayOf(1, 2, 3)), include)
            val cursor = base.createCursor(key, orderKey, window)
            val request = base.copy(startKey = null, includeStart = true, cursor = cursor)
            val decoded = assertNotNull(request.resolveCursor())
            assertContentEquals(orderKey, decoded.orderKey?.bytes)
            assertEquals(window, decoded.originalWindow)
            checkProtoBufConversion(request, ScanRequest, { this.context })
            checkJsonConversion(request, ScanRequest, { this.context })
            checkYamlConversion(request, ScanRequest, { this.context })

            val raw = cursor.token.bytes
            val flag = raw.size - window.orderKey.size - Int.SIZE_BYTES - 1
            for (invalid in listOf(raw.copyOf(raw.size - 1), raw + 0.toByte(), raw.copyOf().also { it[flag] = 2 })) {
                val malformed = ScanCursor.Model.create { token with Bytes(invalid) }.toDataObject()
                assertFailsWith<RequestException> { request.copy(cursor = malformed).resolveCursor() }
            }
        }
    }

    @Test
    fun releasedCursorsRespectTheScanPlannerRevision() {
        // Tokens produced by the released planner for scanRequest and scanMaxRequest.
        val tableCursor = ScanCursor.Model.create {
            token with Bytes("TUtTQwIAEFNpbXBsZU1hcnlrTW9kZWxK1Zd_rFiJD-WEMGuLZ_n4ABBmTqbhCllB6BSDmzXclViV_____w")
        }.toDataObject()
        val orderedCursor = ScanCursor.Model.create {
            token with Bytes("TUtTQwIAEFNpbXBsZU1hcnlrTW9kZWyNE-ZfUsyfEOWEMGuLZ_n4ABBmTqbhCllB6BSDmzXclViVAAAABAECAwQ")
        }.toDataObject()
        assertNotNull(scanRequest.copy(cursor = tableCursor).resolveCursor())
        assertFailsWith<RequestException> {
            scanMaxRequest.copy(cursor = orderedCursor, startKey = null).resolveCursor()
        }
    }

    @Test
    fun cursorIsRejectedWhenSameNamedModelKeyLayoutChanges() {
        val originalRequest = CursorUuid4Model.scan()
        val cursor = originalRequest.createCursor(
            CursorUuid4Model.key(ByteArray(CursorUuid4Model.Meta.keyByteSize)),
            orderKey = null,
        )
        val migratedRequest = CursorUuid7Model.scan(cursor = cursor)

        assertFailsWith<RequestException> {
            migratedRequest.resolveCursor()
        }
    }

    @Test
    fun cursorIsAcceptedAcrossIndependentModelsWithSameScanLayout() {
        val originalRequest = CursorSameLayoutA.scan()
        val key = CursorSameLayoutA.key(ByteArray(CursorSameLayoutA.Meta.keyByteSize))
        val cursor = originalRequest.createCursor(key, orderKey = null)
        val continuation = assertNotNull(CursorSameLayoutB.scan(cursor = cursor).resolveCursor())

        assertContentEquals(key.bytes, continuation.key.bytes)
    }

    @Test
    fun cursorIsAcceptedWhenUnrelatedPropertiesAreReordered() {
        val originalRequest = CursorDeclarationOrderA.scan()
        val key = CursorDeclarationOrderA.key(byteArrayOf(1, 2, 3, 4))
        val cursor = originalRequest.createCursor(key, orderKey = null)
        val continuation = assertNotNull(CursorDeclarationOrderB.scan(cursor = cursor).resolveCursor())

        assertContentEquals(key.bytes, continuation.key.bytes)
    }

    @Test
    fun cursorBindsFallbackIndexMaximum() {
        val request = CursorShortPeriod.scan()
        val key = CursorShortPeriod.key(ByteArray(CursorShortPeriod.Meta.keyByteSize))
        val cursor = request.createCursor(key, orderKey = null)
        assertEquals(key, assertNotNull(request.copy(cursor = cursor).resolveCursor()).key)
        assertFailsWith<RequestException> {
            CursorLongPeriod.scan(cursor = cursor).resolveCursor()
        }
    }

    @Test
    fun cursorIsRejectedWhenNestedSecondaryIndexLeafEncodingChanges() {
        val originalRequest = CursorNestedIndexA.scan()
        val cursor = originalRequest.createCursor(
            CursorNestedIndexA.key(ByteArray(CursorNestedIndexA.Meta.keyByteSize)),
            orderKey = byteArrayOf(1, 2, 3, 4),
        )

        assertFailsWith<RequestException> {
            CursorNestedIndexB.scan(cursor = cursor).resolveCursor()
        }
    }

    @Test
    fun cursorIsAcceptedWhenSecondaryIndexesAreReordered() {
        val originalRequest = CursorIndexOrderA.scan()
        val key = CursorIndexOrderA.key(ByteArray(CursorIndexOrderA.Meta.keyByteSize))
        val cursor = originalRequest.createCursor(key, orderKey = null)
        val continuation = assertNotNull(CursorIndexOrderB.scan(cursor = cursor).resolveCursor())

        assertContentEquals(key.bytes, continuation.key.bytes)
    }

    @Test
    fun indexCursorRejectsAReorderedChoiceOfEqualityIndexes() {
        val request = CursorIndexOrderA.scan(where = Equals(
            CursorIndexOrderA.ref { first } with 5, CursorIndexOrderA.ref { second } with "value"
        ))
        val key = CursorIndexOrderA.key(ByteArray(CursorIndexOrderA.Meta.keyByteSize))
        val values = CursorIndexOrderA.create {
            first with 5
            second with "value"
        }
        val index = CursorIndexOrderA.Meta.indexes!!.first()
        val cursor = request.createCursor(key, index.toStorageByteArraysForIndex(values, key.bytes).single())
        assertNotNull(request.copy(cursor = cursor).resolveCursor())
        assertFailsWith<RequestException> {
            CursorIndexOrderB.scan(where = Equals(
                CursorIndexOrderB.ref { first } with 5, CursorIndexOrderB.ref { second } with "value"
            ), cursor = cursor).resolveCursor()
        }
    }

    @Test
    fun cursorSupportsGenericRootDataModelImplementations() {
        val model = DelegatingCursorModel(CursorSameLayoutA)
        val request = model.scan()
        val key = model.key(ByteArray(model.Meta.keyByteSize))
        val cursor = request.createCursor(key, orderKey = null)
        val continuation = assertNotNull(request.copy(cursor = cursor).resolveCursor())

        assertContentEquals(key.bytes, continuation.key.bytes)
    }

    @Test
    fun cursorSupportsSetValueAndMapKeyFanOutIndexes() {
        val request = CursorFanOutModel.scan()
        val key = CursorFanOutModel.key(ByteArray(CursorFanOutModel.Meta.keyByteSize))
        val cursor = request.createCursor(key, orderKey = null)
        val continuation = assertNotNull(request.copy(cursor = cursor).resolveCursor())

        assertContentEquals(key.bytes, continuation.key.bytes)
    }

    @Test
    fun cursorSupportsFanOutReferencesInsideAnyOf() {
        val request = CursorAnyOfFanOutModel.scan()
        val key = CursorAnyOfFanOutModel.key(ByteArray(CursorAnyOfFanOutModel.Meta.keyByteSize))
        val cursor = request.createCursor(key, orderKey = null)
        val continuation = assertNotNull(request.copy(cursor = cursor).resolveCursor())

        assertContentEquals(key.bytes, continuation.key.bytes)
    }

    @Test
    fun cursorRejectsChangedSetFanOutValueEncoding() {
        val originalRequest = CursorFanOutLayoutA.scan()
        val cursor = originalRequest.createCursor(
            CursorFanOutLayoutA.key(ByteArray(CursorFanOutLayoutA.Meta.keyByteSize)),
            orderKey = null,
        )

        assertFailsWith<RequestException> {
            CursorFanOutLayoutB.scan(cursor = cursor).resolveCursor()
        }
    }

    @Test
    fun cursorSupportsMultiTypeReferenceInKeyLayout() {
        val request = Measurement.scan()
        val key = Measurement.key(ByteArray(Measurement.Meta.keyByteSize))
        val cursor = request.createCursor(key, orderKey = null)
        val continuation = assertNotNull(request.copy(cursor = cursor).resolveCursor())

        assertContentEquals(key.bytes, continuation.key.bytes)
    }

    @Test
    fun cursorSupportsMultiTypeReferenceInSecondaryIndexLayout() {
        val request = TestMarykModel.scan()
        val key = TestMarykModel.key(ByteArray(TestMarykModel.Meta.keyByteSize))
        val cursor = request.createCursor(key, orderKey = null)
        val continuation = assertNotNull(request.copy(cursor = cursor).resolveCursor())

        assertContentEquals(key.bytes, continuation.key.bytes)
    }

    @Test
    fun convertToProtoBufAndBack() {
        checkProtoBufConversion(scanRequest, ScanRequest, { this.context })
        checkProtoBufConversion(scanMaxRequest, ScanRequest, { this.context })
        checkProtoBufConversion(scanRequest.copy(allowTableScan = true), ScanRequest, { this.context })
    }

    @Test
    fun convertToJSONAndBack() {
        checkJsonConversion(scanRequest, ScanRequest, { this.context })
        checkJsonConversion(scanMaxRequest, ScanRequest, { this.context })
        checkJsonConversion(scanOrdersRequest, ScanRequest, { this.context })
        assertTrue(
            checkJsonConversion(scanRequest.copy(allowTableScan = true), ScanRequest, { this.context }).contains("allowTableScan")
        )
    }

    @Test
    fun convertToYAMLAndBack() {
        expect(
            """
            from: SimpleMarykModel
            filterSoftDeleted: true
            limit: 100
            includeStart: true
            allowTableScan: false

            """.trimIndent()
        ) {
            checkYamlConversion(scanRequest, ScanRequest, { this.context })
        }

        expect(
            """
            from: SimpleMarykModel
            startKey: Zk6m4QpZQegUg5s13JVYlQ
            select:
            - value
            where: !Exists value
            toVersion: 2345
            filterSoftDeleted: true
            aggregations:
              totalValues: !ValueCount
                of: value
            order: value
            limit: 200
            includeStart: false
            allowTableScan: false

            """.trimIndent()
        ) {
            checkYamlConversion(scanMaxRequest, ScanRequest, { this.context })
        }

        expect(
            """
            from: SimpleMarykModel
            startKey: Zk6m4QpZQegUg5s13JVYlQ
            select:
            - value
            filterSoftDeleted: true
            order:
            - value
            - !Desc value
            limit: 100
            includeStart: true
            allowTableScan: false

            """.trimIndent()
        ) {
            checkYamlConversion(scanOrdersRequest, ScanRequest, { this.context })
        }

        assertTrue(
            checkYamlConversion(scanRequest.copy(allowTableScan = true), ScanRequest, { this.context }).contains("allowTableScan: true")
        )
    }
}
