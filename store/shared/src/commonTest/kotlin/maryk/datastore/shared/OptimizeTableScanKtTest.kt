package maryk.datastore.shared

import kotlinx.datetime.LocalDateTime
import maryk.core.models.RootDataModel
import maryk.core.processors.datastore.scanRange.createScanRange
import maryk.core.properties.definitions.EmbeddedValuesDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.boolean
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.definitions.index.Reversed
import maryk.core.properties.definitions.map
import maryk.core.properties.references.dsl.any
import maryk.core.query.filters.Equals
import maryk.core.query.filters.Matches
import maryk.core.query.filters.MatchesPrefix
import maryk.core.query.filters.MatchesRegEx
import maryk.core.query.orders.Direction.ASC
import maryk.core.query.pairs.with
import maryk.datastore.shared.ScanType.IndexScan
import maryk.datastore.shared.ScanType.TableScan
import maryk.test.models.CaseInsensitivePerson
import maryk.test.models.EmbeddedMarykModel
import maryk.test.models.Option.V3
import maryk.test.models.TestMarykModel
import kotlin.test.Test
import kotlin.test.expect

private object EqualityChoices : RootDataModel<EqualityChoices>(indexes = {
    listOf(
        EqualityChoices.owner.ref(),
        Multiple(EqualityChoices.owner.ref(), Reversed(EqualityChoices.owner.ref())),
        Multiple(EqualityChoices.kind.ref(), EqualityChoices.enabled.ref()),
        Multiple(EqualityChoices.kind.ref(), EqualityChoices.owner.ref()),
        Multiple(EqualityChoices.owner.ref(), EqualityChoices.enabled.ref()),
        Multiple(EqualityChoices.owner.ref(), EqualityChoices.ref { entries.any { model { value } } }),
        Multiple(EqualityChoices.owner.ref(), EqualityChoices.kind.ref()),
    )
}) {
    val owner by boolean(1u)
    val kind by boolean(2u)
    val enabled by boolean(3u)
    val entries by map(
        index = 4u,
        keyDefinition = StringDefinition(),
        valueDefinition = EmbeddedValuesDefinition(dataModel = { EmbeddedMarykModel }),
    )
}

private object EqualitySubsets : RootDataModel<EqualitySubsets>(indexes = {
    with(EqualitySubsets) {
        listOf(
            owner.ref(),
            Multiple(owner.ref(), kind.ref()),
            Multiple(enabled.ref(), owner.ref()),
            Multiple(kind.ref(), enabled.ref(), active.ref()),
            Multiple(active.ref(), owner.ref(), enabled.ref()),
            Multiple(owner.ref(), active.ref(), enabled.ref()),
        )
    }
}) {
    val owner by boolean(1u)
    val kind by boolean(2u)
    val enabled by boolean(3u)
    val active by boolean(4u)
}

class OptimizeTableScanKtTest {
    private val tableScan = TableScan()

    @Test
    fun equalityPlanMatchesExhaustiveSelection() {
        with(EqualitySubsets) {
            val fields = listOf(owner.ref(), kind.ref(), enabled.ref(), active.ref())
            for (mask in 1..15 step 2) { // Keep owner as the first eligible index.
                val bound = fields.filterIndexed { i, _ -> mask and (1 shl i) != 0 }
                val expected = Meta.indexes!!.filterIsInstance<Multiple>()
                    .filter { owner.ref() in it.references && it.references.all { part -> part in bound } }
                    .maxByOrNull { it.references.size } ?: owner.ref()
                for (inputs in listOf(bound, bound.reversed(), bound + owner.ref())) {
                    val filter = Equals(*inputs.map { it with true }.toTypedArray())
                    expect(IndexScan(expected, ASC), "Bound fields: $inputs") {
                        optimizeTableScan(tableScan, createScanRange(filter, startKey = null))
                    }
                }
            }
        }
    }

    @Test
    fun wildcardAncestorDoesNotExtendAnEqualityIndex() {
        with(EqualityChoices) {
            val filter = Equals(owner.ref() with true, ref { entries.any { model { value } } } with "x")
            expect(IndexScan(owner.ref(), ASC)) {
                optimizeTableScan(tableScan, createScanRange(filter, startKey = null))
            }
        }
    }

    @Test
    fun repeatedEncodingDoesNotCountAsAnotherBoundProperty() {
        with(EqualityChoices) {
            val filter = Equals(owner.ref() with true, owner.ref() with true)
            expect(IndexScan(owner.ref(), ASC)) {
                optimizeTableScan(tableScan, createScanRange(filter, startKey = null))
            }
        }
    }

