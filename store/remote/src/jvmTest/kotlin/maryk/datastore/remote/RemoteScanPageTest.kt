package maryk.datastore.remote

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import maryk.core.exceptions.RequestException
import maryk.core.models.graph
import maryk.core.models.key
import maryk.core.models.migration.StorageFormat
import maryk.core.properties.graph.eachValueGraph
import maryk.core.properties.types.Bytes
import maryk.core.query.DefinitionsConversionContext
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.orders.Direction
import maryk.core.query.requests.IndexScanWindow
import maryk.core.query.requests.scan
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.ValuesResponse
import maryk.datastore.shared.ScanPageCapture
import maryk.datastore.shared.scanPage
import maryk.test.models.SelectionIntegrityModel

class RemoteScanPageTest {
    private val model = SelectionIntegrityModel
    private val key = model.key(ByteArray(model.Meta.keyByteSize) { 1 })
    private val tuple = byteArrayOf(2) + key.bytes
    private val window = IndexScanWindow(Bytes(byteArrayOf(1) + key.bytes), false)

    private fun response() = ValuesResponse(
        model, listOf(ValuesWithMetaData(key, model.create {}, 1uL, 1uL, false)),
        dataFetchType = FetchByIndexScan(byteArrayOf(1), Direction.ASC, null, null),
    )

    @Test
    fun metadataIsBoundedAndTruncatedOrExtraTuplesAreRejected() {
        val server = ScanPageCapture(256)
        val frame = byteArrayOf(1, 2, 3)
        val page = response()
        (page.dataFetchType as FetchByIndexScan).withOpeningIndexWindow(window)
        assertFailsWith<RequestException> { server.appendTo(frame, page) }
        server.emitted(tuple)
        val body = server.appendTo(frame, page)
        val client = ScanPageCapture(256)
        client.readFrom(body, frame.size, response())
        assertEquals(window, client.window)
        assertEquals(listOf(Bytes(tuple)), client.orderKeys)
        for (size in frame.size until body.size) {
            assertFailsWith<IllegalStateException> {
                client.readFrom(body.copyOf(size), frame.size, response())
            }
        }
        for (invalid in listOf(
            body + 1.toByte(),
            body.copyOf().apply { this[lastIndex] = 9 },
            body.copyOf().apply { this[frame.size] = 3 },
            body.copyOf().apply { this[frame.size + 1] = -1 },
        )) {
            assertFailsWith<IllegalStateException> { client.readFrom(invalid, frame.size, response()) }
        }
        assertFailsWith<IllegalStateException> {
            ScanPageCapture(1).readFrom(body, frame.size, response())
        }
    }

    @Test
    fun olderPeerRejectsBothFeaturesBeforeSendingAQuery() = runBoundedIntegrationTest {
        val info = RemoteStoreInfo(
            definitions = RemoteDataStore.collectDefinitions(listOf(model)),
            modelIds = listOf(RemoteStoreModelId(1u, model.Meta.name)),
            keepAllVersions = true,
            supportsFuzzyQualifierFiltering = true,
            supportsSubReferenceFiltering = true,
            valueStorageFormat = StorageFormat.CURRENT.toUInt(),
        )
        val bytes = RemoteStoreCodec.encode(RemoteStoreInfo.Serializer, info, DefinitionsConversionContext())
        var calls = 0
        val client = HttpClient(MockEngine {
            calls++
            respond(bytes, headers = headersOf(HttpHeaders.ContentType, RemoteStoreProtocol.contentType))
        })
        try {
            val store = RemoteDataStore.connect(RemoteStoreConfig(baseUrl = "http://localhost", httpClient = client))
            try {
                val fields = model.graph { listOf(records.eachValueGraph { listOf(first) }) }
                assertFailsWith<RequestException> { store.execute(model.scan(select = fields, allowTableScan = true)) }
                assertFailsWith<RequestException> { store.scanPage(model.scan(allowTableScan = true)) }
                assertEquals(1, calls)
            } finally {
                store.close()
            }
        } finally {
            client.close()
        }
    }
}
