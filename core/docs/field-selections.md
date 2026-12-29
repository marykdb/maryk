# Field selections

Use `Model.select { ... }` to choose which fields a query returns. A list
screen can request a name and a city while the editor loads the complete
record. The same selection can include embedded fields, map entries and
specific MultiType variants.

Core includes both the original delegates and the typed declarations in
`maryk.refs.dsl.*`. Import `maryk.core.query.dsl.select` for the selection
block, `maryk.refs.*` for typed paths and `maryk.core.query.*` for queries.
Use `result.read { name }` to distinguish `FieldValue.NotSelected` from
`FieldValue.Present(null)` on an optional field. Neither form needs a DTO.

The examples below use a fictitious `User` model for a social application. It contains the
following properties:

| Property | Type or structure |
| --- | --- |
| `name` | String |
| `age` | Int |
| `address` | embedded `Address` with `street` and `city` |
| `preferences` | Map<String, Preference> where `Preference` has a `value` field |
| `contact` | multi-type with variants like `Email` (property `address`) and `Phone` (property `number`) |
| `roles` | Set<String> |

## Basic usage

Start with `User.select`. Each plus adds one field to the request. The result is
a `RootPropRefGraph<User>` and works with both `get` and `scan`. These examples
use classic Core properties. For declarations from `maryk.refs.dsl`, see
[typed queries and projections](typed-queries.md).

```kotlin
import maryk.core.query.dsl.*
import maryk.core.query.requests.get

val summary = User.select {
    +name
    +age
}
val request = User.get(key, select = summary)
val extended = User.select { +summary; +roles }
val keysOnly = User.selectKeys()
```

An empty selection block fails. Use `selectKeys()` to request only keys and
metadata. Existing `User.graph { listOf(name, age) }` calls produce the same
storage graph as `summary`. You can reuse a graph in a block with `+summary`.

A partial native row only contains returned values. To distinguish an omitted
field from an absent optional field, keep the original selection and use a
typed projection. Serializing the graph preserves the storage nodes. A local
reader may track a narrower path, such as a single list position.

Multiple branches for the same property are combined. For example, two map-key
branches select both entries, and separate embedded branches select the union of
their child fields. Selecting the whole property includes all its children.
Serialized property names are local to their graph branch. For example,
`details.first` is represented as `[{"details":["first"]}]`, rather than a flattened
`["details.first"]` reference. Nonlocal references are rejected so an ancestor
cannot be dropped and its child index interpreted as a different root property.

Selections apply to current and historical reads, live snapshots, and replacement
values in live updates.

## Embedded fields

Use `address.select` with a Core embedded wrapper. Its existing
`address { city }` operator creates a reference. With a typed declaration
you can group the fields directly as `address { +street; +city }`.

```kotlin
val location = User.select {
    address.select {
        +street
        +city
    }
}
```

## Map keys

Choose a key and include the fields to read from its embedded value.

```kotlin
val theme = User.select {
    preferences["theme"] { +value }
}
```

Map-key selections use the map's declared key codec in JSON and YAML. Brackets
inside string keys are preserved, and simple key types such as geographic points
and value objects use the same textual representation as their definitions.
Live map-entry edits use the same stored key identity as the selection. For
example, geographic coordinates that round to the same stored point address
the same entry when applying an update or deletion. Set-member edits also
use the stored member identity.

A map selected by key is empty when the stored map exists and none of its
entries are selected. If an unselected entry creates the map, a live value
subscription can refresh the row to preserve that distinction.

To retrieve a whole map entry without selecting its fields, reference that entry:

```kotlin
val entry = User.select { +preferences["notifications"] }
```

## Every embedded map value

Use `each` in a finite Get or Scan to select the same fields under every key
of a map or incrementing map. It builds the same node as `eachValueGraph`.

```kotlin
val graph = User.select {
    preferences.each { +value }
    +preferences["notifications"]
}
```

All original keys remain present, including entries whose selected fields are
all absent. A missing map stays absent and an existing empty map stays empty.
Selections are combined by union. Repeated fields are harmless, and a whole
entry wins over a narrower selection. The example returns every preference's
value and the complete notifications entry. The graph adds no ordering or
pagination within a map. Keep the same graph when continuing with a cursor.

The response carries the root record's version. Use targeted changes with a
version guard when editing. Replacing the map with a projection would lose
unselected fields. Live subscriptions, changes, updates and history requests
reject this node. JSON and YAML use `preferences{*}`, distinct from the literal
key `preferences[*]`. ProtoBuf uses graph variant 5. Remote requires a peer that
advertises support. If your code exhaustively matches `PropRefGraphType`, handle
the new `MapValues` case when upgrading. Use `graph.selectsEachMapValue()` to
detect the selection even when it appears inside a nested graph.

## Multi-type values

Use the declared discriminator to select fields of an embedded variant.

```kotlin
val email = User.select {
    contact[ContactType.Email] { +address }
}
```

## Combining operations

Reuse an earlier selection and add branches at different depths.

```kotlin
val fields = User.select {
    +name
    +roles
    +preferences["language"]
    address.select { +city }
    +email
}
```

Incrementing-map updates for selected keys use resolved additions with the
allocated datastore keys. Allocation commands are excluded from partial-map
projections because the client does not hold the complete map needed to allocate
the same next key. Unselected additions are omitted.
