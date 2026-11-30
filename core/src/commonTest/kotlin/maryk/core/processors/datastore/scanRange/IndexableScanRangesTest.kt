package maryk.core.processors.datastore.scanRange

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import maryk.core.extensions.bytes.MAX_BYTE
import maryk.core.models.key
import maryk.core.processors.datastore.matchers.IndexPartialToBeOneOf
import maryk.core.processors.datastore.matchers.IndexPartialToMatch
import maryk.core.processors.datastore.matchers.IndexPartialToRegexMatch
import maryk.core.properties.definitions.index.indexComponents
import maryk.core.properties.definitions.index.Normalize
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.types.invoke
import maryk.core.query.filters.And
import maryk.core.query.filters.Equals
import maryk.core.query.filters.GreaterThan
import maryk.core.query.filters.GreaterThanEquals
import maryk.core.query.filters.LessThan
import maryk.core.query.filters.LessThanEquals
import maryk.core.query.filters.Prefix
import maryk.core.query.filters.Range
import maryk.core.query.filters.RegEx
import maryk.core.query.filters.ValueIn
import maryk.core.query.pairs.with
import maryk.lib.extensions.compare.compareTo
import maryk.lib.extensions.compare.matchesRangePart
import maryk.test.models.CompleteMarykModel
import maryk.test.models.CompleteMarykModel.number
import maryk.test.models.CompleteMarykModel.string
import maryk.test.models.CompleteMarykModel.time
import maryk.test.models.MarykEnumEmbedded.E1
import maryk.test.models.SimpleMarykTypeEnum.S1
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.expect

class IndexableScanRangesTest {
    @Test
    fun regexLeavesFollowingCompoundPartsResidual() {
        val composite = Multiple(string.ref(), number.ref())
        val regex = RegEx(string.ref() with Regex("J.*"))
        val expectedRange = composite.createScanRange(null, keyScanRange).ranges.single()
        val acceptedRow = composite.toStorageByteArrayForIndex(matchDO, matchKey.bytes)!!
        val rejectedRow = composite.toStorageByteArrayForIndex(earlierDO, earlierKey.bytes)!!
        val acceptedSize = composite.indexComponents(matchDO).sumOf { it.size }
        val rejectedSize = composite.indexComponents(earlierDO).sumOf { it.size }

        for ((predicate, residual) in listOf(
            Equals(number.ref() with 5u) to IndexPartialToMatch::class,
            ValueIn(number.ref() with setOf(2u, 5u)) to IndexPartialToBeOneOf::class,
        )) {
            val plan = composite.createScanRange(And(regex, predicate), keyScanRange)
            val range = plan.ranges.single()
            assertContentEquals(expectedRange.start, range.start)
            assertContentEquals(expectedRange.end, range.end)
            val partials = plan.partialMatches.orEmpty()
            assertTrue(partials.any { it is IndexPartialToRegexMatch && it.indexableIndex == 0 })
            assertTrue(partials.any { residual.isInstance(it) && it.indexableIndex == 1 })
            assertTrue(plan.matchesPartials(acceptedRow, length = acceptedSize))
            assertFalse(plan.matchesPartials(rejectedRow, length = rejectedSize))
        }
    }

    @Test
    fun regexKeepsBoundsFromTheSameCompoundPart() {
        val composite = Multiple(string.ref(), number.ref())
        val regex = RegEx(string.ref() with Regex("J.*"))
        val second = Equals(number.ref() with 5u)

        for (bound in listOf(Equals(string.ref() with "Jannes"), GreaterThan(string.ref() with "Ja"))) {
            val expected = composite.createScanRange(And(bound, second), keyScanRange).ranges.single()
            val plan = composite.createScanRange(And(regex, bound, second), keyScanRange)
            val range = plan.ranges.single()
            assertTrue(expected.start.isNotEmpty())
            assertContentEquals(expected.start, range.start)
            assertContentEquals(expected.end, range.end)
            assertEquals(expected.startInclusive, range.startInclusive)
            assertEquals(expected.endInclusive, range.endInclusive)
            assertTrue(plan.partialMatches.orEmpty().any { it is IndexPartialToRegexMatch && it.indexableIndex == 0 })
        }
    }

