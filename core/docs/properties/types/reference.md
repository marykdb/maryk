# Reference
Use `reference` to store the key of another record. For example, an order
can store its customer's key. When the customer changes their name, the
order still points to the same person. Use [embedded values](embeddedValues.md)
when the order should keep its own copy of an address.

A [property reference](../references.md) selects a field for a query or edit.
For example, `Order.ref { customer }` selects the field containing the key.

- Kotlin Definition: `ReferenceDefinition<DM>` where `DM` is the referenced root model
- Kotlin Value: `Key<DM>`
- Maryk Yaml Definition: `Reference`

## Usage options
- Value
- Map key or value
- Inside List/Set

## Validation Options
- `required` - default true
- `final` - default false
- `unique` - default false
- `minValue` - default unset. Minimum value
- `maxValue` - default unset. Maximum value

## Other options
- `default` - the default value to be used if value was not set.
- `dataModel` - Model of DataObjects to be referred to

## Examples

**A customer on an order**

Several orders can refer to the same person. Setting `unique = true` on
this field would prevent two orders from using the same customer key.
```kotlin
val customer by reference(
    index = 1u,
    dataModel = { Person },
    required = true,
    final = true,
    unique = false
)
```

**Example of a separate Reference property definition**
```kotlin
val def = ReferenceDefinition(
    required = true,
    final = true,
    unique = false,
    dataModel = { Person }
)
```

## Storage/Transport Byte representation
The stored value contains the referenced record's key bytes. ProtoBuf uses
the length-delimited wire type.

## String representation
The Base64-encoded key. You can copy it from the record inspector in the
[data browser](../../../../app/docs/README.md#add-edit-or-delete-a-record).
