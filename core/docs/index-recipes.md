# Querying indexes

Use ordered indexes to scan a range, search indexes to match text and
geospatial indexes to narrow a location query. To choose a layout, see
[index design](index-design.md) and the [operator reference](index-reference.md).

## Query semantics

### Ordered index queries

Ordered indexes are used through normal property filters and order clauses.

Examples:

```kotlin
Equals(
    Person.ref { surname } with "garcia lopez"
)
```

```kotlin
Prefix(
    Person.ref { surname } with "gar"
)
```

```kotlin
Orders(
    Person.ref { surname }.ascending(),
    Person.ref { firstName }.ascending()
)
```

Those map naturally onto:

- `Reference`
- `Normalize`
- `Reversed`
- `ReferenceToMax`
- `Multiple`

#### Automatic equality scans

Suppose a model declares `(owner, kind)` followed by `(owner, kind, externalId)`.
With equality filters on all three fields, Maryk can use the longer index
to examine fewer records. With equality only on `owner` and `kind`, it uses
the shorter index, which also covers records without an external ID.

When optimizing a table scan, Maryk starts with the first eligible index.
With a standalone `Split(text)` index, equality on a single token such as
`"beta"` can find `"alpha beta"`. An index on `(owner, Split(text))` can
also serve an order by `owner` when the filter requires that token.
Without a token predicate, use an index on `owner` for that order.
Otherwise the split suffix would omit rows with whitespace-only text.
If no eligible index or primary key supports the requested order, the scan
fails with `RequestException`.

For a whole-value lookup, Maryk prefers the longest fully bound composite index
that includes every component of that first match in any order. Each component
must bind a distinct source property. Maryk skips longer candidates that
repeat a property, split text into tokens or contain a wildcard anywhere
in a property path, such as `entries.*.value`.
Ties favor the earlier declaration. Inspect the response's `dataFetchType`
to see which index Maryk used.

#### Collection predicates

Each predicate on a collection wildcard can match a different member. Use a
single `Range` when both bounds must match the same member. The planner can use
the first applicable wildcard predicate to select index candidates and checks
the complete filter against each candidate record.

### Search index queries

Named search indexes are queried explicitly through search filters.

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

This separation is intentional.

Property filters mean:
"match this property using property semantics"

Named search filters mean:
"search this named search surface using search semantics"

### Geospatial candidate indexes

`GeoHash(location.ref(), precisionBits = 32u)` narrows `GeoWithinBox` and
`GeoWithinRadius` scans. It stores one stable geohash cell per record. The
planner covers the query bounds with at most 256 byte-aligned prefixes,
reducing precision when needed, and exact geometry removes false positives.
Geohash ordering is spatial cell order; it does not provide distance sorting or
nearest-neighbour ranking.

That keeps ordered equality/prefix/range logic separate from token search logic.
