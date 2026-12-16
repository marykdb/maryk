package maryk.datastore.shared

import maryk.core.exceptions.RequestException
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.requests.createCursor
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.ValuesResponse
import maryk.test.models.SimpleMarykModel
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReadResponseShapeTest {
    private val model = SimpleMarykModel
    private val records = List(5) { i ->
        val key = Key<SimpleMarykModel>(ByteArray(model.Meta.keyByteSize) { i.toByte() })
        ValuesWithMetaData(key, model.create { value with "ha$i" }, 1uL, 3uL, false)
    }

    @Test fun getAllowsOnlyRequestedOccurrencesInAnyOrder() {
        val random = Random(453)
        repeat(300) {
            val requested = List(random.nextInt(1, 16)) { records.random(random) }
            val returned = if (it % 2 == 0) requested.shuffled(random).take(random.nextInt(requested.size + 1))
                else List(random.nextInt(1, 16)) { records.random(random) }
            val query = model.get(*requested.map { it.key }.toTypedArray())
            val expected = records.all { row -> returned.count { it.key == row.key } <= requested.count { it.key == row.key } }
            assertEquals(expected, ValuesResponse(model, returned).matchesGetRequest(query))
        }
    }

    @Test fun scansAndGetsEnforceTheSameVersionAndDeletionBoundary() {
        val row = records.first()
        val get = model.get(row.key, toVersion = 3uL)
        val scan = model.scan(toVersion = 3uL)
        for (invalid in listOf(row.copy(lastVersion = 4uL), row.copy(firstVersion = 4uL), row.copy(isDeleted = true))) {
            val page = ValuesResponse(model, listOf(invalid))
            assertFalse(page.matchesGetRequest(get))
            assertFailsWith<RequestException> { ScanPageProgress(scan).advance(page) }
        }
        val deleted = ValuesResponse(model, listOf(row.copy(isDeleted = true)))
        assertTrue(deleted.matchesGetRequest(model.get(row.key, filterSoftDeleted = false)))
        assertEquals(null, ScanPageProgress(model.scan(filterSoftDeleted = false)).advance(deleted))
        val cursor = scan.createCursor(row.key, null)
        val page = ValuesResponse(model, listOf(row), nextCursor = cursor)
        assertFalse(page.matchesGetRequest(get))
        val progress = ScanPageProgress(scan)
        assertEquals(cursor, progress.advance(page))
        assertFailsWith<RequestException> { progress.advance(page) }
    }
}
