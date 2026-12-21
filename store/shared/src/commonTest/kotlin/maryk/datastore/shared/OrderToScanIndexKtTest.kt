package maryk.datastore.shared

import kotlinx.datetime.LocalDateTime
import maryk.core.exceptions.RequestException
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.processors.datastore.scanRange.createScanRange
import maryk.core.properties.definitions.decimal
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.definitions.index.Normalize
import maryk.core.properties.definitions.index.Reversed
import maryk.core.properties.definitions.index.Split
import maryk.core.properties.definitions.index.SplitOn
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.string
import maryk.core.properties.types.numeric.SInt32
import maryk.core.properties.types.toDecimal
import maryk.core.query.ValueRange
import maryk.core.query.filters.GreaterThan
import maryk.core.query.filters.LessThan
import maryk.core.query.filters.Range
import maryk.core.query.orders.Direction.ASC
import maryk.core.query.orders.Direction.DESC
import maryk.core.query.orders.Order.Companion.ascending
import maryk.core.query.orders.Order.Companion.descending
import maryk.core.query.orders.Orders
import maryk.core.query.orders.ascending
import maryk.core.query.orders.descending
import maryk.core.query.pairs.with
import maryk.datastore.shared.ScanType.IndexScan
import maryk.datastore.shared.ScanType.TableScan
import maryk.lib.extensions.compare.compareTo
import maryk.test.models.Option.V1
import maryk.test.models.TestMarykModel
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.expect

private object DescendingStorageModel : RootDataModel<DescendingStorageModel>(
    keyDefinition = { DescendingStorageModel.id.ref() },
    indexes = {
        DescendingStorageModel.run { listOf(Multiple(price.ref(), Reversed(quantity.ref())), price.ref()) }
    },
) {
    val id by number(1u, type = SInt32, final = true, reversedStorage = true)
    val price by decimal(2u, scale = 0u, reversedStorage = true)
    val quantity by number(3u, type = SInt32, reversedStorage = true)
}

private object TokenSuffixOrder : RootDataModel<TokenSuffixOrder>(indexes = {
    listOf(Multiple(TokenSuffixOrder.owner.ref(), Normalize(Split(TokenSuffixOrder.text.ref(), SplitOn.Whitespace))))
}) {
    val owner by string(1u)
    val text by string(2u)
}

class OrderToScanIndexKtTest {
    @Test
    fun rejectOrderedPrefixWhenOnlyIndexCanOmitTokenlessRows() {
        with(TokenSuffixOrder) {
            assertFailsWith<RequestException> { orderToScanType(owner.ref().ascending(), emptyList()) }
        }
    }

    private val multipleIndex = TestMarykModel.run {
        Multiple(
            Reversed(dateTime.ref()),
            enum.ref(),
            int.ref()
        )
    }

    @Test
    fun singlePropertyOrderCanFollowAnEqualityBoundPrefix() {
        TestMarykModel.run {
            val fixed = listOf(uint.ref() with 5u)
            expect(TableScan(ASC)) { orderToScanType(bool.ref().ascending(), fixed) }
            expect(TableScan(DESC)) { orderToScanType(Orders(bool.ref().descending()), fixed) }
            // The declared int index already serves this query. Its tie order
            // must not change when a preceding composite index also qualifies.
            expect(IndexScan(int.ref(), ASC)) {
                orderToScanType(int.ref().ascending(), listOf(
                    dateTime.ref() with LocalDateTime(2026, 1, 1, 0, 0),
                    enum.ref() with V1,
                ))
            }
        }
        DescendingStorageModel.run {
            val index = Meta.indexes!!.first()
            val fixed = listOf(price.ref() with 7.toDecimal())
            expect(IndexScan(index, ASC)) { orderToScanType(quantity.ref().ascending(), fixed) }
            expect(IndexScan(index, DESC)) { orderToScanType(Orders(quantity.ref().descending()), fixed) }
        }
    }

    @Test
    fun distinguishesPhysicalOrderFromReversedPropertyOrder() = DescendingStorageModel.run {
        val index = Meta.indexes!!.first()
        expect(TableScan(ASC)) { orderToScanType(ascending, emptyList()) }
        expect(TableScan(DESC)) { orderToScanType(id.ref().ascending(), emptyList()) }
        expect(IndexScan(index, DESC)) { orderToScanType(price.ref().ascending(), emptyList()) }
        expect(IndexScan(index, ASC)) {
            orderToScanType(Orders(price.ref().descending(), quantity.ref().ascending()), emptyList())
        }
        expect(IndexScan(index, DESC)) {
            orderToScanType(Orders(price.ref().ascending(), quantity.ref().descending()), emptyList())
        }
    }

