package maryk.core.processors.datastore

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import maryk.core.exceptions.DefNotFoundException
import maryk.core.exceptions.StorageException
import maryk.core.extensions.bytes.writeVarIntWithExtraInfo
import maryk.core.models.RootDataModel
import maryk.core.models.emptyValues
import maryk.core.models.graph
import maryk.core.properties.definitions.string
import maryk.core.properties.references.ReferenceType.VALUE
import maryk.core.properties.types.invoke
import maryk.core.query.changes.Change
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.pairs.with
import maryk.test.models.ComplexModel
import maryk.test.models.SimpleMarykTypeEnum.S1
import maryk.test.models.TestMarykModel
import maryk.lib.exceptions.ParseException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

private class ReservationReadModel(reservations: List<UInt>) :
    RootDataModel<ReservationReadModel>(reservedIndices = reservations) {
    val retained by string(1u)
}

class ReadStorageToValuesKtTest {
    @Test
    fun activeStorageRowsDoNotTraverseReservedIndices() {
        var inspected = 0
        val reservations = object : AbstractList<UInt>() {
            override val size = 1_000

            override fun get(index: Int): UInt {
                require(index in indices)
                inspected++
                return 100u + index.toUInt()
            }
        }
        val model = ReservationReadModel(reservations)
        model.checkModel()
        val reference = model.retained.ref()
        val active = reference.toStorageByteArray()
        val expected = model.create { retained with "stored" }

        fun qualifiers(vararg qualifiers: ByteArray): (((Int) -> Byte, Int) -> Unit) -> Boolean {
            var index = 0
            return { handle ->
                val qualifier = qualifiers.getOrNull(index++)
                qualifier?.let { bytes -> handle({ offset -> bytes[offset] }, bytes.size) }
                qualifier != null
            }
        }

        inspected = 0
        assertEquals(expected, model.readStorageToValues(qualifiers(active), null) { _, _ -> "stored" })
        assertEquals(listOf(VersionedChanges(2uL, listOf(Change(reference with "stored")))),
            model.readStorageToChanges(qualifiers(active), null, null) { _, _, read -> read(2uL, "stored") })
        assertEquals(0, inspected)

        fun qualifier(index: UInt) = buildList { index.writeVarIntWithExtraInfo(VALUE.value, ::add) }.toByteArray()

        assertEquals(expected, model.readStorageToValues(qualifiers(active, qualifier(1099u)), null) { _, ref ->
            assertEquals(reference, ref)
            "stored"
        })
        assertFailsWith<DefNotFoundException> {
            model.readStorageToValues(qualifiers(qualifier(1_100u)), null) { _, _ -> error("Unknown payload read") }
        }
    }

    @Test
    fun skippingCollectionAndEmbeddedChildrenResumesAtSelectedSiblings() {
        val fields = TestMarykModel.graph { listOf(string, multi, setOfString) }
        val payloads = mutableSetOf<String>()
        var i = -1
        val projected = TestMarykModel.readStorageToValues(
            getQualifier = { handle ->
                val row = valuesAsStorables.getOrNull(++i)
                if (row != null) {
                    val bytes = row.first.hexToByteArray()
                    handle({ bytes[it] }, bytes.size)
                }
                row != null
            },
            select = fields,
            processValue = { _, _ ->
                payloads.add(valuesAsStorables[i].first)
                valuesAsStorables[i].second
            }
        )
        assertEquals(setOf("09", "69", "8b01", "8b0103616263", "8b0103646566", "8b0103676869"), payloads)
        assertEquals(TestMarykModel.create(setDefaults = false) {
            string with "hello world"
            multi with S1("test")
            setOfString with setOf("abc", "def", "ghi")
        }, projected)
    }

    @Test
    fun incompleteCollectionsFailFullReads() {
        for (header in listOf("4b", "54", "7a")) {
            for (count in listOf(1, Int.MAX_VALUE)) {
                val qualifier = header.hexToByteArray()
                var read = false
                assertFailsWith<StorageException> {
                    TestMarykModel.readStorageToValues(
                        getQualifier = { handler ->
                            if (!read) handler({ qualifier[it] }, qualifier.size)
                            (!read).also { read = true }
                        },
                        select = null,
                        processValue = { _, _ -> count },
                    )
                }
            }
        }
    }

    @Test
    fun convertStorageToValues() {
        var qualifierIndex = -1
        val values = TestMarykModel.readStorageToValues(
            getQualifier = { resultHander ->
                val qualifier = valuesAsStorables.getOrNull(++qualifierIndex)?.let {
                    (it.first).hexToByteArray()
                }
                qualifier?.let { resultHander({ qualifier[it] }, qualifier.size); true } == true
            },
            select = null,
            processValue = { _, _ -> valuesAsStorables[qualifierIndex].second }
        )

        assertEquals(testMaryk, values)
    }

