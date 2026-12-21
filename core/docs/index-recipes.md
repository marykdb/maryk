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

Whole-value equality and explicit ordering skip indexes containing `Split`.
For example, ordering by `owner` cannot use `(owner, Split(text))` because
whitespace-only text yields no tokens. Use an index on `owner` for that scan.
If no eligible index or primary key supports the requested order, the scan
fails with `RequestException`.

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