    @Test
    fun firstIndexCoveringAllEqualitiesWinsOverALaterPermutation() {
        with(EqualityChoices) {
            val filter = Equals(owner.ref() with true, kind.ref() with false)
            expect(IndexScan(Multiple(kind.ref(), owner.ref()), ASC)) {
                optimizeTableScan(tableScan, createScanRange(filter, startKey = null))
            }
        }
    }

    @Test
    fun chooseAdditionalBoundPropertiesAndKeepDeclarationPriorityOnTies() {
        with(EqualityChoices) {
            val filter = Equals(owner.ref() with true, kind.ref() with false, enabled.ref() with true)
            expect(IndexScan(Meta.indexes!![3], ASC)) {
                optimizeTableScan(tableScan, createScanRange(filter, startKey = null))
            }
        }
    }

    @Test
    fun optimizeTableScanNoMatch() {
        val keyScanRanges = TestMarykModel.createScanRange(null, null, false)
        expect(tableScan) {
            TestMarykModel.optimizeTableScan(tableScan, keyScanRanges)
        }
    }

    @Test
    fun optimizeTableScanInt() {
        val filter = Equals(
            TestMarykModel.ref { enum} with V3,
            TestMarykModel.ref { int} with 245,
        )
        val keyScanRanges = TestMarykModel.createScanRange(
            filter = filter,
            startKey = null
        )

        expect(
            IndexScan(
                TestMarykModel.int.ref(),
                ASC
            )
        ) {
            TestMarykModel.optimizeTableScan(
                tableScan,
                keyScanRanges
            )
        }
    }

    @Test
    fun optimizeTableScanDoubleReversed() {
        val filter = Equals(
            TestMarykModel.ref { double} with 2.5,
        )
        val keyScanRanges = TestMarykModel.createScanRange(
            filter = filter,
            startKey = null
        )

        expect(
            IndexScan(Reversed(TestMarykModel.double.ref()), ASC)
        ) {
            TestMarykModel.optimizeTableScan(
                tableScan,
                keyScanRanges,
            )
        }
    }

    @Test
    fun optimizeTableScanMultiple() {
        val filter = Equals(
            TestMarykModel.ref { dateTime} with LocalDateTime(2018, 3, 3, 0, 0),
            TestMarykModel.ref { enum} with V3,
            TestMarykModel.ref { int} with 245,
        )
        val keyScanRanges = TestMarykModel.createScanRange(
            filter = filter,
            startKey = null
        )

        expect(
            IndexScan(
                TestMarykModel.run {
                    Multiple(
                        Reversed(dateTime.ref()),
                        enum.ref(),
                        int.ref()
                    )
                },
                ASC
            )
        ) {
            TestMarykModel.optimizeTableScan(
                tableScan,
                keyScanRanges,
            )
        }
    }

    @Test
    fun optimizeTableScanNamedSearchIndex() {
        val filter = Matches(
            "name" with "garcia"
        )
        val keyScanRanges = CaseInsensitivePerson.createScanRange(
            filter = filter,
            startKey = null
        )

        expect(
            IndexScan(
                CaseInsensitivePerson.Meta.indexes!![1],
                ASC
            )
        ) {
            CaseInsensitivePerson.optimizeTableScan(
                tableScan,
                keyScanRanges,
                filter = filter,
                allowTableScan = true
            )
        }
    }

    @Test
    fun optimizeTableScanNamedSearchIndexPrefix() {
        val filter = MatchesPrefix(
            "name" with "gar"
        )
        val keyScanRanges = CaseInsensitivePerson.createScanRange(
            filter = filter,
            startKey = null
        )

        expect(
            IndexScan(
                CaseInsensitivePerson.Meta.indexes!![1],
                ASC
            )
        ) {
            CaseInsensitivePerson.optimizeTableScan(
                tableScan,
                keyScanRanges,
                filter = filter,
                allowTableScan = true
            )
        }
    }

    @Test
    fun optimizeTableScanNamedSearchIndexRegEx() {
        val filter = MatchesRegEx(
            "name" with Regex("^gar.*$")
        )
        val keyScanRanges = CaseInsensitivePerson.createScanRange(
            filter = filter,
            startKey = null
        )

        expect(
            IndexScan(
                CaseInsensitivePerson.Meta.indexes!![1],
                ASC
            )
        ) {
            CaseInsensitivePerson.optimizeTableScan(
                tableScan,
                keyScanRanges,
                filter = filter,
                allowTableScan = true
            )
        }
    }
}
