# Maryk JSON

Streaming JSON readers and writers for Kotlin Multiplatform. Use this module
when you need character-based parsing or output without building an intermediate
JSON tree. For Maryk models and values, start with the
[serialization guide](../core/docs/serialization/json.md).

## Writing JSON

```kotlin
import maryk.json.JsonWriter

val output = buildString {
    JsonWriter(pretty = true) { append(it) }.apply {
        writeStartObject()
        writeFieldName("name")
        writeString("Ada")
        writeEndObject()
    }
}
```

The writer also accepts any `(String) -> Unit` output sink. It escapes string
content and rejects non-finite numeric values.

## Reading JSON

```kotlin
import maryk.json.JsonReader
import maryk.json.JsonToken

val input = """{"name":"Ada"}"""
val reader = JsonReader(input)
while (reader.currentToken !is JsonToken.Stopped) {
    println(reader.nextToken())
}
check(reader.currentToken == JsonToken.EndDocument)
```

For a character supplier, advance the input position only when a character
is available. A `Suspended` result can carry progress on a completed field
or scalar. See [input boundaries](docs/streaming.md#input-boundaries-and-limits)
for how to resume without losing repeated values.

See the [streaming API guide](docs/streaming.md) for tokens, numeric types,
writer methods, skipping fields and position tracking.
