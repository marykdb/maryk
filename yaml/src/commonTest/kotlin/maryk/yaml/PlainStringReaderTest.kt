package maryk.yaml

import kotlin.test.Test

class PlainStringReaderTest {
    @Test
    fun plainWordsResemblingScalarsStayStrings() {
        for (word in listOf("Word", "nullish", "YesPlease", "NaN", "ABCD-12-01", "één", "٠١٢٣")) {
            createYamlReader(word).apply {
                assertValue(word)
                assertEndDocument()
            }
        }
    }

    @Test
    fun commentLineEndsPlainScalarInsteadOfFoldingIntoIt() {
        createYamlReader("first\n# comment\n second").apply {
            assertValue("first")
            assertInvalidYaml()
        }
        createYamlReader("k: first\n  # comment\n  second").apply {
            assertStartObject()
            assertFieldName("k")
            assertValue("first")
            assertEndObject()
            assertInvalidYaml()
        }
        createYamlReader("k: first\n  # comment\nnext: true").apply {
            assertStartObject()
            assertFieldName("k")
            assertValue("first")
            assertFieldName("next")
            assertValue(true)
            assertEndObject()
            assertEndDocument()
        }
    }

    @Test
    fun plainParagraphsKeepInternalBreaksOnly() {
        for (breakText in listOf("\n", "\r\n", "\r")) {
            val text = "one\n  two\n  \n   three\n\n\n   four\n\n  ".replace("\n", breakText)
            for (reader in listOf(YamlReader(text), createYamlReader(text))) {
                reader.assertValue("one two\nthree\n\nfour")
                reader.assertEndDocument()
            }
            createYamlReader("[$text]").apply {
                assertStartArray()
                assertValue("one two\nthree\n\nfour")
                assertEndArray()
                assertEndDocument()
            }
        }
    }

    @Test
    fun commentsEndScalarsWithoutConsumingTheFollowingField() {
        for (space in listOf(" ", "\t")) {
            val text = "items:\n- name: abc#123$space# first\n# second\n  id: !!str 123\nnext: true\n"
            createYamlReader(text).apply {
                assertStartObject()
                assertFieldName("items")
                assertStartArray()
                assertStartObject()
                assertFieldName("name")
                assertValue("abc#123")
                assertFieldName("id")
                assertValue("123")
                assertEndObject()
                assertEndArray()
                assertFieldName("next")
                assertValue(true)
                assertEndObject()
                assertEndDocument()
            }
        }
    }

    @Test
    fun readLongPlainString() {
        val value = "a".repeat(100_000)

        createYamlReader(value).apply {
            assertValue(value)
            assertEndDocument()
        }
    }

    @Test
    fun readPlainString() {
        createYamlReader("test").apply {
            assertValue("test")
            assertEndDocument()
        }
    }

    @Test
    fun readPlainStringWithHash() {
        createYamlReader("test#").apply {
            assertValue("test#")
            assertEndDocument()
        }
    }

    @Test
    fun readPlainStringWithComment() {
        createYamlReader("test # ignore this").apply {
            assertValue("test")
            assertEndDocument()
        }
    }

    @Test
    fun readPlainStringWithSameLineBreaks() {
        createYamlReader("""
            |  test
            |  test
        """.trimMargin()).apply {
            assertValue("test test")
            assertEndDocument()
        }
    }

    @Test
    fun readPlainStringWithWrongLineBreaks() {
        createYamlReader("""
            |  test
            | test
        """.trimMargin()).apply {
            assertValue("test")
            assertInvalidYaml()
        }
    }

    @Test
    fun readPlainStringWithLineBreaks() {
        createYamlReader("""
            |  test
            |   test
        """.trimMargin()).apply {
            assertValue("test test")
            assertEndDocument()
        }
    }

    @Test
    fun readPlainStringWithQuestionMark() {
        createYamlReader("?test").apply {
            assertValue("?test")
            assertEndDocument()
        }
    }

    @Test
    fun readPlainStringWithColon() {
        createYamlReader(":test").apply {
            assertValue(":test")
            assertEndDocument()
        }
    }

    @Test
    fun readPlainStringWithDash() {
        createYamlReader("-test").apply {
            assertValue("-test")
            assertEndDocument()
        }
    }

    @Test
    fun readPlainStringInArray() {
        createYamlReader("""
            - test1
            - test2
            - -test3
            - :test4
            - ?test5
        """.trimIndent()).apply {
            assertStartArray()
            assertValue("test1")
            assertValue("test2")
            assertValue("-test3")
            assertValue(":test4")
            assertValue("?test5")
            assertEndArray()
            assertEndDocument()
        }
    }
}