    @Test
    fun repeatedPredicatesAnchorEachIndexPartOnlyOnce() {
        val reference = number.ref()
        val cases = listOf(
            listOf(Equals(reference with 5u), Equals(reference with 5u)) to listOf(5u),
            listOf(Equals(reference with 5u), GreaterThan(reference with 2u)) to listOf(5u),
            listOf(GreaterThan(reference with 1u), GreaterThan(reference with 2u)) to listOf(5u, 9u),
            listOf(GreaterThan(reference with 1u), LessThan(reference with 10u), LessThan(reference with 9u)) to listOf(2u, 5u),
            listOf(ValueIn(reference with setOf(2u, 5u)), ValueIn(reference with setOf(5u, 9u))) to listOf(5u),
            listOf(Equals(reference with 5u), Equals(reference with 9u)) to emptyList(),
            listOf(Equals(reference with 5u), ValueIn(reference with emptySet())) to emptyList(),
            listOf(GreaterThanEquals(reference with 5u), Equals(time.ref() with LocalTime(11, 10, 9))) to listOf(5u),
        )
        for ((predicates, expected) in cases) {
            for (ordered in listOf(predicates, predicates.reversed())) {
                val ranges = indexable.createScanRange(And(*ordered.toTypedArray()), keyScanRange)
                val actual = listOf(2u to earlierDO, 5u to matchDO, 9u to laterDO).filter { (_, values) ->
                    val row = indexable.toStorageByteArrayForIndex(values, CompleteMarykModel.key(values).bytes)!!
                    val valueSize = indexable.indexComponents(values).sumOf { it.size }
                    ranges.matchesPartials(row, length = valueSize) && ranges.ranges.any { range ->
                        val length = ranges.rangeLength(range, valueSize)
                        !range.keyBeforeStart(row, length = length) && !range.keyOutOfRange(row, length = length)
                    }
                }.map { it.first }
                assertEquals(expected, actual, ordered.toString())
            }
        }
    }

    @Test
    fun equalityPrefixRemainsAnchoredWithMembershipAfterAnUnfilteredPart() {
        val composite = Multiple(number.ref(), time.ref(), string.ref(), CompleteMarykModel.booleanForKey.ref())
        val ranges = composite.createScanRange(And(
            Equals(number.ref() with 5u, time.ref() with LocalTime(11, 10, 9)),
            ValueIn(CompleteMarykModel.booleanForKey.ref() with setOf(true)),
        ), keyScanRange)
        val row = composite.toStorageByteArrayForIndex(matchDO, matchKey.bytes)!!
        val valueSize = composite.indexComponents(matchDO).sumOf { it.size }
        val range = ranges.ranges.single()

        assertTrue(ranges.matchesPartials(row, length = valueSize))
        assertEquals(range.start.size, ranges.rangeLength(range, valueSize))
        assertFalse(range.keyOutOfRange(row, length = ranges.rangeLength(range, valueSize)))
    }

    @Test
    fun compositeEqualityPrefixUsesSumOfAnchoredPartSizes() {
        val composite = Multiple(number.ref(), time.ref(), string.ref())
        val ranges = composite.createScanRange(Equals(
            number.ref() with 5u,
            time.ref() with LocalTime(11, 10, 9),
        ), keyScanRange)
        val row = composite.toStorageByteArrayForIndex(matchDO, matchKey.bytes)!!
        val valueSize = composite.indexComponents(matchDO).sumOf { it.size }
        val range = ranges.ranges.single()

        assertTrue(ranges.matchesPartials(row, length = valueSize))
        assertEquals(range.start.size, ranges.rangeLength(range, valueSize))
        assertFalse(range.keyOutOfRange(row, length = ranges.rangeLength(range, valueSize)))
    }

    @Test
    fun variableLengthMembershipAnchorsFollowingEquality() {
        val composite = Multiple(string.ref(), number.ref(), time.ref())
        val ranges = composite.createScanRange(And(
            ValueIn(string.ref() with setOf("J", "Jannes")),
            Equals(number.ref() with 5u),
        ), keyScanRange)
        val row = composite.toStorageByteArrayForIndex(matchDO, matchKey.bytes)!!
        val valueSize = composite.indexComponents(matchDO).sumOf { it.size }
        val range = ranges.ranges.single { row.matchesRangePart(0, it.start, sourceLength = valueSize) }
        assertTrue(ranges.matchesPartials(row, length = valueSize))
        assertEquals(range.start.size, ranges.rangeLength(range, valueSize))
        assertFalse(range.keyOutOfRange(row, length = ranges.rangeLength(range, valueSize)))
    }

    @Test
    fun membershipPrefixMustEndOnTheActualPropertyBoundary() {
        val composite = Multiple(string.ref(), number.ref(), time.ref())
        val longerValue = "J\u0000\u0000\u0000\u000c"
        val ranges = composite.createScanRange(And(
            ValueIn(string.ref() with setOf("J", longerValue)),
            Equals(number.ref() with 12u),
        ), keyScanRange)
        val wrongValues = CompleteMarykModel.create {
            string with longerValue
            number with 13u
            time with LocalTime(11, 10, 9)
            booleanForKey with true
            dateForKey with LocalDate(2019, 3, 3)
            multiForKey with S1("test")
            enumEmbedded with E1
        }
        val row = composite.toStorageByteArrayForIndex(wrongValues, CompleteMarykModel.key(wrongValues).bytes)!!
        val valueSize = composite.indexComponents(wrongValues).sumOf { it.size }
        assertFalse(ranges.matchesPartials(row, length = valueSize) && ranges.ranges.any { range ->
            val length = ranges.rangeLength(range, valueSize)
            !range.keyBeforeStart(row, length = length) && !range.keyOutOfRange(row, length = length)
        })
    }

