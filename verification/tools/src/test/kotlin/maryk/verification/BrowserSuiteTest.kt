package maryk.verification

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class BrowserSuiteTest {
    @Test
    fun methodIndexKeepsEveryResultWithinItsClass() {
        val failures = listOf(chrome, firefox.copy(passed = false), TestCase("jsBrowserTest.Sample", "case()", true))
        val other = TestCase("Other", "case()", true)
        val index = (failures + other).indexByMethod("jsBrowserTest")
        assertEquals(failures, index["Sample" to "case"])
        assertEquals(listOf(other), index["Other" to "case"])
    }

    private fun result(browser: String, method: String = "case", target: String = "js") =
        TestCase("Sample", "$method[$target, browser, $browser, Linux]", true)

    private val chrome = result("ChromeHeadless158")
    private val firefox = result("Firefox162")

    @Test
    fun equalTotalsCannotHideMissingOrDuplicatedMethods() {
        val baseline = listOf(chrome, result("ChromeHeadless158", "case[2]"), firefox)
        checkBrowserSuite("core", "jsBrowserTest", baseline + result("Firefox162", "case[2]"), true)
        for (different in listOf(firefox, firefox.copy(className = "Other"), result("Firefox162", "case[3]"))) {
            assertFailsWith<IllegalArgumentException> {
                checkBrowserSuite("core", "jsBrowserTest", baseline + different, true)
            }
        }
        assertFailsWith<IllegalArgumentException> {
            checkBrowserSuite("core", "jsBrowserTest", listOf(chrome, chrome, firefox), true)
        }
    }

    @Test
    fun missingBrowserOrDifferentOutcomeFails() {
        for (partial in listOf(emptyList(), listOf(firefox), listOf(chrome), listOf(chrome, firefox.copy(passed = false)))) {
            assertFailsWith<IllegalArgumentException> { checkBrowserSuite("core", "jsBrowserTest", partial, false) }
        }
    }

    @Test
    fun indexedDbChecksWebKitWhenRequestedAndKeepsTargetsSeparate() {
        val results = listOf(chrome, firefox)
        checkBrowserSuite("store/indexeddb", "jsBrowserTest", results, false)
        assertFailsWith<IllegalArgumentException> { checkBrowserSuite("store/indexeddb", "jsBrowserTest", results, true) }
        for (name in listOf("Safari27.2", "WebKit", "PlaywrightWebKit")) {
            checkBrowserSuite("store/indexeddb", "jsBrowserTest", results + result(name), true)
        }
        val wasm = listOf("Chrome", "Firefox", "Safari").map { result(it, target = "wasmJs") }
        checkBrowserSuite("store/indexeddb", "wasmJsBrowserTest", wasm, true)
        assertFailsWith<IllegalArgumentException> {
            checkBrowserSuite("store/indexeddb", "jsBrowserTest", results + wasm.last(), true)
        }
    }
}
