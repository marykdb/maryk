# Filters

Pass a filter as `where` to [Get](query.md#get) or [Scan](query.md#scan).
A **property filter** tests the value of a field. A **named search filter**
tests terms emitted by a [search index](index-design.md). Choose the field
or index according to what the user is looking for.

| What should match? | Filter |
| --- | --- |
| A property with a value, including an empty collection | [Exists](#exists) |
| A specific value or one of several allowed values | [Equals](#equals) or [ValueIn](#valuein) |
| Values between two bounds | [Range](#range) |
| The beginning of a string or a pattern for the whole string | [Prefix](#prefix) or [RegEx](#regex) |
| A point inside an area | [Geo filters](#geo-filters) |
| Words or word prefixes across indexed fields | [Named search filters](#named-search-filters) |

## Try the same filter in three tools

The [First Store Tutorial](https://maryk.io/tutorials/first-store/) changes Jane Doe's last name to Lee.
After that change, the following scan finds Jane Lee. Use it inside the open store's
`use` block with imports for `maryk.core.query.filters.And`, `maryk.core.query.filters.Equals`
and `maryk.core.query.requests.scan`.

```kotlin
val matches = execute(Person.scan(
    where = And(
        Equals(Person.ref { lastName } with "Lee"),
        Equals(Person.ref { firstName } with "Jane"),
    ),
    limit = 10u,
    allowTableScan = true,
))
```

The tutorial uses a generated UUID key and has no index on either name.
This small example permits a table scan. The limit caps the number of matches
returned. Maryk may need to examine many more records to find them. See
[Scan](query/reads-writes.md#scan) before applying it to a large store.

If you used RocksDB, close the example and open `people.db` in the
[data browser](../../app/docs/README.md#filter-records). **Match All** combines
the two **Equals** conditions with **And**. Close the browser before running the
equivalent [CLI](../../cli/docs/commands.md) command from the project directory.

```bash
maryk --connect rocksdb --dir ./people.db --exec 'scan Person --where "!And [!Equals {lastName: Lee}, !Equals {firstName: Jane}]" --show firstName,lastName'
```

## Property filters

Property filters target one or more explicit [property references](properties/references.md).

Use them when the query is about a specific field.

Examples:

```kotlin
Equals(
    Person.ref { surname } with "Mous"
)
```

```kotlin
GreaterThan(
    Person.ref { age } with 42
)
```

```kotlin
Prefix(
    Person.ref { surname } with "Mo"
)
```

### Exists

Checks whether a value exists. Empty lists, sets, maps and embedded values still
exist; an absent or deleted property does not.

When a wildcard selects several embedded records, `Exists` on a list property
matches as soon as one of those records has the list, even if it is empty.

```kotlin
Exists(
    propertyReference1,
    propertyReference2,
    propertyReference3,
)
```

### Equals

Matches when a property equals the provided value.

Decimal filters compare amounts by numeric value. For a scale-2 property,
`1.2`, `1.20` and `1.200` match the same amount in `Equals` and `ValueIn`.
An exclusive `Range` endpoint at `1.2` also excludes `1.20`. Supply operands
that fit the property's scale and storage width exactly for indexed and
remote queries. Kotlin's `Decimal.equals()` still distinguishes scales.

For a list property below a wildcard, one selected list must contain all the
requested members. For example, requesting `[1, 2]` matches a child with
`[1, 2, 3]`. Two children containing `[1]` and `[2]` do not satisfy it.

Float/Double equality follows ordinary storage identity, including signed zero
and distinct NaN payloads. NaNs used as map keys or set members use canonical
qualifier identity. JavaScript can canonicalize NaN inputs before query
construction; see the [IndexedDB runtime limits](../../store/indexeddb/README.md).

```kotlin
Equals(
    stringPropertyReference with "value",
    numberPropertyReference with 5,
)
```

### GreaterThan

Matches when the value is greater than the provided value.

```kotlin
GreaterThan(
    stringPropertyReference with "value",
    intPropertyReference with 42,
)
```

### GreaterThanEquals

Matches when the value is greater than or equal to the provided value.

```kotlin
GreaterThanEquals(
    stringPropertyReference with "value",
    intPropertyReference with 42,
)
```

### LessThan

Matches when the value is less than the provided value.

```kotlin
LessThan(
    stringPropertyReference with "value",
    intPropertyReference with 42,
)
```

### LessThanEquals

Matches when the value is less than or equal to the provided value.

```kotlin
LessThanEquals(
    stringPropertyReference with "value",
    intPropertyReference with 42,
)
```

### Range

Both ends of `2..42` are included. Use `ValueRange` to exclude either end.
In the second comparison below, `"abba"` matches and `"zeplin"` does not.

```kotlin
Range(
    intPropertyReference with 2..42,
    stringPropertyReference with ValueRange(
        from = "abba",
        to = "zeplin",
        inclusiveTo = false,
    )
)
```

### Prefix

Matches values that start with the given prefix.

```kotlin
Prefix(
    stringPropertyReference with "val",
    anotherStringPropertyReference with "do",
)
```

### RegEx

The pattern must match the whole string. For example, `Regex("Lee")` matches
`"Lee"` alone. Use `Regex(".*Lee.*")` to match that text within a longer name.

```kotlin
RegEx(
    stringPropertyReference with Regex("[A-Z]+al.*"),
    anotherStringPropertyReference with Regex("[E-Z]+al.*"),
)
```

### ValueIn

Matches when the value is included in a provided set. Maryk compares values
at the property's stored precision. For example, two timestamps within the
same millisecond select a matching record once on a millisecond-precision
key, leaving the rest of the page available for other records.

When several leading parts of a composite key or index use `ValueIn`, Maryk
computes each range as the scan needs it. Three sets of 32 distinct stored
values describe 32,768 ranges. An ordered scan can skip empty gaps by
seeking to the next stored key. If every range has rows and another filter
rejects them all, `limit = 1u` can still require visiting every range.
Bound the input sets separately from the page size, especially for
user-supplied filters. Maryk rejects plans with more than `Int.MAX_VALUE`
combinations.

```kotlin
ValueIn(
    stringPropertyReference with setOf("a", "b", "value"),
    intPropertyReference with setOf(1, 3, 5),
)
```

### Geo filters

Geo filters target a `GeoPoint` property.

```kotlin
GeoWithinBox(Location.location.ref(), 52.0, 5.0, 52.2, 5.2)

GeoWithinRadius(
    Location.location.ref(),
    center = GeoPoint(52.0907, 5.1214),
    radiusMeters = 5_000.0,
)

GeoWithinPolygon(
    Location.location.ref(),
    GeoPoint(52.0, 5.0),
    GeoPoint(52.0, 5.2),
    GeoPoint(52.2, 5.2),
)
```

Use `GeoWithinBox` for rectangular map bounds, `GeoWithinRadius` for a
distance from one point, and `GeoWithinPolygon` for a geofence. Boundaries are
inclusive. For an efficient indexed scan, add a compatible `GeoHash` index;
Maryk uses it to find candidates and then applies the exact spatial predicate.

See [GeoPoint](properties/types/geopoint.md) for index setup, a complete query,
antimeridian behaviour, and polygon limitations.

## Named search filters

Named search filters target a named search surface instead of one explicit property reference.

Use them when the query should behave like a search box.

Examples:

```kotlin
Matches(
    "name" with "garcia lopez"
)
```

```kotlin
MatchesPrefix(
    "name" with "gar"
)
```

```kotlin
MatchesRegEx(
    "name" with Regex("^gar.*$")
)
```

### Matches

`Matches` does exact term matching on the emitted search terms of a named search surface.

If the query text becomes multiple terms, all resulting query terms must match.

Example:

```kotlin
Matches(
    "name" with "van der waals"
)
```

This behaves as:

- transform the query according to the search index definition
- if that produces multiple terms, require all of them to be present

### MatchesPrefix

`MatchesPrefix` works like `Matches`, but query terms are treated as prefixes.

Example:

```kotlin
MatchesPrefix(
    "name" with "gar"
)
```

If the query produces multiple terms, all of those prefixes must match.

### MatchesRegEx

`MatchesRegEx` applies a regex to the emitted search terms of a named search surface.

Example:

```kotlin
MatchesRegEx(
    "name" with Regex("^gar.*$")
)
```

If the search surface transforms values before indexing, the regex runs against those transformed terms.

## Combining filters

Filters can be combined to form more complex logic.

### And

`And` returns `true` only if all included filters match.

```kotlin
And(
    Equals(
        stringPropertyReference with "value"
    ),
    GreaterThan(
        intPropertyReference with 42
    )
)
```

You can also mix filter groups:

```kotlin
And(
    Matches(
        "name" with "garcia"
    ),
    Equals(
        Person.ref { active } with true
    )
)
```

### Or

`Or` returns `true` if any of the included filters matches.

```kotlin
Or(
    Equals(
        stringPropertyReference with "value"
    ),
    GreaterThan(
        intPropertyReference with 42
    )
)
```

### Not

`Not` succeeds only when none of its nested filters matches. With several
filters it means `NOT (A OR B)`, equivalently `(NOT A) AND (NOT B)`.
Use `Not(And(A, B))` when you mean `NOT (A AND B)`.

```kotlin
Not(
    Equals(
        stringPropertyReference with "value"
    ),
    Exists(intPropertyReference),
)
```

## Choosing the right filter

To find an exact surname, use `Equals(Person.ref { surname } with "Mous")`
on a model with a `surname` field. For a search box that spans given names
and surnames, define a search index called `name` over those fields. Then
`Matches("name" with "mous")` looks for the term in that index. Case handling,
accent folding and word boundaries depend on the index definition.

See [Index Design](index-design.md) for advice on selecting an index and
[Combining filters](#combining-filters) to narrow search results by another field.
