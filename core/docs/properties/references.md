# Property References

A property reference is the path to a field in a [data model](../datamodel.md).
To find everyone with the surname `Lee`, use `Person.ref { lastName }` in Kotlin
or `lastName` in a JSON or YAML request. A [reference property](types/reference.md)
serves a different purpose. It stores a link to another record.

## Example models

This `Person` model has two name fields and an embedded `Address`.
```kotlin
object Person : RootDataModel<Person>() {
    val firstName by string(index = 1u)
    val lastName by string(index = 2u)
    val livingAddress by embed(
        index = 3u,
        dataModel = { Address }
    )
}
```

```kotlin
object Address : DataModel<Address>() {
  val street by string(index = 1u)
  val city by string(index = 2u)
}
```

## Creating property references

`RootDataModel`, `DataModel` and `ObjectDataModel` inherit `ref`. Return the field
you want. Your IDE can suggest field names as you type.

```kotlin
// A field on Person
Person.ref { lastName }

// Reference to street through a Person
Person.ref { livingAddress { street } }
```

Each block retains its concrete model receiver, so the IDE can suggest Person
properties in the outer block and Address properties in the embedded block.
The selected property's value type is preserved for typed query operands:

```kotlin
Equals(Person.ref { lastName } with "Lee")
```

This syntax uses the existing model receivers; it does not hide their other
public members from completion or require generated scope classes.

For deeper embedding, chain blocks and return the leaf property:

```kotlin
Model.ref { property { property { property { leaf } } } }
```

Direct selection preserves the property's concrete reference type, including
through embedded models, map navigation, referenced models, and multi-type
branches. It supports index definitions, reference-specific change operations,
and storage-byte operations without casts or an inner `::ref`.

```kotlin
val index: IsIndexable = Person.ref { livingAddress { street } }
val change = Model.ref { incMap }.change(addValues = listOf("new"))
```

Property wrappers expose this relationship through `IsReferenceCreator<R>`.
Custom wrappers can implement that interface using their existing concrete
`ref(parentRef)` override. Generic helpers should retain this contract when
they need to preserve the concrete return type.

The original callable-reference selectors remain supported for compatibility.
The outer `Person { ... }` reference syntax is deprecated in favor of `Person.ref`.

```kotlin
Person.ref { firstName }
Person.ref { livingAddress { street } }
```

For generic code whose model is typed only as an `IsDataModel` interface, and for
framework models based directly on `TypedObjectDataModel` (including
`DefinitionModel`), the extension remains available through
`import maryk.core.properties.references.dsl.ref`.
Existing imports can remain; concrete models use their inherited member.

Embedded values and embedded objects support direct property selection. Map
`at(key)` and `any { ... }`, referenced-model blocks, and multi-type `withType`
and `atType` blocks also support returning the child property directly.

A typed child mutation requires its case to be active; selecting a case in a
reference does not activate it. Deleting an inactive child leaves the active case
unchanged. To switch cases, replace the multi-type parent with a typed value
first. For portable datastore writes to an inline scalar case, replace the
parent rather than assigning a direct `atType` case qualifier. Memory, RocksDB
and FoundationDB reject that qualifier shape because it cannot represent an
inline value in their cell layout.

## Creating property references with String notation

In YAML or JSON, start at the model selected by the request. Use `lastName`
for the surname and `livingAddress.street` for the street within the address.

## Referring to values of maps

To select one value from a map keyed by time, pass a `LocalTime` to `at`.

```kotlin
import kotlinx.datetime.LocalTime

Model.ref { map.at(LocalTime(12, 23)) }
```

In string notation this becomes `map.@12:23`. References to the key itself use `map.#12:23`.

### Wildcards for maps

Maps support wildcard references for both values and keys:

`anyValue()` supports scalar, embedded and multi-type value definitions. For maps
whose values are lists, sets or maps, use an explicit `at(key)` reference to the
collection. Collection-valued map wildcards are rejected with a request error.

```kotlin
// Any key in the map
Model.ref { map.anyKey() }

// Any value in the map
Model.ref { map.anyValue() }
```

String notation:
- `map.~` = any map key
- `map.*` = any map value

Validation errors for proposed incrementing-map additions use `map.^0` for the
first item in the request's addition list. Nested errors retain child segments,
such as `map.^0.@1` for an item in an added list. These references identify request
inputs; persisted entries use `map.@key` with the allocated key instead.

## Referring to specific values in sets

Select a set member by its value.
```kotlin
Model.ref { set.item(LocalTime(12, 23)) }
```

In string notation this is `set.#12:23`.

### Wildcards for sets

Sets support wildcard references to match any item value:

```kotlin
Model.ref { set.any() }
```

String notation:
- `set.*` = any set value

## Referring to index of lists

Items in lists can also be selected by index
```kotlin
// Model with list property
// Refer to the value at index 5
Model.ref { list.at(5u) }
```

In string notation this is `list.@5`.

`list.@<index>` and `list.*` references are usable for filtering and changes.
They are not valid for `RootDataModel` index definitions.

## Stored reference identity

Storage references resolve the complete path, including embedded leaves below map
entries, list items and multi-type cases. Invalid trailing components are rejected.

Empty String map keys and set members retain their discriminated text form:
`map.@`, `map.#`, and `set.#`. Bare property names must remain nonempty.
