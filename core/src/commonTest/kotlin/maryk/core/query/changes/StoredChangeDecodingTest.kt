package maryk.core.query.changes

import maryk.core.exceptions.DefNotFoundException
import maryk.core.extensions.bytes.writeVarBytes
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.string
import maryk.core.protobuf.ProtoBuf
import maryk.core.protobuf.WireType.LENGTH_DELIMITED
import maryk.core.protobuf.WireType.VAR_INT
import maryk.core.protobuf.WriteCache
import maryk.core.query.RequestContext
import maryk.core.query.pairs.with
import maryk.lib.exceptions.ParseException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

private object FormerFields : RootDataModel<FormerFields>() {
    val before by string(1u)
    val retired by list(2u, valueDefinition = StringDefinition())
    val after by list(3u, valueDefinition = StringDefinition())
    val unknown by string(4u, required = false)
}

private object CurrentFields : RootDataModel<CurrentFields>(
    reservedIndices = listOf(2u),
    reservedNames = listOf("retired"),
) {
    val before by string(1u)
    val after by list(3u, valueDefinition = StringDefinition())
}

class StoredChangeDecodingTest {
    private val keyBytes = ByteArray(FormerFields.Meta.keyByteSize)
    private fun context(model: IsRootDataModel) = RequestContext(emptyMap(), dataModel = model)

    @Test
    fun replayKeepsBothNeighborsAndAnEmptyRevision() {
        val payload = encode(listOf(
            VersionedChanges(10uL, listOf(ObjectCreate, Change(
                FormerFields.before.ref() with "before",
                FormerFields.retired.ref() with listOf("old"),
                FormerFields.after.ref() with listOf("after"),
            ))),
            VersionedChanges(11uL, listOf(ListChange(
                FormerFields.retired.ref().change(addValuesToEnd = listOf("drop")),
                FormerFields.after.ref().change(addValuesToEnd = listOf("keep")),
            ))),
            VersionedChanges(12uL, listOf(ListChange(FormerFields.retired.ref().change(addValuesToEnd = listOf("drop"))))),
        ))
        val currentContext = context(CurrentFields)
        val decoded = CurrentFields.decodeStoredChange(payload, currentContext)
        assertContentEquals(keyBytes, decoded.key.bytes)
        assertEquals(listOf(
            VersionedChanges(10uL, listOf(ObjectCreate, Change(
                CurrentFields.before.ref() with "before",
                CurrentFields.after.ref() with listOf("after"),
            ))),
            VersionedChanges(11uL, listOf(ListChange(CurrentFields.after.ref().change(addValuesToEnd = listOf("keep"))))),
            VersionedChanges(12uL, emptyList()),
        ), decoded.changes)

        var offset = 0
        assertFailsWith<DefNotFoundException> {
            DataObjectVersionedChange.Serializer.readProtoBuf(payload.size, { payload[offset++] }, currentContext)
        }
    }

    @Test
    fun unknownUnreservedReferenceStillFails() {
        val payload = encode(listOf(VersionedChanges(10uL, listOf(
            Change(FormerFields.retired.ref() with listOf("drop"), FormerFields.unknown.ref() with "invalid"),
        ))))
        assertFailsWith<DefNotFoundException> {
            CurrentFields.decodeStoredChange(payload, context(CurrentFields))
        }
    }

    @Test
    fun skippedPairStillRequiresCompleteFieldsAndASingleReference() {
        val retired = field(1u, byteArrayOf(2))
        val live = field(1u, byteArrayOf(1))
        for (malformed in listOf(retired + live, retired + byteArrayOf(18, 5, 1))) {
            val version = buildList<Byte> {
                ProtoBuf.writeKey(1u, VAR_INT, ::add)
                10uL.writeVarBytes(::add)
            }.toByteArray()
            val changes = field(2u, field(ChangeType.Change.index, field(1u, malformed)))
            val payload = field(1u, keyBytes) + field(3u, version + changes)
            assertFailsWith<ParseException> {
                CurrentFields.decodeStoredChange(payload, context(CurrentFields))
            }
        }
    }

    private fun encode(revisions: List<VersionedChanges>): ByteArray {
        val value = DataObjectVersionedChange(FormerFields.key(keyBytes), changes = revisions)
        val context = context(FormerFields)
        val cache = WriteCache()
        val serializer = DataObjectVersionedChange.Serializer
        val bytes = ByteArray(serializer.calculateObjectProtoBufLength(value, cache, context))
        var offset = 0
        serializer.writeObjectProtoBuf(value, cache, { bytes[offset++] = it }, context)
        return bytes
    }

    private fun field(tag: UInt, bytes: ByteArray): ByteArray = buildList {
        ProtoBuf.writeKey(tag, LENGTH_DELIMITED, ::add)
        bytes.size.writeVarBytes(::add)
        addAll(bytes.toList())
    }.toByteArray()
}
