# Kotlin serialization and object mappings

An existing application can keep its model objects, native property references, values,
graphs and requests. Updating the datastore dependency leaves these types available.
Keep the same model ids, storage names, property numbers, keys and indexes.
A project with a dependency lock also needs to refresh its lock and artifact checksums.

Records are opt-in. The core types in `maryk.core.records` use the existing Maryk
definitions and validation. Core and the stores have no dependency on the optional
mapping module, Kotlin Serialization, KSP or the Kotlin compiler.

## Classic fields as references

Core alone provides typed fields, nested selections, filters and ordering.
Add a store to execute queries. Add `:serialization` for Kotlin serializers,
DTO mappings and numbered JSON. Add `:sync` for device replication.
Import `maryk.refs.dsl.*` for native declarations with typed results by default.
`val name by string(1u)` reads a `String` and
`val note by string(2u).optional()` reads a `String?`.
Use these properties directly in [queries and projections](../core/docs/typed-queries.md).
See [schema evolution](../core/docs/typed-queries.md#evolving-a-stored-schema) for adding fields,
changing requiredness and migrating Boolean arguments.
Existing Core imports keep their wrapper types. Changing a published getter
to a typed reference requires recompiling its consumers.

## Bind a layout once

Use native getters from `maryk.core.models` with `mappedConstructor` or
`serializedConstructor` for root keys, indexes and native queries. The optional
getters `maryk.string`, `maryk.number`, `maryk.boolean` and `maryk.date` expose
the same typed references on object, embedded and root DTO models. Use explicit
import aliases when mixing these with native wrappers.

```kotlin
import maryk.core.models.ObjectDataModel
import maryk.refs.Ref
import maryk.refs.ref
import maryk.mappedLayout
import maryk.serializedConstructor
import maryk.string
import kotlinx.serialization.Serializable

@Serializable data class Label(val text: String?)
object Labels : ObjectDataModel<Label, Labels>(serializedConstructor()) {
    val text by string(1u, Label::text, maxSize = 100)
}

object StoredLabels : ObjectDataModel<Label, StoredLabels>(mappedLayout(name = "ArchivedLabel")) {
    val text by string(1u, Label::text, maxSize = 100)
}

val field: Ref<Label, String?> = Labels.ref(Label::text)
val storedField: Ref<Label, String?> = StoredLabels.text
```

When the object and datastore share their fields, declare only `Labels`.
Use `val row = Labels.toValues(Label("hello"))` and `Labels.fromValues(row)`.
With `import maryk.core.models.get`, `row[Label::text]` reads a single field as `String?`.
See [reusing an object declaration](../core/docs/datamodel.md#reuse-an-object-declaration-for-storage)
for the requirements and limits.

The short constructor takes the class from `serializedConstructor()`, so the
object schema keeps its original DTO name. Existing declarations with
`Label::class` still work. A custom serializer can be passed explicitly as
`ObjectDataModel<Label, Labels>(Label::class, serializedConstructor(customSerializer))`.

Both models check the names of all serializer fields on first use, including
fields with defaults. The descriptor names must match the getter names.
Both declarations support `encode` and `decode` for `ObjectValues`, and
`toValues` and `fromValues` for native datastore rows. With `mappedLayout()`,
the object serializer uses the same wire names and field numbers as the default
storage layout. A getter reads one field, including embedded values. If an
omitted non-null field relies on a Kotlin constructor default, reading it
requires a complete row. Use a projection for partially selected data.
Keep each row with its own model. Use the DTO when switching representations.
Use `path` for a required child and `optionalPath` for a nullable child.
Build references from the target layout when wire names or numbers differ.
Native `ref { ... }` selectors remain available on native wrappers.

Use `ObjectDataModel` with `mappedLayout()` to describe a serializable class with numbered getters.
Resolve it once for each storage representation. A resolved model can be used
as the child in a classic `.bind()` declaration.

```kotlin
@Serializable data class Details(val label: String)
object DetailStorage : ObjectDataModel<Details, DetailStorage>(mappedLayout()) {
    val label by string(1u, Details::label)
}

val child = DetailStorage.mappedModel()
val values = child.encode(Details("example"))
val restored = child.decode(values)
```

Import `maryk.mapping` for the default mapping. The object owns the layout.
`DetailStorage.mapping.model`, `DetailStorage.mapping().model` and
`DetailStorage.mappedModel()` share the same schema instance. A named mapping
such as `DetailStorage.mapping("ArchivedDetails")` or an explicit binding
creates a separate representation. Keep that mapping for its reads and writes.
With `:sync`, `DeviceCodec(DetailStorage)` uses the linked children and the
same field numbers. Keep explicit mappings for schemas with custom conversion
functions. A bare schema alone cannot infer those functions.

## Map a classic model directly

`ObjectDataModel` and `RootObjectDataModel` keep the original Maryk wrappers.
Use them when the model itself owns the native definitions. The optional
`serializedConstructor()` checks every serialized name, including defaults.

```kotlin
import kotlinx.serialization.Serializable
import maryk.core.models.RootObjectDataModel
import maryk.core.models.string
import maryk.serializedConstructor

@Serializable
data class Contact(val label: String, val note: String? = null)

object Contacts : RootObjectDataModel<Contact, Contacts>(serializedConstructor()) {
    val label by string(1u, Contact::label, maxSize = 100u)
    val note by string(2u, Contact::note)
}

val row = Contacts.encode(Contact("Front desk"))
check(Contacts.decode(row) == Contact("Front desk"))
```

For embedded records use `maryk.core.models.embed` and `embed(3u, { AddressModel }, Contact::address)`
when the DTO has an address property. For custom types supply the getter and both
conversions to `bind`. The native property retains its original nullability and
storage constraints. Use selections for partial rows. See the [Core guide](../core/docs/datamodel.md)
for the constructor without serialization.

## Bind an existing transport type

Use a local layout when the application already has a serializable transport type.
The existing serializer supplies nullability and default information. The numbered
getters define storage. No Maryk generator or global registry is needed.

```kotlin
import kotlinx.serialization.Serializable
import maryk.core.models.ObjectDataModel
import maryk.mappedLayout
import maryk.string
import maryk.boolean
import maryk.mapping

@Serializable
data class Message(val body: String, val unread: Boolean = true)

object MessageModel : ObjectDataModel<Message, MessageModel>(mappedLayout()) {
    val body by string(index = 2u, getter = Message::body)
    val unread by boolean(index = 3u, getter = Message::unread, useDefaultWhenMissing = true)
}

val messages = MessageModel.mapping
val row = messages.encode(Message("Hello"))
check(messages.decode(row) == Message("Hello"))
```

Use the declaration directly for its default layout. Use `mapping(binding)` to resolve its
native schema with specific collection, key and variant bindings. The default name
is the object name. For `MessageModel` paired with a DTO named `Message`, the
conventional suffix is dropped. Use an explicit `name` for an existing schema
with a different name. Use `reference(index, keyCodec, getter)` for a native key.
Kotlin checks getter types. The layout checks names against the entire serialization
descriptor when initialized, including properties with defaults. The descriptor
excludes transient state. A generic layout is checked when bound to its concrete
serializer. Bind each additional representation explicitly with `mapping(name, ...)`.

For a numeric binding, match the getter to the Maryk number descriptor.
For example, `val price by number(3u, Float64, Product::price, minValue = 0.0)`
leaves the upper bound open. You can set either or both bounds on Double and
signed or unsigned integers up to 32 bits. Storage and device validation use
the same inclusive limits. Use native model constraints for other numeric widths.

This adapter keeps the API class separate from Maryk validation, field numbering,
indexes and requests. Use a binding for an existing class, for example
when it implements a sealed wire contract.

* Use typed getters from the owning class. A number
  uses the native descriptor, for example
  `number(index = 3u, type = Float64, getter = Reading::value)`.
* Link child layouts with `include(ChildModel)` when deriving nested schemas.
  Use an explicit storage binding for an existing reference, enum, incrementing
  map, multi-type discriminator, key or collection layout. Reuse an existing
  child mapping with `child.embedded()`.
* A nullable field can be absent. A non-null default is read from the Kotlin
  constructor only with `useDefaultWhenMissing = true`. Add `omitDefault = true`
  only if the stored representation allows omission. A field supplied by the
  parent needs a constructor default and `parent(Message::field)`.
* Use `reservedIndices` and `reservedNames` when retiring fields. A presence
  marker is explicit for variants whose members can all be absent.
* For a typed path use `MessageModel.body`.
  The binding supplies the field number and the getter supplies the Kotlin result
  type. Chain required parents with `path` and nullable parents with `optionalPath`.
  A missing parent makes even a required child nullable. Use `fields.read(ref)`
  to distinguish an omitted path from a selected null. No generator is needed.

To expose a mapping as a new root, use `MappedRoot(messages)`. A pre-existing
root should keep its own identity, keys and indexes. See the [native round
trip](src/commonTest/kotlin/maryk/mappingtests/MappingInteropTest.kt) and
[mapped selections](src/commonTest/kotlin/maryk/mappingtests/MappedRootTest.kt).

## Validate a mapping

Call `validateMapping()` on a model declared with `mappedLayout()`. This resolves
the actual Kotlin serializer and checks the registered properties, including
fields with constructor defaults. A missing field, duplicate number, reserved
name or invalid bound fails the test. For a custom layout, pass the same
bindings used for storage.

```kotlin
import maryk.checkCompatibility
import maryk.mapping
import maryk.validateMapping

MessageModel.validateMapping()
val status = MessageModel.mapping.checkCompatibility(previousMessageMapping)
```

Keep a snapshot of the previous layout or a previous mapping in tests. The
comparison checks the stored definitions and the presence marker. Use a
round-trip test for custom conversion functions and semantic default changes.
See [schema checks in Core](../core/docs/datamodel.md#check-a-schema-before-opening-a-store)
for comparing registered roots.

### Preserve item identities

A Kotlin `Map<UInt, Part>` can represent a regular map or an incrementing map.
Use a typed binding to preserve the storage key type. In this example the
optional `Stock.items` field has unsigned 32-bit keys.

```kotlin
import maryk.core.properties.types.numeric.UInt32
import maryk.incrementingMap
import maryk.mapping
import maryk.on

val items = PartModel.mapping.incrementingMap(UInt32, required = false)
val stock = StockModel.mapping(items.on(Stock::items))
StockModel.validateMapping(items.on(Stock::items))
```

The overload without a key descriptor keeps the unsigned 16-bit default.

## Optional persistent datasets

The JVM adapter in `:service:engine` stores a [dataset](../service/src/commonMain/kotlin/maryk/contract/Dataset.kt)
as an envelope with a stable external id, a revision and a typed embedded body.
It keeps a separate receipt for each writer and request id. This layout is for
new datasets. Existing tables can stay on their original models and ids.

Pass a factory to `maryk.engine.Store.open` and register the provided roots on
your chosen engine. Keep model ids 1 and 2 available for the receipts and stream
head in that store. Dataset ids start at 10. Use a separate directory if an
existing application already uses those ids. The factory can add other roots
under free ids. The adapter owns the returned datastore, requires retained
versions and the update history index, and closes it on shutdown. Its repository
API is synchronous. See the [RocksDB example](../service/engine/src/test/kotlin/maryk/engine/StoreTest.kt).
