package maryk.core.query.requests

import maryk.core.exceptions.RequestException
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Bytes
import maryk.core.query.RequestContext
import kotlin.test.Test
import kotlin.test.assertFailsWith

private object ReplacementCursorModel : RootDataModel<ReplacementCursorModel>(name = "Broken\uFFFDName") {
    val value by string(1u)
}

private object InvalidCursorModel : RootDataModel<InvalidCursorModel>(
    name = "Broken" + charArrayOf(Char.MIN_HIGH_SURROGATE).concatToString() + "Name"
) {
    val value by string(1u)
}

class CursorTextIntegrityTest {
    @Test
    fun cursorsCannotEncodeAReplacementForAnInvalidModelName() {
        val invalidKey = InvalidCursorModel.key(ByteArray(InvalidCursorModel.Meta.keyByteSize))
        assertFailsWith<RequestException> {
            ScanCursor.create(InvalidCursorModel.Meta.name, 0uL, 0uL, invalidKey.bytes, null, null)
        }
        assertFailsWith<RequestException> {
            InvalidCursorModel.scanUpdateHistory().createHistoryCursor(10uL, 5uL, invalidKey)
        }
    }

    private val key = ReplacementCursorModel.key(ByteArray(ReplacementCursorModel.Meta.keyByteSize))

    @Test
    fun scanCursorRejectsMalformedModelNameBytes() {
        val request = ReplacementCursorModel.scan()
        val cursor = request.createCursor(key, null)
        val malformed = replaceModelNameWithInvalidUtf8(cursor.token.bytes, 7)
        val decoded = ScanCursor.Model.create { token with Bytes(malformed) }.toDataObject()
        assertFailsWith<RequestException> { request.copy(cursor = decoded).resolveCursor() }
    }

    @Test
    fun updateHistoryCursorRejectsMalformedModelNameBytes() {
        val request = ReplacementCursorModel.scanUpdateHistory()
        val cursor = request.createHistoryCursor(10uL, 5uL, key)
        val malformed = replaceModelNameWithInvalidUtf8(cursor.token.bytes, 41)
        val context = RequestContext(
            mapOf(ReplacementCursorModel.Meta.name to DataModelReference(ReplacementCursorModel)),
            dataModel = ReplacementCursorModel,
        )
        val decoded = UpdateHistoryCursor.Model.create(context) { token with Bytes(malformed) }.toDataObject()
        assertFailsWith<RequestException> { request.copy(cursor = decoded).resolveHistoryCursor() }
    }

    private fun replaceModelNameWithInvalidUtf8(token: ByteArray, nameOffset: Int): ByteArray {
        val start = nameOffset + "Broken".encodeToByteArray().size
        val malformed = token.copyOfRange(0, start) + byteArrayOf(0xff.toByte()) +
            token.copyOfRange(start + 3, token.size)
        malformed[5] = 0
        malformed[6] = (ReplacementCursorModel.Meta.name.encodeToByteArray().size - 2).toByte()
        return malformed
    }
}
