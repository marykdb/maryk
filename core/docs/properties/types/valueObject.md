# Value Object Property
Use a value object to treat several fixed-width fields as one value. For
example, [`PersonRoleInPeriod`](../../datamodel.md#valuedatamodel) combines
a person's key, role and two dates. The result can serve as a map key or a
list or set member. Use [embedded values](embeddedValues.md) when the fields
need separate edits or include variable-length text.

- Kotlin Definition: `ValueObjectDefinition<T, DM>` where `DM` is the value model
- Kotlin Value: `T` T stands for the data class which extends `ValueDataObject`; its companion defines the `ValueDataModel`
- Maryk Yaml Definition: `Value`

## Usage options
- Value
- Map key or value
- Inside List/Set

## Validation Options
- `required` - default true
- `final` - default false

## Other options
- `default` - the default value to be used if value was not set.
- `dataModel` - Refers to DataModel to be used as value

## Examples

**Example of a Value Object property definition for use within a Model**
```kotlin
val assignment by valueObject(
    index = 1u,
    required = false,
    final = true,
    dataModel = PersonRoleInPeriod
)
```

**Example of a separate ValueObject property definition**
```kotlin
val def = ValueObjectDefinition(
    required = false,
    final = true,
    dataModel = PersonRoleInPeriod
)
```

## Storage/Transport Byte representation
Each property of the value model is stored in its representative byte format. All
values are combined into one array separated by a separator byte (0b0001) in the
order of how the properties are defined.

Readers require each separator to be exactly `0x01` and reject invalid markers.

Generated value objects check that supplied values match their packed bytes.
Their cached fields are decoded at storage precision, and returned value slots
are independent snapshots. Editing a returned slot cannot change the object.

With transport the field is encoded as length delimited wire type preceded by length of bytes