    @Test
    fun convertStorageToComplexValues() {
        var qualifierIndex = -1
        val values = ComplexModel.readStorageToValues(
            getQualifier = { resultHandler ->
                val qualifier = complexValuesAsStorables.getOrNull(++qualifierIndex)?.let {
                    (it.first).hexToByteArray()
                }
                qualifier?.let { resultHandler({ qualifier[it] }, qualifier.size); true } == true
            },
            select = null,
            processValue = { _, _ -> complexValuesAsStorables[qualifierIndex].second }
        )

        assertEquals(complexValues, values)
    }

    @Test
    fun convertStorageToValuesWithNullsInComplex() {
        var qualifierIndex = -1
        val values = TestMarykModel.readStorageToValues(
            getQualifier = { resultHandler ->
                val qualifier = valuesAsStorablesWithNulls.getOrNull(++qualifierIndex)?.let {
                    (it.first).hexToByteArray()
                }
                qualifier?.let { resultHandler({ qualifier[it] }, qualifier.size); true } == true
            },
            select = null,
            processValue = { _, _ -> valuesAsStorablesWithNulls[qualifierIndex].second }
        )

        assertEquals(
            TestMarykModel.create(setDefaults = false) {
                set with setOf(
                    LocalDate(1981, 12, 5)
                )
                map with mapOf(
                    LocalTime(12, 23, 34) to "twelve"
                )
                embeddedValues with {
                    value with "test"
                    model with {}
                }
                listOfString with listOf("v1")
                setOfString with setOf("def")
            },
            values
        )
    }

    @Test
    fun convertStorageToValuesWithNullMapListSetValues() {
        // This is incorrect data but still the processor should skip the complex values
        val valuesUnset = arrayOf(
            "4b" to null, // set
            "4b80001104" to LocalDate(1981, 12, 5),
            "54" to null, // map
            "540300ae46" to "twelve",
            "66" to null, // embeddedValues
            "6609" to "test",
            "7a" to null, // listOfString
            "7a00000000" to "v1"
        )

        var qualifierIndex = -1
        val values = TestMarykModel.readStorageToValues(
            getQualifier = { resultHandler ->
                val qualifier = valuesUnset.getOrNull(++qualifierIndex)?.let {
                    (it.first).hexToByteArray()
                }
                qualifier?.let { resultHandler({ qualifier[it] }, qualifier.size); true } == true
            },
            select = null,
            processValue = { _, _ -> valuesUnset[qualifierIndex].second }
        )

        assertEquals(
            TestMarykModel.emptyValues(),
            values
        )
    }

    @Test
    fun convertStorageToValuesWithWrongMultis() {
        // This is incorrect data but still the processor should skip the complex type ids
        val valuesUnset = arrayOf(
            "69" to S1("test"),
            "691d" to Unit,
            "691d09" to "m3"
        )

        var qualifierIndex = -1
        val values = TestMarykModel.readStorageToValues(
            getQualifier = { resultHandler ->
                val qualifier = valuesUnset.getOrNull(++qualifierIndex)?.let {
                    (it.first).hexToByteArray()
                }
                qualifier?.let { resultHandler({ qualifier[it] }, qualifier.size); true } == true
            },
            select = null,
            processValue = { _, _ -> valuesUnset[qualifierIndex].second }
        )

        assertEquals(
            TestMarykModel.create(setDefaults = false) {
                multi with S1("test")
            },
            values
        )
    }

    @Test
    fun rejectsTruncatedSetQualifier() {
        var done = false
        assertFailsWith<ParseException> {
            TestMarykModel.readStorageToValues(
                getQualifier = { resultHandler ->
                    if (done) {
                        false
                    } else {
                        done = true
                        val qualifier = "4b04".hexToByteArray()
                        resultHandler({ qualifier[it] }, qualifier.size)
                        true
                    }
                },
                select = null,
                processValue = { _, _ -> null }
            )
        }
    }

    @Test
    fun rejectsTruncatedMapQualifier() {
        var done = false
        assertFailsWith<ParseException> {
            TestMarykModel.readStorageToValues(
                getQualifier = { resultHandler ->
                    if (done) {
                        false
                    } else {
                        done = true
                        val qualifier = "5403".hexToByteArray()
                        resultHandler({ qualifier[it] }, qualifier.size)
                        true
                    }
                },
                select = null,
                processValue = { _, _ -> null }
            )
        }
    }
}
