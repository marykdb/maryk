package maryk.sql.syntax

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SqlParserErrorTest {
    @Test
    fun rejectsWritesUnsupportedClausesAndTrailingStatements() {
        listOf(
            "INSERT INTO users VALUES (1)",
            "UPDATE users SET active = TRUE",
            "DELETE FROM users",
            "SELECT 1; SELECT 2",
            "SELECT 1;;",
        ).forEach { sql ->
            assertFailsWith<SqlParseException>(sql) { SqlParser(sql).parse() }
        }
    }

    @Test
    fun rejectsMalformedExpressionsAndClauses() {
        listOf(
            "SELECT",
            "SELECT a,",
            "SELECT a IN ()",
            "SELECT a BETWEEN 1",
            "SELECT CASE WHEN a THEN 1",
            "SELECT CAST(a AS DECIMAL(2, 3, 4))",
            "SELECT 1abc",
            "SELECT 1.2value",
            "SELECT 1e2value",
            "SELECT .5value",
            "SELECT 'unterminated",
            "SELECT a /* unterminated",
            "SELECT 1 FROM",
            "SELECT 1 LIMIT -",
        ).forEach { sql ->
            assertFailsWith<SqlParseException>(sql) { SqlParser(sql).parse() }
        }
    }

    @Test
    fun reportsSourcePosition() {
        val error = assertFailsWith<SqlParseException> { SqlParser("SELECT 1 + )").parse() }

        assertEquals(11, error.position)
        assertContains(error.message.orEmpty(), "position")
    }

    @Test
    fun rejectsMissingSelectProjectionsAtTheFromKeyword() {
        for (statement in listOf("SELECT FROM users", "SELECT DISTINCT FROM users", "SELECT name, FROM users")) {
            val error = assertFailsWith<SqlParseException>(statement) { SqlParser(statement).parse() }
            assertEquals(statement.indexOf("FROM"), error.position)
        }
        val quoted = SqlParser("SELECT \"FROM\" FROM users").parse()
        assertTrue(quoted.select.isNotEmpty())
    }

    @Test
    fun enforcesTextTokenParameterAndDepthBudgets() {
        assertFailsWith<SqlParseException> { SqlParser("SELECT ${"x".repeat(65 * 1024)}").parse() }
        assertFailsWith<SqlParseException> { SqlParser("SELECT 1 + 2 + 3", maxTokens = 5).parse() }
        assertFailsWith<SqlParseException> { SqlParser("SELECT ?, ?", maxParameters = 1).parse() }
        assertFailsWith<SqlParseException> { SqlParser("SELECT (((1)))", maxDepth = 2).parse() }
        assertFailsWith<SqlParseException> { SqlParser("SELECT 1 + 2 + 3", maxDepth = 2).parse() }
    }

    @Test
    fun rejectsUnpairedSurrogates() {
        val high = charArrayOf(0xD800.toChar()).concatToString()
        val low = charArrayOf(0xDC00.toChar()).concatToString()

        assertEquals(0xD800, high.single().code)
        assertEquals(0xDC00, low.single().code)
        assertFailsWith<SqlParseException> { SqlParser("SELECT '$high'").parse() }
        assertFailsWith<SqlParseException> { SqlParser("SELECT '$low'").parse() }
        assertTrue(SqlParser("SELECT '${high + low}'").parse().select.isNotEmpty())
    }
}
