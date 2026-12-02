package io.maryk.app.data

import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.definitions.index.Reversed
import maryk.core.properties.definitions.index.UUIDv7Key
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.orders.Direction
import maryk.datastore.shared.ScanType
import maryk.datastore.shared.orderToScanType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class BrowserSortTest {
    @Test
    fun primaryKeySortUsesTheCompleteGeneratedKey() {
        val option = browserSortOptions(SortRecord).first()
        assertEquals(listOf("number"), option.fieldPaths)
        val order = ScanQueryParser.parseOrder(SortRecord, option.orderTokens(descending = true))
        assertEquals(ScanType.TableScan(Direction.DESC), SortRecord.orderToScanType(order, emptyList()))
    }

    @Test
    fun mixedDirectionIndexSortReversesEachComponentTogether() {
        val option = browserSortOptions(SortRecord).single { it.label.startsWith("1 •") }
        assertEquals(listOf("group", "-rank"), option.orderTokens(descending = false))
        assertEquals(listOf("-group", "rank"), option.orderTokens(descending = true))

        listOf(false, true).forEach { descending ->
            val order = ScanQueryParser.parseOrder(SortRecord, option.orderTokens(descending))
            val result = assertIs<ScanType.IndexScan>(SortRecord.orderToScanType(order, emptyList()))
            assertEquals(SortRecord.Meta.indexes?.single(), result.index)
            assertEquals(if (descending) Direction.DESC else Direction.ASC, result.direction)
        }
    }
}

private object SortRecord : RootDataModel<SortRecord>(
    keyDefinition = { Multiple(UUIDv7Key, SortRecord.number.ref()) },
    indexes = { listOf(Multiple(SortRecord.group.ref(), Reversed(SortRecord.rank.ref()))) },
) {
    val number by number(1u, UInt32, final = true)
    val group by number(2u, UInt32)
    val rank by number(3u, UInt32)
}
