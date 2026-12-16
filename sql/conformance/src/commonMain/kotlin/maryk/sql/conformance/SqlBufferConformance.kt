package maryk.sql.conformance

import kotlinx.coroutines.flow.toList
import maryk.sql.MarykSql
import maryk.sql.SqlValue
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Runs against the same seven rows on every SQL adapter before any writes change them. */
internal suspend fun assertSqlBufferBounds(sql: MarykSql) {
    // Sorting these narrow results can reuse the space of completed groups and frames.
    for (query in listOf(
        "SELECT id, COUNT(*) FROM items GROUP BY id",
        "SELECT id, CASE WHEN COUNT(*) > 0 THEN MAX(id) END FROM items GROUP BY id",
        "SELECT id, ROW_NUMBER() OVER (ORDER BY id) FROM items",
        "SELECT id, LAG(category) OVER (ORDER BY id), LEAD(id) OVER (ORDER BY id) FROM items",
    )) {
        val direct = sql.prepare(query).execute()
        val expected = direct.rows.toList().map { it.values }
        assertEquals(7, expected.size)
        val sorted = sql.prepare("$query ORDER BY id DESC").execute()
        assertEquals(expected.reversed(), sorted.rows.toList().map { it.values }, query)
        // A group can still be active while its first output row is reserved.
        assertTrue(sorted.awaitCompletion().peakBufferedBytes <= direct.awaitCompletion().peakBufferedBytes + 256, query)
    }
    for (offset in listOf(0, 2, 4)) {
        val execution = sql.prepare("SELECT id FROM items LIMIT 1 OFFSET $offset").execute()
        assertEquals(SqlValue.UInt64(offset.toULong() + 1uL), execution.rows.toList().single()[0])
        assertEquals(offset + 1L, execution.awaitCompletion().fetchedRows)
        val exists = sql.prepare("SELECT EXISTS (SELECT id FROM items OFFSET $offset)").execute()
        assertEquals(SqlValue.Bool(true), exists.rows.toList().single()[0])
        assertEquals(offset + 1L, exists.awaitCompletion().fetchedRows)
    }
    // Vary the physical plan without adding a detector for each operator combination.
    // The logical input grows, but its two categories and the requested prefix stay fixed.
    val input = "FROM items WHERE id <= ?"
    sql.checkGrowth("SELECT COUNT(*) FROM items a JOIN (VALUES (1), (2)) b ON a.id = b.column1 WHERE a.id <= ?", 1)
    sql.checkGrowth("SELECT COUNT(*) FROM items a WHERE a.id <= ? AND EXISTS (SELECT 1 FROM items b WHERE b.id = a.id)", 1)
    sql.checkGrowth("WITH t AS (SELECT DISTINCT category $input) SELECT COUNT(*) FROM t a CROSS JOIN t b", 1)
    sql.checkGrowth("SELECT ROW_NUMBER() OVER (ORDER BY category) FROM (SELECT DISTINCT category $input) d", 2)
    for (source in listOf(input, "FROM (SELECT id, category $input) d")) {
        for (distinct in listOf("", "DISTINCT ")) for (direction in listOf("ASC", "DESC")) {
            sql.checkGrowth("SELECT ${distinct}id + 1 AS score $source ORDER BY score $direction LIMIT 2", 2)
        }
        sql.checkGrowth("SELECT DISTINCT category $source", 2)
        sql.checkGrowth("SELECT category, COUNT(*) $source GROUP BY category", 2)
        sql.checkGrowth("SELECT COUNT(*) $source", 1)
        sql.checkGrowth("SELECT COUNT(DISTINCT category) $source", 1)
        sql.checkGrowth("SELECT 'even' IN (SELECT category $source)", 1)
        sql.checkGrowth("SELECT 'missing' NOT IN (SELECT category $source)", 1)
        sql.checkGrowth("SELECT (SELECT COUNT(*) $source)", 1)
        sql.checkGrowth("SELECT category $source UNION SELECT 'even'", 2)
        sql.checkGrowth("SELECT COUNT(*) FROM (SELECT category $source UNION ALL SELECT 'even') u", 1)
        for (operator in listOf("INTERSECT", "EXCEPT")) for (suffix in listOf("", " ALL")) {
            val statement = "SELECT id FROM items WHERE id = 1 $operator$suffix SELECT id $source"
            sql.checkGrowth(statement, if (operator == "INTERSECT") 1 else 0, verifyFirstId = true)
        }
    }
}

private suspend fun MarykSql.checkGrowth(statement: String, expectedRows: Int, verifyFirstId: Boolean = false) {
    val plan = prepare(statement)
    suspend fun peak(n: ULong): Long {
        val execution = plan.execute(listOf(SqlValue.UInt64(n)))
        val rows = execution.rows.toList()
        val summary = execution.awaitCompletion()
        assertTrue(summary.fetchedRows >= n.toLong(), statement)
        assertEquals(expectedRows, rows.size, statement)
        if (verifyFirstId && rows.isNotEmpty()) assertEquals(SqlValue.UInt64(1uL), rows.single()[0], statement)
        return summary.peakBufferedBytes
    }
    assertEquals(peak(2uL), peak(7uL), statement)
}