    @Test
    fun primaryTieBreakRequiresEveryRemainingSecondaryPartToBeFixed() {
        TestMarykModel.run {
            val order = Orders(dateTime.ref().descending(), ascending)
            assertFailsWith<RequestException> { orderToScanType(order, emptyList()) }
            expect(IndexScan(multipleIndex, ASC)) {
                orderToScanType(order, listOf(enum.ref() with V1, int.ref() with 4))
            }
            expect(TableScan(ASC)) { orderToScanType(Orders(uint.ref().ascending(), ascending), emptyList()) }
        }
        DescendingStorageModel.run {
            // The first candidate has a varying quantity before its primary key. The scalar index is eligible.
            expect(IndexScan(price.ref(), DESC)) {
                orderToScanType(Orders(price.ref().ascending(), descending), emptyList())
            }
        }
    }

    @Test
    fun fixedMiddleComponentPreservesLogicalPriceAndPhysicalPrimaryTieBreak() = DescendingStorageModel.run {
        val requested = Orders(price.ref().ascending(), descending)
        val index = Meta.indexes!!.first()
        val plan = orderToScanType(requested, listOf(quantity.ref() with 7))
        expect(IndexScan(index, DESC)) { plan }

        val source = listOf(9 to 2, 4 to 2, 8 to -1, 2 to -1, 1 to 3, 7 to 2)
        val encoded = source.mapIndexed { indexOfRow, (idValue, amount) ->
            val values = create {
                id with idValue
                price with amount.toDecimal()
                quantity with if (indexOfRow == 5) 8 else 7
            }
            idValue to index.toStorageByteArrayForIndex(values, key(values).bytes)!!
        }
        // The id has reversed storage and the requested native key direction is descending.
        val expected = source.take(5).sortedWith(compareBy<Pair<Int, Int>> { it.second }.thenBy { it.first }).map { it.first }
        expect(expected) {
            encoded.take(5).sortedWith { left, right -> right.second compareTo left.second }.map { it.first }
        }
    }

    @Test
    fun reversedStorageRangesMatchLogicalValues() = DescendingStorageModel.run {
        val candidates = 1..5
        val idRef = id.ref()
        val keyRanges = createScanRange(GreaterThan(idRef with 2), null)
        expect(listOf(3, 4, 5)) {
            candidates.filter { n ->
                val bytes = key(create { id with n }).bytes
                keyRanges.ranges.any { !it.keyBeforeStart(bytes) && !it.keyOutOfRange(bytes) }
            }
        }
        val priceRef = price.ref()
        val amount = 3.toDecimal()
        for (index in listOf(priceRef, Reversed(priceRef))) {
            for ((filter, expected) in listOf(
                LessThan(priceRef with amount) to listOf(1, 2),
                Range(priceRef with ValueRange(2.toDecimal(), 4.toDecimal(), inclusiveTo = false)) to listOf(2, 3),
            )) {
                val ranges = index.createScanRange(filter, createScanRange(null, null))
                expect(expected) {
                    candidates.filter { n ->
                        val values = create { id with n; price with n.toDecimal() }
                        val row = index.toStorageByteArrayForIndex(values, key(values).bytes)!!
                        val size = price.definition.byteSize
                        ranges.ranges.any { !it.keyBeforeStart(row, length = size) && !it.keyOutOfRange(row, length = size) } &&
                            ranges.matchesPartials(row, length = size)
                    }
                }
            }
        }
    }

    @Test
    fun defaultOrderToTableScan() {
        expect(TableScan(direction = ASC)) { TestMarykModel.orderToScanType(ascending, emptyList()) }
        expect(TableScan(direction = DESC)) { TestMarykModel.orderToScanType(descending, emptyList()) }

        expect(TableScan(direction = ASC)) { TestMarykModel.orderToScanType(Orders(ascending), emptyList()) }
    }

