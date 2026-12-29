# Typed queries and projections

A catalogue screen needs names and prices. An editor needs the complete product.
Both requests can use the same [model](datamodel.md). Keep
the key, index order and validation rules on the model.

## Start with the storage contract

```kotlin
import maryk.core.models.DataModel
import maryk.core.models.RootDataModel
import maryk.core.properties.types.numeric.UInt32
import maryk.core.properties.definitions.*
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.definitions.index.UUIDv7Key
import maryk.core.properties.types.numeric.Float64
import maryk.core.properties.types.numeric.SInt32

object Product : RootDataModel<Product>(
    keyDefinition = { Multiple(Product.category.ref(), UUIDv7Key) },
    indexes = { listOf(Multiple(Product.category.ref(), Product.price.ref()), Product.name.ref()) },
    minimumKeyScanByteRange = 4u,
) {
    val name by string(1u, minSize = 1u, maxSize = 200u, unique = true)
    val description by string(2u, required = false)
    val price by number(3u, type = Float64, minValue = 0.0)
    val active by boolean(4u, default = true)
    val category by number(5u, type = SInt32, final = true)
}
```

## Use a field directly without generation

This example needs only Core to build the query. A store supplies
`execute(query)` through `maryk.datastore.shared.execute`. The datastore receives the native
request and the caller decodes the selected rows.

Import `maryk.refs.dsl.*` to make classic declarations typed by default in a
model file. A specific import such as `maryk.core.properties.definitions.string`
wins over a wildcard. Replace that import with `maryk.refs.dsl.string` when
migrating just that function. Core-only users can keep their existing imports.

```kotlin
import maryk.core.query.dsl.select
import maryk.refs.dsl.*
import maryk.refs.*
import maryk.core.query.*
import maryk.datastore.shared.execute

object Item : DataModel<Item>() {
    val label by string(1u)
    val note by string(2u).optional()
}

object Catalog : RootDataModel<Catalog>(indexes = { listOf(Catalog.name.ref()) }) {
    val name by string(1u)
    val description by string(3u, maxSize = 100u).optional()
    val items by incrementingMap(
        2u, keyNumberDescriptor = UInt32,
        valueDefinition = EmbeddedValuesDefinition(dataModel = { Item })
    ).optional()
}

val labels = Catalog.items.each { label }
val single = Catalog.items.atKey(7u).child { label }
val query = Catalog.scan(
    select = Catalog.select { +name; +labels },
    where = Catalog.name eq "tools",
    order = Catalog.name.ascending()
)
```

The default declaration creates a required property. `.optional()` sets
`required = false` on the native definition and makes the read type nullable.
`Catalog.name` reads a `String` and `Catalog.description` reads a `String?`.
Use `row[Catalog.name]` for a required read. A missing required value fails
instead of producing a null. Use `result.read(field)` on a projected result
to distinguish an unselected field from a selected null. Here
`labels` returns `Map<UInt, String>` and `single` returns `String?` because
the key might be absent. The native wrapper is registered once. Use
`Catalog.name.property` for operations that require the concrete wrapper.
`Catalog.ref { name }` and `Catalog.name.ref()` retain the native reference
used by indexes and changes.

### Return a different Kotlin type

A selection chooses which fields to fetch. A projection also determines what each
result becomes. Pass a constructor or function to `project`. The output can be an
ordinary class or a data class. It needs no serializer or storage model.

```kotlin
data class CatalogSummary(val name: String, val labels: Map<UInt, String>)

val summary = project(Catalog.name, Catalog.items.each { label }, ::CatalogSummary)
val page = store.execute(Catalog.get(key, select = summary))
val summaries: List<CatalogSummary> = page.values
val revision = page.rows.single().lastVersion
```

The store receives a native request for the name and the labels. The constructor
runs locally once per returned row. `page.rows` pairs those same values with keys,
versions and deletion status. `page.response` retains the native result including
aggregations and the cursor. An empty page calls no constructors.

For an existing `ReadPlan` from `maryk.core.query.dsl`, use
`store.get(key, select = plan)` or bind it with `store.execute(request.project(plan))`.
Both use the same execution path. Binding a plan checks the model and rejects
fields missing from the request's selection before the store is called.

### Reuse a field in a read or a selection

For a complete native row, `row { name }` and `row[Catalog.name]` both return
`String`. For a nullable field, `row { description }` returns `String?`.
Use `row.readOrNull { name }` if the row or a required field might be absent.
For a projected result, `result[field]` fails when the field was not selected.
Use `result.read(field)` to distinguish that state from a selected null.

