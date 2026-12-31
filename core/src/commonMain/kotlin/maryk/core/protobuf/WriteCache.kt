package maryk.core.protobuf

import maryk.core.properties.IsPropertyContext

/**
 * Cache to store calculated lengths and contexts in for later ProtoBuf writing phase
 */
class WriteCache : WriteCacheReader, WriteCacheWriter {
    private var lengths = EMPTY_LENGTHS
    private var size = 0
    private var external: MutableList<ByteLengthContainer>? = null
    private var lengthCacheIndex = 0

    private val contexts = mutableListOf<IsPropertyContext>()
    private var contextCacheIndex = 0

    override fun addLengthToCache(item: ByteLengthContainer) {
        // Public callers may fill the container after registering it. Preserve that live reference.
        val entries = external ?: mutableListOf<ByteLengthContainer>().also { external = it }
        val slot = reserveSlot()
        entries.add(item)
        lengths[slot] = -entries.size
    }

    internal fun reserveSlot(): Int {
        if (size == lengths.size) lengths = lengths.copyOf(if (size == 0) 8 else size * 2)
        return size++
    }

    internal fun finishSlot(slot: Int, length: Int) {
        require(length >= 0) { "Proto length cannot be negative: $length" }
        lengths[slot] = length
    }

    override fun <CX : IsPropertyContext> addContextToCache(item: CX) {
        contexts += item
    }

    override fun nextLengthFromCache(): Int {
        if (lengthCacheIndex >= size) throw IndexOutOfBoundsException("No cached length available")
        val length = lengths[lengthCacheIndex++]
        return if (length >= 0) length else external!![-length - 1].length
    }

    override fun nextContextFromCache() = contexts[contextCacheIndex++]
}

/** Sizing-only calculations retain neither lengths nor contexts and cannot be used for writing. */
object LengthOnlyWriteCache : WriteCacheWriter {
    override fun addLengthToCache(item: ByteLengthContainer) = Unit
    override fun <CX : IsPropertyContext> addContextToCache(item: CX) = Unit
}

/** Reserve a parent's slot before sizing children, unless no write will follow. */
internal fun WriteCacheWriter.reserveLength(): ByteLengthContainer? =
    if (this === LengthOnlyWriteCache) null else ByteLengthContainer().also { addLengthToCache(it) }

private val EMPTY_LENGTHS = IntArray(0)

/** Reserve the parent before sizing its children, even when they grow the backing array. */
internal inline fun WriteCacheWriter.cacheLength(calculate: () -> Int): Int {
    val cache = this as? WriteCache
    val slot = cache?.reserveSlot() ?: -1
    val container = if (cache == null) reserveLength() else null

    val length = calculate()
    if (cache != null) cache.finishSlot(slot, length) else container?.length = length
    return length
}

interface WriteCacheWriter {
    fun addLengthToCache(item: ByteLengthContainer)
    fun <CX : IsPropertyContext> addContextToCache(item: CX)
}

interface WriteCacheReader {
    fun nextLengthFromCache(): Int
    fun nextContextFromCache(): IsPropertyContext
}
