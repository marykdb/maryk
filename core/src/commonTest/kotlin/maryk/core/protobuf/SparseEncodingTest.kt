package maryk.core.protobuf

import maryk.core.models.RootDataModel
import maryk.core.models.serializers.DataModelSerializer
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.string
import maryk.core.properties.definitions.wrapper.AnyTypedDefinitionWrapper
import maryk.core.query.DefinitionsContext
import maryk.core.query.RequestContext
import maryk.core.values.ValueItem
import maryk.core.values.ValueItems
import maryk.core.values.Values
import maryk.lib.exceptions.ParseException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SparseEncodingTest {
    private object SkippingFirst : RootDataModel<SkippingFirst>() {
        val first by string(1u)
        val middle by string(3u)
        val last by string(7u)

        override fun iterator(): MutableIterator<AnyTypedDefinitionWrapper<Any>> =
            super.iterator().also { if (it.hasNext()) check(it.next().index == 1u) }
    }

    @Test
    fun partialRowsRespectAlreadyAdvancedIterators() {
        val row = Values(SkippingFirst, ValueItems(ValueItem(1u, "a"), ValueItem(7u, "b")))
        assertContentEquals(byteArrayOf(58, 1, 98), encode(row))
    }

    private object Ordered : RootDataModel<Ordered>() {
        val first by string(1u)
        val middle by string(3u)
        val last by string(7u)
    }

    private object Unordered : RootDataModel<Unordered>() {
        val last by string(7u)
        val middle by string(3u)
        val first by string(1u)
    }

    private object CustomOrder : RootDataModel<CustomOrder>() {
        val first by string(1u)
        val middle by string(3u)
        val last by string(7u)

        override fun iterator(): MutableIterator<AnyTypedDefinitionWrapper<Any>> =
            super.iterator().asSequence().toMutableList().apply { reverse() }.iterator()
    }

    private fun <M : RootDataModel<M>> encode(
        row: Values<M>,
        serializer: DataModelSerializer<Any, Values<M>, M, IsPropertyContext> = row.dataModel.Serializer
    ): ByteArray {
        val cache = WriteCache()
        val bytes = ByteArray(serializer.calculateProtoBufLength(row, cache))
        var offset = 0
        serializer.writeProtoBuf(row, cache, { bytes[offset++] = it })
        assertEquals(bytes.size, offset)
        return bytes
    }

    @Test
    fun partialRowsPreserveModelIterationOrder() {
        val items = ValueItems(ValueItem(1u, "a"), ValueItem(7u, "b"))
        val reversed = byteArrayOf(58, 1, 98, 10, 1, 97)
        assertContentEquals(byteArrayOf(10, 1, 97, 58, 1, 98), encode(Values(Ordered, items)))
        assertContentEquals(reversed, encode(Values(Unordered, items)))
        assertContentEquals(reversed, encode(Values(CustomOrder, items)))
    }

    @Test
    fun customSerializersStillVisitMissingFields() {
        val visited = mutableListOf<UInt>()
        val serializer = object : DataModelSerializer<Any, Values<Ordered>, Ordered, IsPropertyContext>(Ordered) {
            override fun protoBufLengthToAddForField(
                value: Any?, definition: AnyTypedDefinitionWrapper<Any>, cacher: WriteCacheWriter, context: IsPropertyContext?
            ): Int {
                visited += definition.index
                return super.protoBufLengthToAddForField(value, definition, cacher, context)
            }
        }
        encode(Values(Ordered, ValueItems(ValueItem(7u, "b"))), serializer)
        assertEquals(listOf(1u, 3u, 7u), visited)
    }

    @Test
    fun unknownFieldsStillRespectStrictEncoding() {
        val row = Values(Ordered, ValueItems(ValueItem(4u, "unknown")))
        assertContentEquals(byteArrayOf(), encode(row))
        val strict = RequestContext(DefinitionsContext(), Ordered).also { it.rejectUnknownProtoBufFields = true }
        assertFailsWith<ParseException> { Ordered.Serializer.calculateProtoBufLength(row, WriteCache(), strict) }
        assertFailsWith<ParseException> { Ordered.Serializer.writeProtoBuf(row, WriteCache(), {}, strict) }
    }
}