    @Test
    fun membershipAnchorsLeadingFixedSizePart() {
        val ranges = indexable.createScanRange(ValueIn(number.ref() with setOf(2u, 5u)), keyScanRange)
        val range = ranges.ranges.single { matchCompositeIndexValue.matchesRangePart(0, it.start, sourceLength = matchCompositeValueSize) }
        assertTrue(ranges.matchesPartials(matchCompositeIndexValue, length = matchCompositeValueSize))
        assertEquals(range.start.size, ranges.rangeLength(range, matchCompositeValueSize))
        assertFalse(range.keyOutOfRange(matchCompositeIndexValue, length = ranges.rangeLength(range, matchCompositeValueSize)))
    }

    private val keyScanRange = KeyScanRanges(
        ranges = listOf(
            ScanRange(
                start = ByteArray(23) { 0 },
                startInclusive = true,
                end = ByteArray(23) { MAX_BYTE },
                endInclusive = true
            )
        ),
        startKey = null,
        includeStart = true,
        equalPairs = listOf(),
        keySize = 23,
        equalBytes = 0u,
    )

    private val indexable = Multiple(
        number.ref(),
        time.ref()
    )

    private val earlierDO = CompleteMarykModel.create {
        string with "Arend"
        number with 2u
        time with LocalTime(12, 11, 10)
        booleanForKey with true
        dateForKey with LocalDate(2019, 3, 20)
        multiForKey with S1( "test")
        enumEmbedded with E1
    }
    private val earlierKey = CompleteMarykModel.key(earlierDO)
    private val earlierIndexValue = number.ref().toStorageByteArrayForIndex(
        earlierDO, earlierKey.bytes
    )!!
    private val earlierCompositeIndexValue = indexable.toStorageByteArrayForIndex(
        earlierDO, earlierKey.bytes
    )!!
    private val earlierStringIndexValue = CompleteMarykModel.string.ref().toStorageByteArrayForIndex(
        earlierDO, earlierKey.bytes
    )!!
    private val earlierStringValueSize = CompleteMarykModel.string.ref().indexComponents(earlierDO).sumOf { it.size }

    private val matchDO = CompleteMarykModel.create {
        string with "Jannes"
        number with 5u
        time with LocalTime(11, 10, 9)
        booleanForKey with true
        dateForKey with LocalDate(2019, 3, 3)
        multiForKey with S1( "test")
        enumEmbedded with E1
    }
    private val matchKey = CompleteMarykModel.key(matchDO)
    private val matchIndexValue = number.ref().toStorageByteArrayForIndex(
        matchDO, matchKey.bytes
    )!!
    private val matchCompositeIndexValue = indexable.toStorageByteArrayForIndex(
        matchDO, matchKey.bytes
    )!!
    private val matchCompositeValueSize = indexable.indexComponents(matchDO).sumOf { it.size }
    private val numberValueSize = number.ref().indexComponents(matchDO).sumOf { it.size }
    private val matchStringIndexValue = CompleteMarykModel.string.ref().toStorageByteArrayForIndex(
        matchDO, matchKey.bytes
    )!!
    private val matchStringValueSize = CompleteMarykModel.string.ref().indexComponents(matchDO).sumOf { it.size }
    private val normalizedStringIndexable = Normalize(CompleteMarykModel.string.ref())
    private val matchNormalizedStringIndexValue = normalizedStringIndexable.toStorageByteArrayForIndex(
        matchDO, matchKey.bytes
    )!!
    private val matchNormalizedStringValueSize = normalizedStringIndexable.indexComponents(matchDO).sumOf { it.size }

    private val laterDO = CompleteMarykModel.create {
        string with "Karel"
        number with 9u
        time with LocalTime(9, 8, 7)
        booleanForKey with true
        dateForKey with LocalDate(2019, 3, 1)
        multiForKey with S1( "test")
        enumEmbedded with E1
    }
    private val laterKey = CompleteMarykModel.key(laterDO)
    private val laterIndexValue = number.ref().toStorageByteArrayForIndex(
        laterDO, laterKey.bytes
    )!!
    private val laterCompositeIndexValue = indexable.toStorageByteArrayForIndex(
        laterDO, laterKey.bytes
    )!!
    private val laterStringIndexValue = CompleteMarykModel.string.ref().toStorageByteArrayForIndex(
        laterDO, laterKey.bytes
    )!!
    private val laterStringValueSize = CompleteMarykModel.string.ref().indexComponents(laterDO).sumOf { it.size }

