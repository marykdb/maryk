package io.maryk.app.data

import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.string
import maryk.core.query.pairs.with
import maryk.core.values.Values
import kotlin.test.Test
import kotlin.test.assertEquals

class ScanSummaryTest {
    @Test
    fun boundedSummaryMatchesTheFormerYamlNormalizationAtEveryCut() {
        assertSummary(
            description = "  First\t item\nSecond  item\u00A0with\u2003spaces  ",
            limits = 0..120,
        )
    }

    @Test
    fun boundedSummaryMatchesTheFormerYamlNormalizationForLargeFields() {
        assertSummary(
            description = " A value with  repeated   spaces. ".repeat(4_000),
            limits = listOf(1, 23, 100, 160, 240),
        )
    }

    private fun assertSummary(description: String, limits: Iterable<Int>) {
        @Suppress("UNCHECKED_CAST")
        val values = SummaryRecord.create {
            SummaryRecord.description with description
        } as Values<IsRootDataModel>
        val context = ScanQueryParser.createRequestContext(SummaryRecord)
        val expected = serializeValuesToYaml(SummaryRecord, values, context)
            .replace("\n", " ").replace(Regex("\\s+"), " ").trim()

        for (limit in limits) {
            assertEquals(
                expected.take(limit),
                buildSummary(SummaryRecord, values, emptyList(), context, limit),
                "Summary at limit $limit",
            )
        }
    }
}

private object SummaryRecord : RootDataModel<SummaryRecord>() {
    val description by string(1u)
}
