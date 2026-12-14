package maryk.sql

import maryk.core.properties.types.Decimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SqlSemanticsTest {
    @Test
    fun signedAndUnsignedComparisonsAndGroupingAgreeWithExactDecimals() {
        val numbers = listOf(
            SqlValue.Int64(Long.MIN_VALUE), SqlValue.Int64(-1), SqlValue.Int64(0), SqlValue.UInt64(0u),
            SqlValue.UInt64(1u), SqlValue.Int64(Long.MAX_VALUE), SqlValue.UInt64(Long.MAX_VALUE.toULong()),
            SqlValue.UInt64(Long.MAX_VALUE.toULong() + 1u), SqlValue.UInt64(ULong.MAX_VALUE),
        )
        for (left in numbers) for (right in numbers) {
            val exactLeft = SqlValue.Exact(Decimal.parse(left.display() + ".00"))
            val exactRight = SqlValue.Exact(Decimal.parse(right.display() + ".0"))
            val comparison = sqlCompare(exactLeft, exactRight)!!
            assertEquals(comparison, sqlCompare(left, right), "$left vs $right")
            assertEquals(sqlKey(exactLeft), sqlKey(left))
            assertEquals(comparison == 0, sqlKey(left) == sqlKey(right))
        }
    }

    @Test
    fun nullUsesThreeValuedTruthTables() {
        val t = SqlValue.Bool(true)
        val f = SqlValue.Bool(false)
        val n = SqlValue.Null
        assertEquals(n, sqlAnd(t, n))
        assertEquals(f, sqlAnd(f, n))
        assertEquals(t, sqlOr(t, n))
        assertEquals(n, sqlOr(f, n))
        assertEquals(n, sqlNot(n))
        assertNull(sqlCompare(n, n))
        assertFailsWith<SqlException> { sqlAnd(SqlValue.Int64(1), t) }
    }

    @Test
    fun numericEqualityAndGroupingRemainExact() {
        val large = SqlValue.UInt64(ULong.MAX_VALUE)
        assertTrue(sqlCompare(large, SqlValue.Int64(Long.MAX_VALUE))!! > 0)
        val one = SqlValue.Int64(1)
        val scaled = SqlValue.Exact(Decimal.parse("1.000"))
        assertEquals(0, sqlCompare(one, scaled))
        assertEquals(sqlKey(one), sqlKey(scaled))
        assertEquals(sqlKey(SqlValue.Exact(Decimal.parse("-0.00"))), sqlKey(SqlValue.UInt64(0u)))
        assertFailsWith<SqlException> { sqlCompare(SqlValue.Text("1"), one) }
    }
}
