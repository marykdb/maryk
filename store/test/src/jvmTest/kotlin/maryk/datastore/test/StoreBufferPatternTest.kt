package maryk.datastore.test

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.jetbrains.kotlin.lexer.KotlinLexer
import org.jetbrains.kotlin.lexer.KtTokens

/** Review known eager read shapes even when a new path has no runtime fixture yet. */
class StoreBufferPatternTest {
    @Test
    fun productionReadersAvoidUnboundedIntermediates() {
        val root = File(requireNotNull(System.getProperty("maryk.store.test.sources")))
        val stores = File(root, "store")
        val sql = File(root, "sql")
        val modules = stores.listFiles().orEmpty().filter { it.name !in setOf("test", "benchmark") } + sql
        val sources = modules
            .flatMap { File(it, "src").listFiles().orEmpty().filter { dir -> dir.name.endsWith("Main") } }
            .flatMap { it.walkTopDown().filter { file -> file.extension == "kt" }.toList() }
        assertTrue(sources.any { it.startsWith(sql) })
        assertTrue(sources.any { it.startsWith(stores) })
        val failures = mutableListOf<String>()
        for (file in sources) {
            val source = file.readText()
            for ((offset, reason) in findings(source)) {
                val line = source.take(offset).count { it == '\n' } + 1
                val path = file.relativeTo(root).invariantSeparatorsPath
                val receiver = source.take(offset).filterNot(Char::isWhitespace)
                if (source.startsWith("sorted", offset) && reviewedSorts[path.removePrefix("store/")].orEmpty().any { receiver.endsWith(it.filterNot(Char::isWhitespace)) }) continue
                failures += "$path:$line $reason"
            }
        }
        assertTrue(failures.isEmpty(), failures.sorted().joinToString("\n"))
    }

    @Test
    fun detectsOldReadersAndEagerChainsAcrossLines() {
        assertEquals(1, findings("read(maxVersions = /* all */ UInt.MAX_VALUE)").size)
        assertEquals(1, findings("rows.toList()\n.take(pageSize)").size)
        assertEquals(1, findings("rows.sortedWith(compareBy(::rank)).takeLast(n)").size)
        assertEquals(1, findings("rows.sortedBy { it.rank }.take(1)").size)
        assertEquals(1, findings("""
            fun read() {
                val seen = mutableMapOf<Key, Row>()
                scanInBatches(targetLimit = UInt.MAX_VALUE) { k, v -> seen[k] = v }
                val active = mutableListOf<Row>()
                for (value in seen.values) { active += value }
                active.sortWith { a, b -> a.key.compareTo(b.key) }
                return active
            }
        """).size)
        assertEquals(emptyList(), findings("""
            // read(maxVersions = UInt.MAX_VALUE)
            val note = "rows.sorted().take(1)"
            scanInBatches(targetLimit = UInt.MAX_VALUE) { k, v -> emit(k, v) }
            return rows.take(n).toList()
        """))
    }

    private fun findings(source: String): List<Pair<Int, String>> {
        val lexer = KotlinLexer()
        lexer.start(source)
        val tokens = mutableListOf<String>()
        val offsets = mutableListOf<Int>()
        while (lexer.tokenType != null) {
            if (lexer.tokenType !in KtTokens.WHITE_SPACE_OR_COMMENT_BIT_SET && lexer.tokenType != KtTokens.REGULAR_STRING_PART) {
                tokens += lexer.tokenText
                offsets += lexer.tokenStart
            }
            lexer.advance()
        }
        fun matches(i: Int, vararg pattern: String) = pattern.indices.all { tokens.getOrNull(i + it) == pattern[it] }
        fun afterGroup(start: Int, open: String, close: String): Int {
            var depth = 0
            for (i in start until tokens.size) {
                if (tokens[i] == open) depth++
                if (tokens[i] == close && --depth == 0) return i + 1
            }
            return tokens.size
        }
        return buildList {
            for ((i, token) in tokens.withIndex()) {
                if ((token == "limit" || token == "maxVersions") && matches(i + 1, "=", "UInt", ".", "MAX_VALUE")) {
                    add(offsets[i] to "Unlimited read. Forward the request limit or use bounded cursor batches.")
                }
                if (token in eager && tokens.getOrNull(i - 1) == ".") {
                    val end = when (tokens.getOrNull(i + 1)) {
                        "(" -> afterGroup(i + 1, "(", ")")
                        "{" -> afterGroup(i + 1, "{", "}")
                        else -> continue
                    }
                    if (matches(end, ".", "take", "(") || matches(end, ".", "takeLast", "(")) {
                        add(offsets[i] to "Materialization before truncation. Bound the input or retain a window.")
                    }
                }
                if (token != "scanInBatches" || tokens.getOrNull(i + 1) != "(") continue
                val body = afterGroup(i + 1, "(", ")")
                if (tokens.getOrNull(body) != "{" || (i until body).none { matches(it, "targetLimit", "=", "UInt", ".", "MAX_VALUE") }) continue
                val end = afterGroup(body, "{", "}")
                val accumulates = (body until end).any {
                    matches(it, "]", "=") || tokens[it] == "+=" || matches(it, ".", "add", "(") || matches(it, ".", "put", "(")
                }
                if (!accumulates) continue
                var cursor = end
                while (cursor < tokens.size && tokens[cursor] != "}" && tokens[cursor] != "fun") {
                    if (tokens[cursor] in sorts) {
                        add(offsets[i] to "Unlimited batch accumulation before sorting.")
                        break
                    }
                    cursor = if (tokens[cursor] == "{") afterGroup(cursor, "{", "}") else cursor + 1
                }
            }
        }
    }

    private val sorts = setOf("sort", "sortWith", "sortBy", "sorted", "sortedBy", "sortedByDescending", "sortedWith")
    private val eager = sorts + setOf("toList", "toMutableList", "distinct", "reversed")

    private val reviewedSorts = mapOf(
        // offer trims at twice the limit and merge adds a single live page.
        "shared/src/commonMain/kotlin/maryk/datastore/shared/HardDeleteScanWindow.kt" to listOf(
            "val kept = deletions.keys.", "val selected = live.union(deletions.keys).",
        ),
        // Both candidate lists have already been limited before the union.
        "indexeddb/src/commonMain/kotlin/maryk/datastore/indexeddb/processors/processScanUpdatesRequest.kt" to
            listOf("val selectedKeys = rowsByKey.keys.union(deletionsByKey.keys)."),
        // readSoftDeleteStates stops at maxVersions and merges with the requested changes.
        "foundationdb/src/commonMain/kotlin/maryk/datastore/foundationdb/processors/softDeleteChangeFallback.kt" to
            listOf("val selectedStates = statesByVersion.entries."),
    )
}