    @Test
    fun convertSimpleEqualFilterToScanRange() {
        val filter = Equals(
            CompleteMarykModel.ref { number } with 5u
        )

        val scanRange = indexable.createScanRange(filter, keyScanRange)

        expect("00000005") { scanRange.ranges.first().start.toHexString() }
        assertTrue { scanRange.ranges.first().startInclusive }
        expect("00000005") { scanRange.ranges.first().end?.toHexString() }
        assertTrue { scanRange.ranges.first().endInclusive }

        assertFalse { scanRange.ranges.first().keyBeforeStart(matchIndexValue, 0, numberValueSize) }
        assertFalse { scanRange.ranges.first().keyOutOfRange(matchIndexValue, 0, numberValueSize) }
        assertTrue { scanRange.matchesPartials(matchIndexValue, 0, numberValueSize, matchIndexValue.size) }

        assertTrue { scanRange.ranges.first().keyBeforeStart(earlierIndexValue, 0, numberValueSize) }
        assertFalse { scanRange.ranges.first().keyOutOfRange(earlierIndexValue, 0, numberValueSize) }
        assertTrue { scanRange.matchesPartials(earlierIndexValue, 0, numberValueSize, earlierIndexValue.size) }

        assertFalse { scanRange.ranges.first().keyBeforeStart(laterIndexValue, 0, numberValueSize) }
        assertTrue { scanRange.ranges.first().keyOutOfRange(laterIndexValue, 0, numberValueSize) }
        assertTrue { scanRange.matchesPartials(laterIndexValue, 0, numberValueSize, laterIndexValue.size) }
    }

    @Test
    fun exactEqualityRangeWithPartialMatchersExcludesLongerEqualPrefix() {
        val scanRange = IndexableScanRanges(
            ranges = listOf(
                ScanRange(
                    start = "garcia".encodeToByteArray(),
                    startInclusive = true,
                    end = "garcia".encodeToByteArray(),
                    endInclusive = true
                )
            ),
            partialMatches = listOf(
                IndexPartialToMatch(
                    indexableIndex = 0,
                    fromByteIndex = 0,
                    keySize = keyScanRange.keySize,
                    indexPartCount = 1,
                    toMatch = "gar".encodeToByteArray(),
                    partialMatch = true
                )
            ),
            keyScanRange = keyScanRange
        )

        val keySuffix = ByteArray(keyScanRange.keySize)
        val exact = "garcia".encodeToByteArray() + keySuffix
        val longerPrefix = "garcialopez".encodeToByteArray() + keySuffix

        assertTrue { scanRange.matchesPartials(exact, 0, exact.size - keySuffix.size, exact.size) }
        assertFalse { scanRange.matchesPartials(longerPrefix, 0, longerPrefix.size - keySuffix.size, longerPrefix.size) }
    }

    @Test
    fun convertGreaterThanFilterToScanRange() {
        val filter = GreaterThan(
            CompleteMarykModel.ref { number } with 5u
        )

        val scanRange = indexable.createScanRange(filter, keyScanRange)

        expect("00000005") { scanRange.ranges.first().start.toHexString() }
        assertTrue { scanRange.ranges.first().startInclusive }
        expect("") { scanRange.ranges.first().end?.toHexString() }
        assertTrue { scanRange.ranges.first().endInclusive }

        assertFalse { scanRange.ranges.first().keyBeforeStart(matchIndexValue, 0, numberValueSize) } // Residual excludes equality
        assertFalse { scanRange.ranges.first().keyOutOfRange(matchIndexValue, 0, numberValueSize) }
        assertFalse { scanRange.matchesPartials(matchIndexValue, 0, numberValueSize, matchIndexValue.size) }

        assertTrue { scanRange.ranges.first().keyBeforeStart(earlierIndexValue, 0, numberValueSize) }
        assertFalse { scanRange.ranges.first().keyOutOfRange(earlierIndexValue, 0, numberValueSize) }
        assertFalse { scanRange.matchesPartials(earlierIndexValue) }

        assertFalse { scanRange.ranges.first().keyBeforeStart(laterIndexValue, 0, numberValueSize) }
        assertFalse { scanRange.ranges.first().keyOutOfRange(laterIndexValue, 0, numberValueSize) }
        assertTrue { scanRange.matchesPartials(laterIndexValue) }
    }

    @Test
    fun convertGreaterThanEqualsFilterToScanRange() {
        val filter = GreaterThanEquals(
            CompleteMarykModel.ref { number } with 5u
        )

        val scanRange = indexable.createScanRange(filter, keyScanRange)

        expect("00000005") { scanRange.ranges.first().start.toHexString() }
        assertTrue { scanRange.ranges.first().startInclusive }
        expect("") { scanRange.ranges.first().end?.toHexString() }
        assertTrue { scanRange.ranges.first().endInclusive }

        assertFalse { scanRange.ranges.first().keyBeforeStart(matchIndexValue) }
        assertFalse { scanRange.ranges.first().keyOutOfRange(matchIndexValue) }
        assertTrue { scanRange.matchesPartials(matchIndexValue, 0, numberValueSize, matchIndexValue.size) }

        assertTrue { scanRange.ranges.first().keyBeforeStart(earlierIndexValue) }
        assertFalse { scanRange.ranges.first().keyOutOfRange(earlierIndexValue) }
        assertFalse { scanRange.matchesPartials(earlierIndexValue) }

        assertFalse { scanRange.ranges.first().keyBeforeStart(laterIndexValue) }
        assertFalse { scanRange.ranges.first().keyOutOfRange(laterIndexValue) }
        assertTrue { scanRange.matchesPartials(laterIndexValue) }
    }

