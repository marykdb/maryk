# Properties

Each property declares a field's type, validation rules and storage format.
Start with the value you want to represent, then check whether the field
needs to be part of a key, index or collection.

## Choosing a property

| What the field represents | Which definition to use |
| --- | --- |
| An address stored as part of a person | [Embedded values](types/embeddedValues.md) let you select and update the street within the person's record. |
| A link to another record | A [reference](types/reference.md) stores that record's key. Use it when the two records can change independently. |
| A fixed set of choices | Use an [enum](types/enum.md) for a role or status. Use a [multi type](types/multiType.md) when each choice also carries its own data. |
| A sequence or a group of distinct values | A [list](types/list.md) keeps order and duplicates. A [set](types/set.md) keeps each member once. |
| Entries with stable identifiers | A [map](types/map.md) lets you choose the keys. An [incrementing map](types/incrementingMap.md) can allocate numeric keys as you append. |
| A group of fixed-width fields used as one key | A [value object](types/valueObject.md) packs the fields into a single fixed-size value. |

## Property Type Characteristics

The table covers properties for stored models. The separate
[embedded object](types/embeddedObject.md) definition uses a Kotlin object model
declared in code.

| Type                                | Keyable | Indexable | List/Set | MapKey | MapValue | MultiType |
|:------------------------------------|:-------:|:---------:|:--------:|:------:|:--------:|:---------:|
| [String](types/string.md)           |    ❌    |     ✅     |    ✅     |   ✅    |    ✅     |     ✅     |
| [Boolean](types/boolean.md)         |    ✅    |     ✅     |    ✅     |   ✅    |    ✅     |     ✅     |
| [Number](types/number.md)🔢         |    ✅    |     ✅     |    ✅     |   ✅    |    ✅     |     ✅     |
| [Decimal](types/decimal.md)         |    ✅    |     ✅     |    ✅     |   ✅    |    ✅     |     ✅     |
| [Enum](types/enum.md)               |    ✅    |     ✅     |    ✅     |   ✅    |    ✅     |     ✅     |
| [GeoPoint](types/geopoint.md)       |    ✅    |     ✅     |    ✅     |   ✅    |    ✅     |     ✅     |
| [Date](types/date.md)               |    ✅    |     ✅     |    ✅     |   ✅    |    ✅     |     ✅     |
| [Time](types/time.md)               |    ✅    |     ✅     |    ✅     |   ✅    |    ✅     |     ✅     |
| [DateTime](types/datetime.md)       |    ✅    |     ✅     |    ✅     |   ✅    |    ✅     |     ✅     |
| [Reference](types/reference.md)     |    ✅    |     ✅     |    ✅     |   ✅    |    ✅     |     ✅     |
| [FixedBytes](types/fixedBytes.md)   |    ✅    |     ✅     |    ✅     |   ✅    |    ✅     |     ✅     |
| [FlexBytes](types/flexBytes.md)     |    ❌    |     ✅     |    ✅     |   ✅    |    ✅     |     ✅     |
| [MultiType](types/multiType.md)     |    🆔    |     ✅     |    ❌     |   ❌    |    ✅     |     ✅     |
| [List](types/list.md)               |    ❌    |     ❌     |    ❌     |   ❌    |    ✅     |     ✅     |
| [Set](types/set.md)                 |    ❌    |     ✅     |    ❌     |   ❌    |    ✅     |     ✅     |
| [Map](types/map.md)                 |    ❌    |    🔑     |    ❌     |   ❌    |    ✅     |     ✅     |
| [IncMap](types/incrementingMap.md)  |    ❌    |    🔑     |    ❌     |   ❌    |    ✅     |     ✅     |
| [Embed](types/embeddedValues.md)    |    ❌    |    ⤵️     |    ❌     |   ❌    |    ✅     |     ✅     |
| [ValueObject](types/valueObject.md) |    ✅    |     ✅     |    ✅     |   ✅    |    ✅     |     ✅     |

- 🔢 Includes signed and unsigned integers and floating-point numbers.
- 🆔 Only the type ID of a multi type can be used in the key.
- 🔑 Use `anyKey()` to index the keys in a map.
- ⤵️ Only nested values inside the embedded record can be indexed.

### Characteristic meanings

- **Keyable** – A fixed-width property can participate in the record key if it is required and final. A multi type needs a required property and an immutable type ID.
- **Indexable** – A secondary index can use this property or the indicated part of it. For example, index set members with `any()`.
- **List/Set** – Each element has this type. Use a map of embedded values for structured entries.
- **MapKey** – Each key within one map has this type. A string works here even though its variable length rules it out as a record key.
- **MapValue** – A map can store this type under each key, including a collection or embedded record.
- **MultiType** – This type can be the payload of a named case.

## Choosing Number or Decimal

Use [Number](types/number.md) for values that fit a selected built-in integer
type, or for intentional `Float`/`Double` approximation. Use
[Decimal](types/decimal.md) for exact fixed-point domain values such as money,
rates, and measured quantities.

Decimal also supports exact whole numbers. Set `scale = 0u` and choose the
required `byteSize` when an ordered, aggregatable integer can exceed `Long`.
For example, `byteSize = 16` stores a signed 128-bit integer.

## Operations

Use property operations such as change, delete or check to inspect or modify values. See the [operations](operations.md) page for details.

## References

[Property references](references.md) identify a field for a query or a change.
For example, `Person.ref { lastName }` identifies the surname field. A
[reference property](types/reference.md) holds a key that identifies another record.

## Validation

Every property definition supports validation helpers. Common options include:

* **required** – the property must be set (default `true`)
* **final** – value cannot change once set (default `false`)
* **default** – value to use if none is provided (default `null`)

Each type may define extra validations such as `minSize`, `maxSize`, ranges or regex patterns. Refer to the individual type pages for full details.

Values supplied through untyped model slots or mutation references must still
match the declared property type. Validation checks collection members and typed
payloads before conversion, serialization or storage, including non-null map keys and members.
Rejected writes preserve the existing record and version.

## Reading stored property bytes

For scalar storage slices, `fromStorageBytes(bytes, offset)` reads the remaining
array tail. Pass `length` explicitly when the array also contains a suffix. Invalid
slice bounds are rejected before decoding, and readers cannot consume adjacent bytes.
