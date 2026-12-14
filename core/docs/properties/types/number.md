# Number
Choose an integer for whole values such as a count. Use a signed type if
negative values are possible. Choose `Float32` or `Float64` for measurements
where an approximate binary representation is acceptable.

Choose [Decimal](decimal.md) when a value must be exact at a fixed scale, such
as money or a rate, or when a whole number needs more than the built-in 64-bit
integer range. For exact whole numbers, set `scale = 0u` on the decimal
definition and choose a `byteSize` that covers the required range.

- Kotlin Definition: `NumberDefinition<T>` where `type` selects the Kotlin number type `T`
- Kotlin Value: `UByte` | `UShort` | `UInt` | `ULong` | `Byte` |
                `Short` | `Int` | `Long` | `Float` | `Double`
- Maryk Yaml Definition: `UInt8` | `UInt16` | `UInt32` | `UInt64` | `SInt8` |
`SInt16` | `SInt32` | `SInt64` | `Float32` | `Float64`

## Types

Each entry pairs the Maryk type passed to `number` with the Kotlin type for
defaults, bounds and values. For example, `UInt64` takes `ULong` values such
as `42uL`.

### Unsigned Integers
- `UInt8` - `UByte` (8 bits)
    * Range: `0..255`
- `UInt16` - `UShort` (16 bits)
    * Range: `0..65535`
- `UInt32` - `UInt` (32 bits)
    * Range: `0..4294967295`
- `UInt64` - `ULong` (64 bits)
    * Range: `0..18446744073709551615`

### Signed Integers
- `SInt8` - `Byte` (8 bits)
    * Range: `-128..127`
- `SInt16` - `Short` (16 bits)
    * Range: `-32768..32767`
- `SInt32` - `Int` (32 bits)
    * Range: `-2147483648..2147483647`
- `SInt64` - `Long` (64 bits)
    * Range: `-9223372036854775808..9223372036854775807`

### Signed Floats
- `Float32` - `Float` (single precision)
    * Range: `-Infinity..Infinity`
- `Float64` - `Double` (double precision)
    * Range: `-Infinity..Infinity`

Both floating-point types also represent `NaN`.

## Usage options
- Value
- Map key or value
- Inside List/Set

## Numeric conversions

Float32 parsing, conversions and arithmetic retain 32-bit precision on every
target, including JavaScript, with correct rounding at midpoint boundaries.
Conversions reject values outside the requested integer range: a Double at `2^63`
cannot become `Long.MAX_VALUE`. UInt64 conversions support the full unsigned range.

## Validation Options
- `required` - default true
- `final` - default false
- `unique` - default false
- `minValue` - default unset. Minimum value
- `maxValue` - default unset. Maximum value

## Other options
- `default` - the default value to be used if value was not set.
- `type` - [type of number](#types).
- `reversedStorage` - reverses sortable storage bytes for descending index storage.

`NumberDefinition` implements the arithmetic, random-value, and reversible
storage capabilities. This allows `Sum`, `Average`, and `Stats` to work without
depending on the concrete number definition class.

## Examples

**Example of a Number property definition for use within a Model**
```kotlin
val count by number(
    index = 1u,
    type = UInt64,
    required = true,
    final = true,
    unique = true,
    default = 42uL,
    minValue = 32uL,
    maxValue = 1000000uL
)
```

**Example of a separate Number property definition**
```kotlin
val def = NumberDefinition(
    type = UInt32,
    required = true,
    final = true,
    unique = true,
    default = 42u,
    minValue = 32u,
    maxValue = 1000000u
)
```

## Storage Byte representation
Each number occupies a fixed number of bytes, for example four bytes for
`SInt32` and one for `SInt8`. Integer storage bytes follow
natural numeric order. Signed integers switch the sign bit so negative
numbers come before positive ones.

`Float32` and `Float64` use the same reversible ordered representation for
ordinary values and index components: complement negative IEEE bits and switch
the sign bit for nonnegative values, then write unsigned big-endian bytes. This
orders negatives, signed zeros, positives and infinities numerically. Ordinary
storage preserves raw NaN payload bits; indexes normalize NaNs for Kotlin numeric
comparison. Index writers encode directly from numeric values.

For existing stores and peers affected by the ordered-byte change, follow the
[storage upgrade guide](../../../../store/shared/docs/storage-format-upgrades.md).
Ordinary Float/Double ProtoBuf scalar encoding is unchanged.

Raw NaN payloads are retained in stored bytes and byte-to-byte opening migrations.
JavaScript engines can canonicalize a NaN when it crosses a `Number` return,
object or collection boundary. The `Float`/`Double` API cannot recover payload
bits already lost by the runtime; payload-specific primitive comparisons and
unique values therefore require a runtime that preserves those bits. Signed zero
and finite-value identity remain distinct on every target.

Examples:

```
//UInt8:
1 == 0b0000_0001

//UInt8:
129 == 0b1000_0001

//SInt8:
1 == 0b1000_0001

//SInt8:
-127 == 0b0000_0001

```

## Transport Byte representation
ProtoBuf uses a different encoding for each family.

- Unsigned integers use an unsigned varint.
- Signed integers use ZigZag encoding followed by a varint. The values
  `0, -1, 1, -2` become `0, 1, 2, 3`, so small magnitudes use fewer bytes.
- `Float32` and `Float64` use 32 and 64 bits respectively.

Integer readers reject varints whose bits exceed the declared width, including
8-bit and 16-bit numbers, instead of truncating them to a different value.