    @Test
    fun convertLessThanFilterToScanRange() {
        val filter = LessThan(
            CompleteMarykModel.ref { number } with 5u
        )

        val scanRange = indexable.createScanRange(filter, keyScanRange)

        expect("") { scanRange.ranges.first().start.toHexString() }
        assertTrue { scanRange.ranges.first().startInclusive }
        expect("00000005") { scanRange.ranges.first().end?.toHexString() }
        assertFalse { scanRange.ranges.first().endInclusive }

        assertFalse { scanRange.ranges.first().keyBeforeStart(matchIndexValue) }
        assertTrue { scanRange.ranges.first().keyOutOfRange(matchIndexValue) } // because should not be included
        assertFalse { scanRange.matchesPartials(matchIndexValue, 0, numberValueSize, matchIndexValue.size) }

        assertFalse { scanRange.ranges.first().keyBeforeStart(earlierIndexValue) }
        assertFalse { scanRange.ranges.first().keyOutOfRange(earlierIndexValue) }
        assertTrue { scanRange.matchesPartials(earlierIndexValue) }

        assertFalse { scanRange.ranges.first().keyBeforeStart(laterIndexValue) }
        assertTrue { scanRange.ranges.first().keyOutOfRange(laterIndexValue) }
        assertFalse { scanRange.matchesPartials(laterIndexValue) }
    }

    @Test
    fun convertLessThanEqualsFilterToScanRange() {
        val filter = LessThanEquals(
            CompleteMarykModel.ref { number } with 5u
        )

        val scanRange = indexable.createScanRange(filter, keyScanRange)

        expect("") { scanRange.ranges.first().start.toHexString() }
        assertTrue { scanRange.ranges.first().startInclusive }
        expect("00000006") { scanRange.ranges.first().end?.toHexString() }
        assertFalse { scanRange.ranges.first().endInclusive }

        assertFalse { scanRange.ranges.first().keyBeforeStart(matchIndexValue, 0, numberValueSize) }
        assertFalse { scanRange.ranges.first().keyOutOfRange(matchIndexValue, 0, numberValueSize) }
        assertTrue { scanRange.matchesPartials(matchIndexValue, 0, numberValueSize, matchIndexValue.size) }

        assertFalse { scanRange.ranges.first().keyBeforeStart(earlierIndexValue, 0, numberValueSize) }
        assertFalse { scanRange.ranges.first().keyOutOfRange(earlierIndexValue, 0, numberValueSize) }
        assertTrue { scanRange.matchesPartials(earlierIndexValue) }

        assertFalse { scanRange.ranges.first().keyBeforeStart(laterIndexValue, 0, numberValueSize) }
        assertTrue { scanRange.ranges.first().keyOutOfRange(laterIndexValue, 0, numberValueSize) }
        assertFalse { scanRange.matchesPartials(laterIndexValue) }
    }

    @Test
    fun convertRangeFilterToScanRange() {
        val filter = Range(
            CompleteMarykModel.ref { number } with 4u..6u
        )

        val scanRange = indexable.createScanRange(filter, keyScanRange)

        expect("00000004") { scanRange.ranges.first().start.toHexString() }
        assertTrue { scanRange.ranges.first().startInclusive }
        expect("00000007") { scanRange.ranges.first().end?.toHexString() }
        assertFalse { scanRange.ranges.first().endInclusive }

        assertFalse { scanRange.ranges.first().keyBeforeStart(matchIndexValue) }
        assertFalse { scanRange.ranges.first().keyOutOfRange(matchIndexValue) }
        assertTrue { scanRange.matchesPartials(matchIndexValue, 0, numberValueSize, matchIndexValue.size) }

        assertTrue { scanRange.ranges.first().keyBeforeStart(earlierIndexValue) }
        assertFalse { scanRange.ranges.first().keyOutOfRange(earlierIndexValue) }
        assertFalse { scanRange.matchesPartials(earlierIndexValue) }

        assertFalse { scanRange.ranges.first().keyBeforeStart(laterIndexValue) }
        assertTrue { scanRange.ranges.first().keyOutOfRange(laterIndexValue) }
        assertFalse { scanRange.matchesPartials(laterIndexValue) }
    }