```kotlin
import maryk.core.query.*
import maryk.datastore.shared.execute
import maryk.core.query.requests.get as nativeGet
import maryk.core.query.dsl.select
import maryk.core.query.dsl.selectKeys
import maryk.core.query.dsl.unaryPlus
import maryk.refs.*

val itemLabel = Catalog.items[7u] { label }
val labels = Catalog.items.each { label }
val fields = Catalog.select {
    +name
    +items[7u] { label }
}
val withDescription = Catalog.select {
    +fields
    +description
}
val request = Catalog.nativeGet(key, select = fields)
val keysOnly = Catalog.selectKeys()
```

Use the same `fields` for native requests and typed reads. The result of
`Catalog.select` is a `RootPropRefGraph<Catalog>`. A native request serializes the standard graph.
The typed client keeps the original paths locally so it can distinguish two
selections even if both require the store to fetch the same collection.
Graph equality and serialization only cover the storage graph. Keep the
original selection for decoding. You can also apply it to a complete row
with `fields.from(row)`. For a decoded graph, `fields.from(row)` takes the model
from the row. Pass the model explicitly to `fields.asSelection(Catalog)`.
Only the explicit storage nodes survive a round trip.

Use `fields.asSelection()` where a generic `Selection<Row<Catalog>>` is needed.
For DTOs and dynamic references, use `select(*refs)` with an array of fields.
Existing `Catalog.graph { ... }` calls remain valid.
Empty blocks are rejected. `selectKeys()` requests no property values.

For one path, `+items[7u] { label }` adds the returned reference. To group
several fields, put a plus before each field inside the block. The following
selection requests a label and note for one entry.

```kotlin
val entry = Catalog.select {
    items[7u] {
        +label
        +note
    }
}
```

Use `items.each { +label; +note }` for every entry. The corresponding
single-field expression `items.each { label }` returns a typed reference
that preserves the keys. A group must select at least one field. Place a
condition around the group if it could omit all of its children.

```kotlin
val result = store.execute(Catalog.get(key, select = fields)).rows.single().value
val title: String = result { name }
val selected = result.read { items[7u] { label } }
val omitted = result.read { description }
check(omitted == FieldValue.NotSelected)

fun titleOf(values: RowValues<Catalog>): String = values { name }
check(titleOf(result) == result[Catalog.name])
```

A projection is a view of the selected fields. Its `maryk.refs.Values` stores
the exact selection. A native request returns `maryk.core.values.Values`.
Both implement the read-only `RowValues<Catalog>` contract. Use that type
in functions that read known fields on either result. The common operations
are `values { name }` and `values[Catalog.name]`. Use `result.read { description }`
on the projection when you need `FieldValue.NotSelected` or
`FieldValue.Present(null)`. Reading an unselected field as a value throws,
even for an optional declaration. No lookup triggers another database read.

With explicit imports, bring in `maryk.refs.invoke`, `maryk.refs.read`,
`maryk.core.query.dsl.select` and `maryk.refs.unaryPlus`. Add
`maryk.core.query.dsl.unaryPlus` for prebuilt graphs and native nodes.

A `Catalog.select` block accepts a whole field, a prebuilt branch or a list of native
nodes. For typed declarations write `details { +label }` for an embedded model,
`items[id] { +label }` for one map entry and `choice[Kind.First] { +label }`
for a MultiType case. Nest these blocks to any depth. Use
`+choice[Kind.First] { label }` when adding one reference. For a single
path, `details { label }` and `items[id] { label }` are shorthand for
`details.child { label }` and `items.atKey(id).child { label }`.
For lists, use a UInt position such as `aliases[0u]`. Collection narrowing
depends on what the store can address. A list item still needs the list.

For a classic embedded wrapper, use `details.select { +label }`. Its existing
`details { label }` operator builds a reference. Import `maryk.core.query.dsl.get`,
`each` and `unaryPlus` for classic map and MultiType branches. Typed fields use
`maryk.refs.get`, `invoke`, `each` and `unaryPlus`. Existing `graph` calls continue to work.
They remain useful in low-level serializers and code which constructs native
nodes directly. The block DSL produces the same graph representation.

## Evolving a stored schema

Field numbers identify stored values. Keep the numbers, key layout and constraints
stable when changing declaration syntax. Check `target.isMigrationNeeded(stored)`
before deploying writers. Compatibility is directional.
If you enable `onlyCheckModelVersion`, increment the model version when
changing the schema so a version-only check can detect the change.

