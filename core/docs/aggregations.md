# Data Aggregations

Ask a [get or scan request](query/reads-writes.md#get) for a summary alongside
its records. A metric such as `Sum` produces one answer. A bucket such as
`DateHistogram` groups records and can compute the same metrics for each group.

## Calculate a total and a count

Two sales brought in 1,200 and 500 cents. Only the first used a coupon.
This example runs in a Kotlin/JVM project with the Memory store. Use the
[same dependency as the Memory example](../../store/memory/README.md).

```kotlin
import kotlinx.datetime.LocalDate
import maryk.core.aggregations.Aggregations
import maryk.core.aggregations.bucket.DateHistogram
import maryk.core.aggregations.bucket.DateHistogramResponse
import maryk.core.aggregations.metric.Stats
import maryk.core.aggregations.metric.StatsResponse
import maryk.core.aggregations.metric.ValueCount
import maryk.core.aggregations.metric.ValueCountResponse
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.date
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.string
import maryk.core.properties.types.DateUnit
import maryk.core.properties.types.numeric.SInt64
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.scan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.datastore.memory.InMemoryDataStore

object Sale : RootDataModel<Sale>() {
    val day by date(index = 1u)
    val cents by number(index = 2u, type = SInt64)
    val coupon by string(index = 3u, required = false)
}

suspend fun main() {
    InMemoryDataStore.open(dataModelsById = mapOf(1u to Sale)).use {
        val first = Sale.create {
            day with LocalDate(2026, 1, 10)
            cents with 1200L
            coupon with "WELCOME"
        }
        val second = Sale.create {
            day with LocalDate(2026, 1, 21)
            cents with 500L
        }
        val added = execute(Sale.add(first, second))
        check(added.statuses.all { it is AddSuccess })

        val totals = Aggregations(
            "amounts" to Stats(Sale.ref { cents }),
            "coupons" to ValueCount(Sale.ref { coupon })
        )
        val page = execute(
            Sale.scan(allowTableScan = true, limit = 10u, aggregations = totals)
        )
        val results = checkNotNull(page.aggregations).namedAggregations
        val amounts = results.getValue("amounts") as StatsResponse<*>
        val coupons = results.getValue("coupons") as ValueCountResponse<*>
        println(amounts.sum)
        println(amounts.average)
        println(coupons.value)

        val byMonth = DateHistogram(Sale.ref { day }, DateUnit.Months, totals)
        val monthly = Aggregations("months" to byMonth)
        val response = execute(
            Sale.scan(allowTableScan = true, limit = 10u, aggregations = monthly)
        )
        val named = checkNotNull(response.aggregations).namedAggregations
        val months = named.getValue("months") as DateHistogramResponse<*>
        val january = months.buckets.single()
        println(january.key)
        println(january.count)
    }
}
```

The first three lines print `1700`, `850` and `1`. Both sales contribute to
the sum and average. Only one contributes to the coupon count. The last two
lines print the start of the month (`2026-01-01`) and its record count (`2`).

The labels you choose in `Aggregations` are the keys in `namedAggregations`.
The example knows there are two rows. When a query can find no records,
check for a missing result before reading it, for example
`page.aggregations?.namedAggregations?.get("amounts") as? StatsResponse<*>`.

## Which records are included?

- `get` summarizes matching records for the supplied keys.
- `scan` summarizes the matching records in **this page**. Change the first
  limit to `1u` and `amounts.valueCount` becomes `1uL`. The amount now depends on
  which key comes first. The example allows a table scan because it uses a
  fresh store with two records.
- To combine pages, add counts and sums. For an average, divide the combined
  sum by the combined count of present values. Averaging page averages loses
  information when counts differ or a page average was rounded. Use a fixed
  [version cutoff](query/history.md) when you need all pages to reflect the same
  retained state.

The [desktop browser](../../app/docs/README.md#summarize-records) uses the same
scan behavior. Its **Aggregate** tab has its own filter and record limit.

## Value Based Operators

### ValueCount

`ValueCount(Sale.ref { coupon })` counts present values, including an empty
string if the model accepts it. Missing optional fields contribute nothing.
Use a required field present on every matching record to count records.

### Sum

`Sum(Sale.ref { cents })` adds amounts. Use it with an arithmetic property,
such as a number or a [Decimal](properties/types/decimal.md).

### Average

`Average(Sale.ref { cents })` divides by the number of present amounts.
Integer averages truncate toward zero. Decimal averages keep the property
scale and round ties to the nearest even result, including at scale zero.

### Min (Minimum)

`Min(Sale.ref { day })` returns the earliest sale date. Min and Max accept
comparable properties, including strings, dates and fixed bytes.

### Max (Maximum)

`Max(Sale.ref { day })` returns the latest sale date.

### Stats

`Stats(Sale.ref { cents })` returns `sum`, `average`, `min`, `max` and
`valueCount` for one arithmetic property. Choose this when you need several
of those numbers together.

Integer and Decimal aggregations accumulate exactly before producing a
response. An average can succeed even if its intermediate sum exceeds the
property type. Signed amounts can cancel before the final range check.
`Sum` and `Stats` throw `ArithmeticException` if the final sum exceeds the
result type or Decimal storage width. Float and Double use IEEE arithmetic.

## Bucket Based (Grouped) Operators

### DateHistogram

`DateHistogram(Sale.ref { day }, DateUnit.Months, totals)` groups by month.
Each bucket has a `key`, a record `count` and its own `aggregations`.
The first Date or DateTime bucket can be clipped to the start of the supported
calendar or transport range if the full bucket would start earlier.

### EnumValues

Group a field defined as an enum by its value. For example, on a model with
a `channel` enum and an amount in cents, use
`EnumValues(Order.ref { channel }, Aggregations("total" to Sum(Order.ref { cents })))`.

### Types

Group a multi-type property by its active case. Pass a reference to the type
discriminator, for example `Types(Report.ref { payload.type })`. Each bucket
counts records of that case. Its optional nested aggregations can summarize
other properties on the same records.

## Combining Multiple Aggregation Operators

In the runnable example, `totals` defines two metrics and the monthly query
reuses both. To get the coupon count **within January**, add this inside the
`.use` block after `january` is defined.

```kotlin
val metrics = january.aggregations.namedAggregations
val redemptions = metrics.getValue("coupons") as ValueCountResponse<*>
println(redemptions.value) // 1
```

Buckets can themselves contain bucket operators. For example, group by
month first and then by channel to compare channels within each month.

## Performance Considerations

Reduce the candidate records with [filters](filters.md) and a suitable
[index](index-recipes.md). Choose only the metrics and grouping levels you
need. Each distinct bucket holds its own nested results.