    @Test
    fun convertValueInFilterToScanRange() {
        val filter = ValueIn(
            CompleteMarykModel.ref { number } with setOf(
                3u,
                5u,
                6u
            )
        )

        val scanRange = indexable.createScanRange(filter, keyScanRange)

        expect(3) { scanRange.ranges.size }

        expect("00000003") { scanRange.ranges.first().start.toHexString() }
        assertTrue { scanRange.ranges.first().startInclusive }
        expect("00000003") { scanRange.ranges.first().end?.toHexString() }
        assertTrue { scanRange.ranges.first().endInclusive }

        expect("00000005") { scanRange.ranges[1].start.toHexString() }
        assertTrue { scanRange.ranges[1].startInclusive }
        expect("00000005") { scanRange.ranges[1].end?.toHexString() }
        assertTrue { scanRange.ranges[1].endInclusive }

        expect("00000006") { scanRange.ranges.last().start.toHexString() }
        assertTrue { scanRange.ranges.last().startInclusive }
        expect("00000006") { scanRange.ranges.last().end?.toHexString() }
        assertTrue { scanRange.ranges.last().endInclusive }

        assertFalse { scanRange.ranges.first().keyBeforeStart(matchIndexValue, 0, numberValueSize) }
        assertTrue { scanRange.ranges.first().keyOutOfRange(matchIndexValue, 0, numberValueSize) }
        assertFalse { scanRange.ranges[1].keyBeforeStart(matchIndexValue, 0, numberValueSize) }
        assertFalse { scanRange.ranges[1].keyOutOfRange(matchIndexValue, 0, numberValueSize) }
        assertTrue { scanRange.ranges.last().keyBeforeStart(matchIndexValue, 0, numberValueSize) }
        assertFalse { scanRange.ranges.last().keyOutOfRange(matchIndexValue, 0, numberValueSize) }
        assertTrue { scanRange.matchesPartials(matchIndexValue, 0, numberValueSize, matchIndexValue.size) }

        assertTrue { scanRange.ranges.first().keyBeforeStart(earlierIndexValue, 0, numberValueSize) }
        assertFalse { scanRange.ranges.last().keyOutOfRange(earlierIndexValue, 0, numberValueSize) }
        assertFalse { scanRange.matchesPartials(earlierIndexValue, 0, numberValueSize, earlierIndexValue.size) }

        assertFalse { scanRange.ranges.first().keyBeforeStart(laterIndexValue, 0, numberValueSize) }
        assertTrue { scanRange.ranges.last().keyOutOfRange(laterIndexValue, 0, numberValueSize) }
        assertFalse { scanRange.matchesPartials(laterIndexValue, 0, numberValueSize, laterIndexValue.size) }
    }

    @Test
    fun convertMultipleValueInFiltersToScanRange() {
        val numbers = setOf(3u, 5u)
        val times = setOf(
            LocalTime(11, 10, 9),
            LocalTime(12, 11, 10)
        )
        val filter = And(
            ValueIn(CompleteMarykModel.ref { number } with numbers),
            ValueIn(CompleteMarykModel.ref { time } with times)
        )

        val scanRange = indexable.createScanRange(filter, keyScanRange)

        assertEquals(4, scanRange.ranges.size)
        assertTrue(scanRange.ranges.zipWithNext().all { (first, second) -> first.start <= second.start },
            "Membership ranges must be ordered for forward and backward traversal")

        for (numberValue in numbers) {
            for (timeValue in times) {
                val values = CompleteMarykModel.create {
                    string with "Jannes"
                    number with numberValue
                    time with timeValue
                    booleanForKey with true
                    dateForKey with LocalDate(2019, 3, 3)
                    multiForKey with S1("test")
                    enumEmbedded with E1
                }
                val key = CompleteMarykModel.key(values)
                val indexValue = indexable.toStorageByteArrayForIndex(values, key.bytes)!!

                assertTrue(
                    scanRange.ranges.any { range ->
                        !range.keyBeforeStart(indexValue, 0, matchCompositeValueSize) &&
                            !range.keyOutOfRange(indexValue, 0, matchCompositeValueSize)
                    }
                )
            }
        }
    }

    @Test
    fun convertEmptyValueInFilterToScanRange() {
        val filter = ValueIn(
            CompleteMarykModel.ref { number } with emptySet()
        )

        val scanRange = indexable.createScanRange(filter, keyScanRange)

        assertEquals(0, scanRange.ranges.size)
    }

    @Test
    fun convertAndFilterToScanRange() {
        val filter = And(
            Equals(
                CompleteMarykModel.ref { number } with 5u
            ),
            LessThan(
                CompleteMarykModel.ref { time } with LocalTime(12, 11, 10)
            )
        )

        val scanRange = indexable.createScanRange(filter, keyScanRange)

        expect("00000005") { scanRange.ranges.first().start.toHexString() }
        assertTrue { scanRange.ranges.first().startInclusive }
        expect("00000005029d6730") { scanRange.ranges.first().end?.toHexString() }
        assertFalse { scanRange.ranges.first().endInclusive }

        assertFalse { scanRange.ranges.first().keyBeforeStart(matchCompositeIndexValue, 0, matchCompositeValueSize) }
        assertFalse { scanRange.ranges.first().keyOutOfRange(matchCompositeIndexValue, 0, matchCompositeValueSize) }
        assertTrue { scanRange.matchesPartials(matchCompositeIndexValue, 0, matchCompositeValueSize, matchCompositeIndexValue.size) }

        assertTrue { scanRange.ranges.first().keyBeforeStart(earlierCompositeIndexValue, 0, matchCompositeValueSize) }
        assertFalse { scanRange.ranges.first().keyOutOfRange(earlierCompositeIndexValue, 0, matchCompositeValueSize) }
        assertFalse { scanRange.matchesPartials(earlierCompositeIndexValue, 0, matchCompositeValueSize, earlierCompositeIndexValue.size) }

        assertFalse { scanRange.ranges.first().keyBeforeStart(laterCompositeIndexValue, 0, matchCompositeValueSize) }
        assertTrue { scanRange.ranges.first().keyOutOfRange(laterCompositeIndexValue, 0, matchCompositeValueSize) }
        assertTrue { scanRange.matchesPartials(laterCompositeIndexValue, 0, matchCompositeValueSize, laterCompositeIndexValue.size) }
    }

