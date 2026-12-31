package maryk.core.protobuf

import maryk.core.properties.IsPropertyContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class WriteCacheTest {
    @Test
    fun nestedLengthsSurviveGrowthAndLateExternalUpdates() {
        val cache = WriteCache()
        val parent = ByteLengthContainer()
        cache.addLengthToCache(parent)
        val child = ByteLengthContainer()
        cache.cacheLength {
            cache.addLengthToCache(child)
            repeat(130) { n -> cache.cacheLength { n } }
            300
        }
        parent.length = 400
        assertEquals(400, cache.nextLengthFromCache())
        assertEquals(300, cache.nextLengthFromCache())
        child.length = 12
        assertEquals(12, cache.nextLengthFromCache())
        repeat(130) { n -> assertEquals(n, cache.nextLengthFromCache()) }
        assertFailsWith<IndexOutOfBoundsException> { cache.nextLengthFromCache() }
    }

    @Test
    fun customWriterReceivesParentsBeforeChildren() {
        val entries = mutableListOf<ByteLengthContainer>()
        val writer = object : WriteCacheWriter {
            override fun addLengthToCache(item: ByteLengthContainer) {
                assertEquals(-1, item.length)
                entries.add(item)
            }

            override fun <CX : IsPropertyContext> addContextToCache(item: CX) = error("Unexpected context")
        }
        val size = calculateKeyAndContentLength(WireType.LENGTH_DELIMITED, 1u, writer) {
            calculateKeyAndContentLength(WireType.LENGTH_DELIMITED, 2u, writer) { 128 }
        }
        assertEquals(134, size)
        assertEquals(listOf(131, 128), entries.map { it.length })
    }
}
