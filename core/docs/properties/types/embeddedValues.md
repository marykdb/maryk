# Embedded Values Property
Use `embed` when a group of fields belongs to its parent record. An address
embedded in a person can be read or changed one field at a time. It shares
the person's key and revision history.

Choose a [reference](reference.md) when several records should point to the
same independently stored address. See [data models](../../datamodel.md#basic-datamodels)
for an example of a nested model.

- Kotlin Definition: `EmbeddedValuesDefinition<DM>` where DM is the embedded DataModel
- Kotlin Value: `Values<DM>` where DM is the embedded DataModel
- Maryk Yaml Definition: `Embed`

## Usage options
- Value
- Map value
- Multi-type case

## Validation Options
- `required` - default true
- `final` - default false

## Other options
- `default` - the default value to be used if value was not set.
- `dataModel` - Refers to DataModel to be embedded

## Examples

**Example of an Embedded Values property definition for use within a Model**
```kotlin
val address by embed(
    index = 1u,
    required = false,
    final = true,
    dataModel = { Address }
)
```

**Example of a separate Embedded Values property definition**
```kotlin
val def = EmbeddedValuesDefinition(
    required = false,
    final = true,
    dataModel = { Address }
)
```

## Setting Values (builder DSL)
Embedded values are regular `Values<DM>` instances. The typical pattern is to build the embedded values with the embedded data model’s `create { }` and assign it with `with`.

```kotlin
// Property on a DataModel
val address by embed(
    index = 1u,
    required = false,
    dataModel = { Address }
)

// Setting an embedded value using the builder DSL
val user = User.create {
    address with {
        street with "Main St"
        postalCode with "1234AB"
        // set other fields as needed
    }
}

// Alternative: construct the embedded values beforehand
val addr = Address.create {
    street with "Main St"
    postalCode with "1234AB"
}
val user2 = User.create {
    address with addr
}
```

## Transport Byte representation
Uses the [embedded-message encoding](../../serialization/protobuf.md#embedded-messages).
The nested model determines the property indexes and wire types within the payload.