    @Test
    fun convertNoKeyPartsToScanRange() {
        val filter = LessThan(
            CompleteMarykModel.ref { boolean } with true
        )

        val scanRange = indexable.createScanRange(filter, keyScanRange)

        expect("") { scanRange.ranges.first().start.toHexString() }
        expect("") { scanRange.ranges.first().end?.toHexString() }

        assertFalse { scanRange.ranges.first().keyBeforeStart(matchIndexValue) }
        assertFalse { scanRange.ranges.first().keyOutOfRange(matchIndexValue) }
        assertTrue { scanRange.matchesPartials(matchIndexValue) }

        assertFalse { scanRange.ranges.first().keyBeforeStart(earlierIndexValue) }
        assertFalse { scanRange.ranges.first().keyOutOfRange(earlierIndexValue) }
        assertTrue { scanRange.matchesPartials(earlierIndexValue) }

        assertFalse { scanRange.ranges.first().keyBeforeStart(laterIndexValue) }
        assertFalse { scanRange.ranges.first().keyOutOfRange(laterIndexValue) }
        assertTrue { scanRange.matchesPartials(laterIndexValue) }
    }

    @Test
    fun convertPrefixFilterToScanRange() {
        val filter = Prefix(
            CompleteMarykModel.ref { string } with "Jan"
        )

        val scanRange = CompleteMarykModel.string.ref().createScanRange(filter, keyScanRange)

        expect("00ff4a00ff6100ff6e") { scanRange.ranges.first().start.toHexString() }
        expect("00ff4a00ff6100ff6e") { scanRange.ranges.first().end?.toHexString() }

        assertFalse { scanRange.ranges.first().keyBeforeStart(matchStringIndexValue, 0, matchStringValueSize) }
        assertTrue { scanRange.ranges.first().keyOutOfRange(matchStringIndexValue, 0, matchStringValueSize) }
        assertTrue { scanRange.matchesPartials(matchStringIndexValue, 0, matchStringValueSize, matchStringIndexValue.size) }

        assertTrue { scanRange.ranges.first().keyBeforeStart(earlierStringIndexValue, 0, earlierStringValueSize) }
        assertFalse { scanRange.ranges.first().keyOutOfRange(earlierStringIndexValue, 0, earlierStringValueSize) }
        assertFalse { scanRange.matchesPartials(earlierStringIndexValue, 0, earlierStringValueSize, earlierStringIndexValue.size) }

        assertFalse { scanRange.ranges.first().keyBeforeStart(laterStringIndexValue, 0, laterStringValueSize) }
        assertTrue { scanRange.ranges.first().keyOutOfRange(laterStringIndexValue, 0, laterStringValueSize) }
        assertFalse { scanRange.matchesPartials(laterStringIndexValue, 0, laterStringValueSize, laterStringIndexValue.size) }
    }

    @Test
    fun convertPrefixFilterToNormalizeScanRange() {
        val filter = Prefix(
            CompleteMarykModel.ref { string } with " j-a n "
        )

        val scanRange = normalizedStringIndexable.createScanRange(filter, keyScanRange)

        expect("00ff6a00ff6100ff6e") { scanRange.ranges.first().start.toHexString() }
        expect("00ff6a00ff6100ff6e") { scanRange.ranges.first().end?.toHexString() }

        assertFalse { scanRange.ranges.first().keyBeforeStart(matchNormalizedStringIndexValue, 0, matchNormalizedStringValueSize) }
        assertTrue { scanRange.ranges.first().keyOutOfRange(matchNormalizedStringIndexValue, 0, matchNormalizedStringValueSize) }
        assertTrue { scanRange.matchesPartials(matchNormalizedStringIndexValue, 0, matchNormalizedStringValueSize, matchNormalizedStringIndexValue.size) }
    }

    @Test
    fun convertGreaterThanStringFilterToScanRange() {
        val filter = GreaterThan(
            CompleteMarykModel.ref { string } with "Jan"
        )

        val scanRange = CompleteMarykModel.string.ref().createScanRange(filter, keyScanRange)
        val matchStringIndexValue = CompleteMarykModel.string.ref().toStorageByteArrayForIndex(
            matchDO, matchKey.bytes
        )!!
        val matchStringValueSize = CompleteMarykModel.string.ref().indexComponents(matchDO).sumOf { it.size }

        assertFalse { scanRange.ranges.first().keyBeforeStart(matchStringIndexValue, 0, matchStringValueSize) }
        assertFalse { scanRange.ranges.first().keyOutOfRange(matchStringIndexValue, 0, matchStringValueSize) }
    }

