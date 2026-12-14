# String
Use a string for text such as a person's name. A required string must be
present but may be empty. Set `minSize = 1u` to reject `""`. That still
accepts a single space. Add a pattern if the field must contain non-space text.

Size limits use Kotlin's `String.length` in UTF-16 code units. For example,
`"😀"` has length two. The encoded UTF-8 byte length can differ.

- Kotlin Definition: `StringDefinition`
- Kotlin Value: `String`
- Maryk Yaml Definition: `String`

## Usage options
- Value
- Map Key or Value
- Inside List/Set

## Validation Options
- `required` - default true
- `final` - default false
- `unique` - default false
- `regEx` - regular expression to match complete value against
- `minSize` - minimum length of the string. Default unset.
- `maxSize` - maximum length of the string. Default unset.
- `minValue` - inclusive lower bound in string order. Default unset.
- `maxValue` - inclusive upper bound in string order. Default unset.

## Other options
- `default` - the default value to be used if value was not set.

## Examples

**A code on a model**

The regular expression matches the entire value. Here it narrows the allowed
length to three or four characters, each chosen from `a` through `d`.
```kotlin
val codeName by string(
    index = 1u,
    required = true,
    final = true,
    unique = false,
    minSize = 3u,
    maxSize = 6u,
    default = "baa",
    minValue = "aab",
    maxValue = "ddda",
    regEx = "[abcd]{3,4}"
)
```

**Example of a separate String property definition**
```kotlin
val def = StringDefinition(
    required = true,
    final = true,
    unique = false,
    minSize = 3u,
    maxSize = 6u,
    default = "baa",
    minValue = "aab",
    maxValue = "ddda",
    regEx = "[abcd]{3,4}"
)
```

## Storage/Transport Byte representation
Strings are stored as UTF-8 encoded bytes. Transport uses the LENGTH_DELIMITED wire type.
Malformed UTF-8 is rejected during decoding. Writes reject lone UTF-16 surrogates,
including strings nested in collections and embedded values. Valid supplementary
characters, NUL characters and the explicit replacement character U+FFFD are preserved.

## String representation
String
