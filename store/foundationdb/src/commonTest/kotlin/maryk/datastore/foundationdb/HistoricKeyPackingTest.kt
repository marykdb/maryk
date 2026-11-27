package maryk.datastore.foundationdb

import maryk.datastore.foundationdb.processors.helpers.encodeZeroFreeUsing01
import maryk.datastore.foundationdb.processors.helpers.firstHistoricEntry
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.foundationdb.processors.helpers.toReversedVersionBytes
import maryk.datastore.foundationdb.processors.helpers.packHistoricTableKey
import maryk.datastore.foundationdb.processors.helpers.packVersionedKey
import maryk.lib.extensions.compare.compareTo
import maryk.test.models.SimpleMarykModel
import kotlin.random.Random
import kotlin.uuid.Uuid
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class HistoricKeyPackingTest {
    @Test
    fun newestEligibleHistoricalMarkerMatchesAnIndependentCutoff() = runBoundedIntegrationTest {
        val store = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "historical-marker-cutoff", Uuid.random().toString()),
            dataModelsById = mapOf(1u to SimpleMarykModel),
        )
        try {
            val prefix = packKey(store.getTableDirs(1u).modelPrefix, "marker-conformance".encodeToByteArray())
            val revisions = listOf(19uL, 2uL, 11uL, 5uL)
            store.tc.run { transaction ->
                for (revision in revisions) {
                    transaction.set(packKey(prefix, byteArrayOf(0), revision.toReversedVersionBytes()),
                        byteArrayOf(revision.toByte()))
                }
                // This malformed entry has a newer revision but one extra key byte.
                transaction.set(packKey(prefix, byteArrayOf(0), 15uL.toReversedVersionBytes()) + byteArrayOf(0),
                    byteArrayOf(99))
            }
            store.tc.run { transaction ->
                for ((cut, leanExpected) in leanHistoricMarkerSelections.withIndex()) {
                    val cutoff = cut.toULong()
                    val expected = revisions.filter { it <= cutoff && it != 11uL }.maxOrNull()?.toInt()
                    val actual = transaction.firstHistoricEntry(prefix, cutoff) { it.value.single() != 11.toByte() }
                        ?.value?.single()?.toInt()
                    assertEquals(expected, leanExpected, "Independent reference at cutoff $cutoff")
                    assertEquals(leanExpected, actual, "FoundationDB history at cutoff $cutoff")
                }
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun packedQualifierOrderIgnoresRevisionBytesAcrossQualifiers() {
        val qualifiers = (0..255).map { byteArrayOf(it.toByte()) } +
            listOf(byteArrayOf(), byteArrayOf(0, 0), byteArrayOf(0, 1), byteArrayOf(1, 0), byteArrayOf(-1, -1))
        val prefix = byteArrayOf(2, 0)
        val key = byteArrayOf(0, 1)
        val earlier = ByteArray(8)
        val later = ByteArray(8) { -1 }
        val packedEarlier = qualifiers.map { packHistoricTableKey(prefix, key, it, earlier) }
        val packedLater = qualifiers.map { packHistoricTableKey(prefix, key, it, later) }
        for ((i, first) in qualifiers.withIndex()) {
            assertEquals(true, packedLater[i] < packedEarlier[i], "reversed revision for qualifier $i")
            for ((j, second) in qualifiers.withIndex()) {
                if (i == j) continue
                assertEquals(first < second, packedEarlier[i] < packedLater[j], "qualifier pair $i, $j")
            }
        }
    }

    @Test
    fun directPackingRetainsReleasedEscapingAndReversedVersion() {
        assertContentEquals(
            byteArrayOf(2, 0, 1, 0, 3, 1, 1, 1, 2, 2, -1, 0, -1, -2, -3, -4, 127, 2, 1, 0),
            packHistoricTableKey(byteArrayOf(2, 0), byteArrayOf(1, 0, 3), byteArrayOf(0, 1, 2, -1),
                byteArrayOf(0, 1, 2, 3, -128, -3, -2, -1)),
        )
        val random = Random(912)
        val qualifiers = listOf(byteArrayOf(), ByteArray(256) { it.toByte() }, ByteArray(1024)) +
            List(128) { random.nextBytes(it * 3) }
        for (qualifier in qualifiers) {
            val directory = random.nextBytes(7)
            val key = random.nextBytes(16)
            val version = random.nextBytes(8)
            val before = listOf(directory.copyOf(), key.copyOf(), qualifier.copyOf(), version.copyOf())
            assertContentEquals(packVersionedKey(directory, key, encodeZeroFreeUsing01(qualifier), version = version),
                packHistoricTableKey(directory, key, qualifier, version))
            listOf(directory, key, qualifier, version).forEachIndexed { index, bytes -> assertContentEquals(before[index], bytes) }
        }
    }
}