    @Test
    fun convertLessThanStringFilterToScanRange() {
        val filter = LessThan(
            CompleteMarykModel.ref { string } with "Jannesz"
        )

        val scanRange = CompleteMarykModel.string.ref().createScanRange(filter, keyScanRange)
        val matchStringIndexValue = CompleteMarykModel.string.ref().toStorageByteArrayForIndex(
            matchDO, matchKey.bytes
        )!!
        val matchStringValueSize = CompleteMarykModel.string.ref().indexComponents(matchDO).sumOf { it.size }

        assertFalse { scanRange.ranges.first().keyBeforeStart(matchStringIndexValue, 0, matchStringValueSize) }
        assertFalse { scanRange.ranges.first().keyOutOfRange(matchStringIndexValue, 0, matchStringValueSize) }
    }

    @Test
    fun convertLessThanStringFilterToScanRangeRejectsLongerEqualPrefix() {
        val filter = LessThanEquals(
            CompleteMarykModel.ref { string } with "Jan"
        )

        val scanRange = CompleteMarykModel.string.ref().createScanRange(filter, keyScanRange)
        val matchStringIndexValue = CompleteMarykModel.string.ref().toStorageByteArrayForIndex(
            matchDO, matchKey.bytes
        )!!
        val matchStringValueSize = CompleteMarykModel.string.ref().indexComponents(matchDO).sumOf { it.size }

        assertFalse { scanRange.ranges.first().keyBeforeStart(matchStringIndexValue, 0, matchStringValueSize) }
        assertTrue { scanRange.ranges.first().keyOutOfRange(matchStringIndexValue, 0, matchStringValueSize) }
        assertFalse { scanRange.matchesPartials(matchStringIndexValue, 0, matchStringValueSize, matchStringIndexValue.size) }
    }

    @Test
    fun convertRegexFilterToScanRange() {
        val filter = RegEx(
            CompleteMarykModel.ref { string} with Regex("^[A-Z]an.*$")
        )

        val scanRange = CompleteMarykModel.string.ref().createScanRange(filter, keyScanRange)

        expect("") { scanRange.ranges.first().start.toHexString() }
        expect("") { scanRange.ranges.first().end?.toHexString() }

        val matchStringIndexValue = CompleteMarykModel.string.ref().toStorageByteArrayForIndex(
            matchDO, matchKey.bytes
        )!!

        assertFalse { scanRange.ranges.first().keyBeforeStart(matchStringIndexValue) }
        assertFalse { scanRange.ranges.first().keyOutOfRange(matchStringIndexValue) }
        // Only one to match with the RegEx
        assertTrue { scanRange.matchesPartials(matchStringIndexValue) }

        val earlierStringIndexValue = CompleteMarykModel.string.ref().toStorageByteArrayForIndex(
            earlierDO, earlierKey.bytes
        )!!

        assertFalse { scanRange.ranges.first().keyBeforeStart(earlierStringIndexValue) }
        assertFalse { scanRange.ranges.first().keyOutOfRange(earlierStringIndexValue) }
        assertFalse { scanRange.matchesPartials(earlierStringIndexValue) }

        val laterStringIndexValue = CompleteMarykModel.string.ref().toStorageByteArrayForIndex(
            laterDO, laterKey.bytes
        )!!

        assertFalse { scanRange.ranges.first().keyBeforeStart(laterStringIndexValue) }
        assertFalse { scanRange.ranges.first().keyOutOfRange(laterStringIndexValue) }
        assertFalse { scanRange.matchesPartials(laterStringIndexValue) }
    }

    @Test
    fun matchesPartialsLimitsEmbeddedKeyToSourceEnd() {
        val key = byteArrayOf(9, 9)
        val scanRange = IndexableScanRanges(
            ranges = listOf(ScanRange(byteArrayOf(1), true, byteArrayOf(1), true)),
            keyScanRange = KeyScanRanges(
                ranges = listOf(ScanRange(key, true, key, true)),
                startKey = null,
                includeStart = true,
                equalPairs = emptyList(),
                keySize = key.size,
                equalBytes = 0u
            )
        )

        val indexValueWithHistoricVersion = byteArrayOf(1) + key + byteArrayOf(7, 7)

        assertTrue {
            scanRange.matchesPartials(
                indexValueWithHistoricVersion,
                offset = 0,
                length = 1,
                sourceEnd = 1 + key.size
            )
        }
    }

    @Test
    fun matchesPartialsReturnsFalseWhenSourceEndCannotContainKey() {
        val scanRange = IndexableScanRanges(
            ranges = listOf(ScanRange(byteArrayOf(1), true, byteArrayOf(1), true)),
            keyScanRange = KeyScanRanges(
                ranges = listOf(ScanRange(byteArrayOf(9, 9), true, byteArrayOf(9, 9), true)),
                startKey = null,
                includeStart = true,
                equalPairs = emptyList(),
                keySize = 2,
                equalBytes = 0u
            )
        )

        assertFalse {
            scanRange.matchesPartials(
                byteArrayOf(1),
                offset = 0,
                length = 1,
                sourceEnd = 1
            )
        }
    }
}
