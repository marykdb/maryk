# Set Property
Use a set for distinct members such as tags. Adding the same tag twice
leaves one copy. Choose a [list](list.md) if order matters.

The set can be optional. Its [element definition](../README.md#property-type-characteristics)
must have `required = true`. An empty set is different from an absent set.

- Kotlin Definition: `SetDefinition<T, CX>` for element type `T` and context `CX`
- Kotlin Value: `Set<T>`
- Maryk Yaml Definition: `Set`

## Usage options
- Value
- Map value
- Multi-type case

## Validation Options
- `required` - default true
- `final` - default false
- `minSize` - default unset. Minimum size of set
- `maxSize` - default unset. Maximum size of set

## Other options
- `default` - the default value to be used if value was not set.
- `valueDefinition` - definition of values contained

## Examples

**Property on a model named `Model`**
```kotlin
val names by set(
    index = 1u,
    required = false,
    final = false,
    valueDefinition = StringDefinition()
)
```

**Example of a separate Set property definition**
```kotlin
val def = SetDefinition(
    required = false,
    final = false,
    valueDefinition = StringDefinition()
)
```

## Operations
Use `SetChange` with `SetValueChanges` to add members. Remove a member with
`Change` on its `item(value)` reference. Use a separate `Check` when the complete
current set must be compared before changing it.

```kotlin
SetChange(
    Model.ref { names }.change(
        addValues = setOf("three", "four")
    )
)

Change(
    Model.ref { names.item("one") } with null,
    Model.ref { names.item("two") } with null
)
```

## Indexing set values

Set properties can be indexed on any set value with `any()` (`set.*` in string notation).

For sets of unique floating-point members, Maryk uses the same canonical NaN
representation for the qualifier, stored member and uniqueness check. Signed
zeros remain distinct. Older schema definitions used raw floating payloads for
unique claims. Resolve any conflicting owners before migrating a model to
`canonicalUniqueMembers: true`.

Example:
```kotlin
object ExampleModel : RootDataModel<ExampleModel>(
    indexes = {
        listOf(
            ExampleModel.ref { tags.any() }
        )
    }
) {
    val tags by set(
        index = 1u,
        required = false,
        valueDefinition = StringDefinition()
    )
}
```

## Byte representation
Depends on the specific implementation. The values are stored in their representative byte 
representation.

## Transport Byte representation
Sets can be encoded in 2 ways, normal tag/value pairs and packed mode. 

In tag/value pairs the values are encoded with a tag referring to the set and 
the value as their normal transport byte representation.

### Tag value pairs
``` T V  T V  T V  T V  T V ```

| Symbol | Tag-value encoding |
| --- | --- |
| `T` | Tag + wiretype |
| `V` | Value encoded as LENGTH_DELIMITED or START_GROUP (Until end group) |
 
In Packed encoding multiple values are encoded with one tag representing the specific 
set and a Length Delimiter. This is only available and is automatically applied for values
of BIT_32, BIT_64 or VAR_INT wiretype encoding since the sizes of each item are known.

### Packed encoding
``` T L V V V V V ```

| Symbol | Packed encoding |
| --- | --- |
| `T` | Tag + wiretype of Length Delimited |
| `L` | VarInt with Length |
| `V` | Value encoded as  BIT_32, BIT_64 or VAR_INT |
