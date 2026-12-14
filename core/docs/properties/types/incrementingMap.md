# Incrementing Map Property
Use an incrementing map when new entries need stable numeric keys.
Appending an item allocates a key within this map. Removing an earlier
entry leaves the other keys unchanged.

The map can be optional. Its entries have non-null keys and values. The same
[value types](../README.md#property-type-characteristics) work here as in a
[regular map](map.md).

- Kotlin Definition: `IncrementingMapDefinition<K, V, CX>` for numeric key type `K`, value type `V` and context `CX`
- Kotlin Value: `Map<K, V>`
- Maryk Yaml Definition: `IncMap`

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
- `keyNumberDescriptor` - numeric type used to generate keys, for example `UInt32`
- `valueDefinition` - definition of values contained in map

## Examples

**Incrementing map on a model named `Model`**
```kotlin
val orderNames by incrementingMap(
    index = 1u,
    required = false,
    final = false,
    keyNumberDescriptor = UInt32,
    valueDefinition = StringDefinition()
)
```

**Standalone definition**
```kotlin
val def = IncrementingMapDefinition(
    required = false,
    final = false,
    keyNumberDescriptor = UInt32,
    valueDefinition = StringDefinition()
)
```

## Operations
Use `IncMapChange` with `addValues` to append values under generated keys.
Use `Change` on an `at(key)` reference to replace or remove an existing entry,
and a separate `Check` to compare values before changing them.

Automatic allocation supports `SInt8`, `SInt16`, `SInt32`, `SInt64`, `UInt8`,
`UInt16`, `UInt32`, and `UInt64`. Unsigned allocation starts at `1`. Signed
allocation starts at the descriptor's minimum value plus one, preserving the
existing reversed-storage ordering. Floating-point key definitions remain readable
and accept explicit keys; automatic allocation with `Float32` or `Float64` is rejected.

An ordered scan on an `anyKey()` index follows that stored allocator order:
`ascending()` visits larger generated keys first, while `descending()` visits
smaller keys first. If one record has several map entries, the first eligible
entry in the requested direction determines its position; the record appears
once in that scan. Use a separate scalar index when the query needs ordinary
numeric ascending order.

Append two order names in a single change.

```kotlin
IncMapChange(
    Model.ref { orderNames }.change(
        addValues = listOf(
            "a",
            "b"
        )
    )
)
```

## Storage Byte representation
Depends on the specific implementation. The values are stored in their representative byte 
representation.

## Transport Byte representation

Uses the [map transport encoding](map.md#transport-byte-representation).
Automatic key allocation changes how entries are created, not their wire representation.