| Change | Effect on existing rows | Deployment |
| --- | --- | --- |
| Required to optional | Existing values remain valid. | Publish the relaxed schema before writing rows without the field. |
| Optional to required | Older rows can lack a value. | Plan a migration. Check missing values and update every writer first. |
| Add an optional field | Older rows lack the field. | Publish the schema. Handle missing values on reads. |
| Add a required field | Existing rows have no stored value for the new field. | Plan a migration even when the declaration supplies a default. |

For a field that will become mandatory, introduce it with `.optional()`,
deploy writers that supply it, then backfill and verify existing rows before
enforcing the constraint. A default for new rows does not backfill old rows.
For a rollback after relaxing a constraint, check that every row still satisfies
the previous requirement. A compatible change can still require publishing a
new definition, including when a nested model changes.

### Migrating Boolean arguments

With `maryk.refs.dsl.*`, both Boolean values on the deprecated overload produce
a nullable direct reference. The Boolean still determines storage validation.

| Existing declaration | Preferred declaration | Read type after the change |
| --- | --- | --- |
| `string(4u, required = false)` | `string(4u).optional()` | `String?` |
| `string(4u, required = true)` | `string(4u)` | `String` |
| `string(4u, required = flag)` | `string(4u).requiredIf(flag)` | `String?` |

The IDE replacement uses `.requiredIf(...)` for every Boolean expression.
It preserves the nullable read type even for `true`. For a known constant,
use the shorter declaration in the table when its read type suits the caller.
Keep the flag consistent across processes that share a database. Changing it
changes the schema. Use named arguments for constraints when editing positional
calls by hand.

Keep the original Core imports if you need the native wrapper getter. An
explicit Core import can take precedence over a wildcard DSL import.

Switching an existing public field to a direct reference changes its Kotlin
getter type. Keep the existing declaration for binary compatibility or when
consumers rely on the wrapper type. Plain wrapper selectors check ownership
when building the path. Direct references carry their owner in the Kotlin type.

## Query unchanged native wrappers

Import `maryk.refs.*` for paths and `maryk.core.query.*` for typed queries.
The input to a native reference is a Maryk row. A DTO reference uses the DTO
as its input. Both support `select`, `project` and typed results.

```kotlin
val priceField: Ref<maryk.core.values.Values<Product>, Double?> = Product.field { price }
val nameField = Product.ref(Product.name)
val result = store.execute(Product.get(key, select = nameField, where = priceField gt 0.0))
```

Ordinary native fields can be missing on partial rows. A scalar declared with
`string(1u).required()` keeps its non-null result type in `field { name }`.
A missing key, list entry or inactive case always makes a single result nullable.

With an unchanged wrapper declaration, the key of an incrementing map is the
allocated ID. It stays stable when another entry is deleted.

```kotlin
val items = LegacyCatalog.field { items }
val singleLabel = items.atKey(7u).child { label }
val labels = items.each { label }
val chosen = LegacyCatalog.field { choice }.case(Kind.First).child { label }
val fields = LegacyCatalog.select { +labels; +chosen }
val query = LegacyCatalog.get(key, select = fields, where = singleLabel eq "one")
```

Use `atKey` for a literal key (including `"*"`), `each` to preserve the keys of
all embedded items, `atIndex` for a list position and `member` for set membership.
MultiType checks discriminator identity against the declared enum. Apply key
selectors before `each`. Wildcards produce maps and cannot be sorted as scalars.
Use `result.read(field)` on a multi-field result to distinguish an omitted
selection from a selected null.

The store can narrow keyed map entries and embedded case graphs. Lists and
sets are fetched as collections. For nested anonymous selectors the smallest
supported enclosing entry is fetched. The row decoder applies remaining steps.
Use `mapping.native(dtoField)` inside a native branch for a scalar with the
same wire and Kotlin representation. Keep `mapping.bind(dtoField)` for custom
conversion. Original wrapper references remain available for indexes and changes.

## Read partial rows

Use the [Core selection examples](query.md#select-fields-without-generating-records)
for a field, a keyed entry, every map item or a nested branch. Use a typed
projection when all selected paths are known. Inspect field presence before
applying partial updates. A missing path and a selected null have different
meanings, even when both yield a nullable Kotlin value.

## Write only the intended change

Keep the original key and the revision returned with the row. Use a native
[change request](query/reads-writes.md) with the exact field path
and the prior version. Do not copy defaults into fields the query omitted.
A projection limits the result of a request. The application still decides
whether the caller may see or change each field.