    @Test
    fun intOrderToIndexScan() {
        expect(
            IndexScan(
                TestMarykModel.int.ref(),
                direction = ASC
            )
        ) {
            TestMarykModel.orderToScanType(
                TestMarykModel.int.ref().ascending(),
                emptyList()
            )
        }


        expect(
            IndexScan(
                TestMarykModel.int.ref(),
                direction = DESC
            )
        ) {
            TestMarykModel.orderToScanType(
                TestMarykModel.int.ref().descending(),
                emptyList()
            )
        }

        expect(
            IndexScan(
                TestMarykModel.int.ref(),
                direction = ASC
            )
        ) {
            TestMarykModel.orderToScanType(
                Orders(TestMarykModel.int.ref().ascending()),
                emptyList()
            )
        }


        expect(
            IndexScan(
                TestMarykModel.int.ref(),
                direction = ASC
            )
        ) {
            TestMarykModel.orderToScanType(
                Orders(TestMarykModel.int.ref().ascending(), ascending),
                emptyList()
            )
        }

    }

    @Test
    fun doubleOrderToIndexScan() {
        expect(
            IndexScan(
                Reversed(TestMarykModel.double.ref()),
                direction = DESC
            )
        ) {
            TestMarykModel.orderToScanType(
                TestMarykModel.double.ref().ascending(),
                emptyList()
            )
        }


        expect(
            IndexScan(
                Reversed(TestMarykModel.double.ref()),
                direction = ASC
            )
        ) {
            TestMarykModel.orderToScanType(
                TestMarykModel.double.ref().descending(),
                emptyList()
            )
        }
    }

    @Test
    fun dateTimeOrderToIndexScan() {
        expect(
            IndexScan(
                multipleIndex,
                direction = DESC
            )
        ) {

            TestMarykModel.orderToScanType(
                TestMarykModel.dateTime.ref().ascending(),
                emptyList()
            )
        }

        expect(
            IndexScan(
                multipleIndex,
                direction = ASC
            )
        ) {
            TestMarykModel.orderToScanType(
                TestMarykModel.dateTime.ref().descending(),
                emptyList()
            )
        }
    }

    @Test
    fun dateTimeEnumOrderToIndexScan() {
        expect(
            IndexScan(
                multipleIndex,
                direction = ASC
            )
        ) {
            TestMarykModel.orderToScanType(
                Orders(
                    TestMarykModel.dateTime.ref().descending(),
                    TestMarykModel.enum.ref().ascending()
                ),
                emptyList()
            )
        }

        expect(
            IndexScan(
                multipleIndex,
                direction = DESC
            )
        ) {
            TestMarykModel.orderToScanType(
                Orders(
                    TestMarykModel.dateTime.ref().ascending(),
                    TestMarykModel.enum.ref().descending()
                ),
                emptyList()
            )
        }
    }

    @Test
    fun dateTimeEnumIntOrderToIndexScan() {
        expect(
            IndexScan(
                multipleIndex,
                direction = ASC
            )
        ) {
            TestMarykModel.orderToScanType(
                Orders(
                    TestMarykModel.dateTime.ref().descending(),
                    TestMarykModel.enum.ref().ascending(),
                    TestMarykModel.int.ref().ascending()
                ),
                emptyList()
            )
        }

        expect(
            IndexScan(
                multipleIndex,
                direction = ASC
            )
        ) {
            TestMarykModel.orderToScanType(
                Orders(
                    TestMarykModel.dateTime.ref().descending(),
                    TestMarykModel.enum.ref().ascending(),
                    TestMarykModel.int.ref().ascending(),
                    ascending
                ),
                emptyList()
            )
        }


        expect(
            IndexScan(
                multipleIndex,
                direction = DESC
            )
        ) {
            TestMarykModel.orderToScanType(
                Orders(
                    TestMarykModel.dateTime.ref().ascending(),
                    TestMarykModel.enum.ref().descending(),
                    TestMarykModel.int.ref().descending()
                ),
                emptyList()
            )
        }

        expect(
            IndexScan(
                multipleIndex,
                direction = DESC
            )
        ) {
            TestMarykModel.orderToScanType(
                Orders(
                    TestMarykModel.dateTime.ref().ascending(),
                    TestMarykModel.enum.ref().descending(),
                    TestMarykModel.int.ref().descending(),
                    descending
                ),
                emptyList()
            )
        }
    }

