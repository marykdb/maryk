# Map Property
Use a map when each entry has its own key, such as a translation keyed by
language. Choose an [incrementing map](incrementingMap.md) when Maryk should
allocate a numeric key for each new entry.

The map can be optional. The key definition must be required. Entries have
non-null keys and values. Values can include other collections, embedded records
and multi types. See the [property type table](../README.md#property-type-characteristics).

- Kotlin Definition: `MapDefinition<K, V, CX>`
    - `K` is the key type.
    - `V` is the value type.
    - `CX` is the property context.
- Kotlin Value: `Map<K, V>`
- Maryk Yaml Definition: `Map`

## Usage options
- Value
- Map value
- Multi-type case

## Validation Options
- `required` - default true
- `final` - default false
- `minSize` - default unset. Minimum size of map
- `maxSize` - default unset. Maximum size of map

## Other options
- `default` - the default value to be used if value was not set.
- `keyDefinition` - definition of keys contained in map
- `valueDefinition` - definition of values contained in map

## Examples

**Property on a model named `Model`**
```kotlin
val mappedNames by map(
    index = 1u,
    required = false,
    final = false,
    keyDefinition = NumberDefinition(type = UInt32),
    valueDefinition = StringDefinition()
)
```

**Example of a separate Map property definition**
```kotlin
val def = MapDefinition(
    required = false,
    final = false,
    keyDefinition = NumberDefinition(type = UInt32),
    valueDefinition = StringDefinition()
)
```

## Operations
Use `Change` on an `at(key)` reference to add or replace a map entry. Set that
entry to `null` to remove it. There is no separate `MapChange` request. Use a
`Check` to compare the complete map or an individual entry before changing it.

For a map with `UInt32` keys and string values:

```kotlin
Change(
    Model.ref { mappedNames.at(3u) } with "three",
    Model.ref { mappedNames.at(4u) } with "four",
    Model.ref { mappedNames.at(1u) } with null,
    Model.ref { mappedNames.at(2u) } with null
)
```

## Indexing map keys

Use `anyKey()` to create a secondary index over the keys present in each map.
For a translations map, this lets you find records that have a French entry.

| Reference for a string key | Purpose |
| --- | --- |
| `anyKey()` or `map.~` | Select any key. You can use this in an index definition. |
| `key("fr")` or `map.#fr` | Select the key `fr` itself. |
| `at("fr")` or `map.@fr` | Read or change the value stored under `fr`. |
| `anyValue()` or `map.*` | Filter across supported values. See [wildcards for maps](../references.md#wildcards-for-maps). |

Of these four references, only `anyKey()` can go directly into `indexes`.
```kotlin
object ExampleModel : RootDataModel<ExampleModel>(
    indexes = {
        listOf(
            ExampleModel.ref { translations.anyKey() }
        )
    }
) {
    val translations by map(
        index = 1u,
        required = false,
        keyDefinition = StringDefinition(),
        valueDefinition = StringDefinition()
    )
}
```

## Storage Byte representation
Depends on the specific implementation. The values are stored in their representative byte 
representation.

## Transport Byte representation
Maps are encoded as multiple entries of tag/value pairs with the tag referring to the index
of the map. The wire type is length delimited and the values are 2 tag/value pairs with the
first one with `tag=1` the key and secondly the value with `tag=2`.

Map encoding
``` T L Tk Vk Tv Vv  T L Tk Vk Tv Vv ```

| Symbol | Map entry encoding |
| --- | --- |
| `T` | the tag index of the map |
| `L` | length of encoded key value pair |
| `Tk` | the tag for key and is 1 |
| `Vk` | the value of the key |
| `Tv` | the tag for the value which is 2 |
| `Vv` | the encoded value of the value |

(The encoded values could be encoded Length delimited and thus also contain lengths of the bytes)