    @Test
    fun dateTimeEnumIntOrderToIndexScanWithEqualPairs() {
        expect(
            IndexScan(
                multipleIndex,
                direction = ASC
            )
        ) {
            TestMarykModel.orderToScanType(
                Orders(
                    TestMarykModel.dateTime.ref().descending(),
                    TestMarykModel.int.ref().ascending()
                ),
                listOf(
                    TestMarykModel.enum.ref() with V1
                )
            )
        }


        expect(
            IndexScan(
                multipleIndex,
                direction = ASC
            )
        ) {
            TestMarykModel.orderToScanType(
                Orders(
                    TestMarykModel.dateTime.ref().descending(),
                    TestMarykModel.enum.ref().ascending(),
                    ascending
                ),
                listOf(
                    TestMarykModel.int.ref() with 4
                )
            )
        }


        expect(
            IndexScan(
                multipleIndex,
                direction = DESC
            )
        ) {
            TestMarykModel.orderToScanType(
                Orders(
                    TestMarykModel.enum.ref().descending(),
                    TestMarykModel.int.ref().descending()
                ),
                listOf(
                    TestMarykModel.dateTime.ref() with LocalDateTime(2018, 5, 4, 0, 0)
                )
            )
        }


        expect(
            IndexScan(
                multipleIndex,
                direction = ASC
            )
        ) {
            TestMarykModel.orderToScanType(
                Orders(
                    TestMarykModel.enum.ref().ascending(),
                    TestMarykModel.int.ref().ascending(),
                    ascending
                ),
                listOf(
                    TestMarykModel.dateTime.ref() with LocalDateTime(2018, 5, 4, 0, 0)
                )
            )
        }

    }

    @Test
    fun defaultOrdersToIndexScanWithEqualPairs() {
        expect(
            TableScan(
                direction = ASC
            )
        ) {
            TestMarykModel.orderToScanType(
                Orders(
                    TestMarykModel.uint.ref().ascending(),
                    TestMarykModel.bool.ref().ascending(),
                    TestMarykModel.enum.ref().ascending()
                ),
                emptyList()
            )
        }

        expect(
            TableScan(
                direction = DESC
            )
        ) {
            TestMarykModel.orderToScanType(
                Orders(
                    TestMarykModel.uint.ref().descending()
                ),
                emptyList()
            )
        }

        expect(
            TableScan(
                direction = ASC
            )
        ) {
            TestMarykModel.orderToScanType(
                Orders(
                    TestMarykModel.uint.ref().ascending(),
                    TestMarykModel.enum.ref().ascending()
                ),
                listOf(
                    TestMarykModel.bool.ref() with true
                )
            )
        }
    }

    @Test
    fun orderNoIndexFound() {
        assertFailsWith<RequestException> {
            TestMarykModel.orderToScanType(
                TestMarykModel.bool.ref().ascending(),
                emptyList()
            )
        }

        assertFailsWith<RequestException> {
            TestMarykModel.orderToScanType(
                Orders(
                    TestMarykModel.dateTime.ref().ascending(),
                    TestMarykModel.bool.ref().descending()
                ),
                emptyList()
            )
        }
    }

    @Test
    fun wrongTableOrder() {
        assertFailsWith<RequestException> {
            TestMarykModel.orderToScanType(
                Orders(TestMarykModel.int.ref().ascending(), descending),
                emptyList()
            )
        }

        assertFailsWith<RequestException> {
            TestMarykModel.orderToScanType(
                Orders(TestMarykModel.double.ref().descending(), descending),
                emptyList()
            )
        }

        assertFailsWith<RequestException> {
            TestMarykModel.orderToScanType(
                Orders(
                    TestMarykModel.dateTime.ref().ascending(),
                    TestMarykModel.enum.ref().ascending()
                ),
                emptyList()
            )
        }

        assertFailsWith<RequestException> {
            TestMarykModel.orderToScanType(
                Orders(
                    TestMarykModel.dateTime.ref().ascending(),
                    TestMarykModel.enum.ref().descending(),
                    TestMarykModel.int.ref().ascending()
                ),
                emptyList()
            )
        }

        assertFailsWith<RequestException> {
            TestMarykModel.orderToScanType(
                Orders(
                    TestMarykModel.dateTime.ref().ascending(),
                    TestMarykModel.enum.ref().descending(),
                    TestMarykModel.int.ref().descending(),
                    ascending
                ),
                emptyList()
            )
        }

        assertFailsWith<RequestException> {
            TestMarykModel.orderToScanType(
                Orders(
                    TestMarykModel.enum.ref().descending(),
                    TestMarykModel.int.ref().descending(),
                    ascending
                ),
                listOf(
                    TestMarykModel.dateTime.ref() with LocalDateTime(2018, 5, 4, 0, 0)
                )
            )
        }
    }
}
