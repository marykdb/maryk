# JSON Serialization

Use JSON for API payloads or data that you want to inspect with standard tools.
These examples use the `User` model and `userValues` from the
[serialization example](README.md#round-trip-the-same-user-in-three-formats).
For a complete string, use `User.Serializer.writeJson(userValues)` and
`User.Serializer.readJson(jsonString)`. For streaming, use the
[JSON module](../../../json/README.md) as shown below.

## Model Definition Example

This is the schema. It defines which fields each user can have.

```json
{
  "name": "User",
  "version": "1.0",
  "key": ["UUIDv4", {}],
  "properties": [
    { "index": 1, "name": "username", "definition": ["String", { "required": true, "final": true, "unique": true }] },
    { "index": 2, "name": "email", "definition": ["String", { "required": true, "final": false, "unique": true }] }
  ]
}
```

## Data Example

The values for one user contain only the field names and their values.

```json
{ "username": "john.smith", "email": "john.smith@example.org" }
```

## Serialize Values to JSON (Pretty)
```kotlin
import maryk.json.JsonWriter

val out = StringBuilder()
User.Serializer.writeJson(userValues, JsonWriter(pretty = true) { out.append(it) })
```

## Deserialize Values from JSON
```kotlin
import maryk.json.JsonReader

val jsonString = out.toString()
var position = 0
val reader = JsonReader { jsonString.getOrNull(position++) }
val values = User.Serializer.readJson(reader)
```

Model and collection decoders require the closing `}` or `]` before returning a
value. Truncated input is rejected even when earlier fields or items were read.
Custom decoders for reference/value pairs, collection mutations, comparison
filters, and property-field selections also require all their inner and outer
closing tokens. A truncated mutation or selection does
not become a partially decoded request. A named `CollectRequest` wrapper contains
exactly one request; extra fields are rejected.
A model with no declared fields still requires an object (`{}`); well-formed
unknown fields are skipped using the same rules as other models.

## Interoperability

- Ideal for public APIs and cross‑language tooling.
- Combine with field selections to limit fields and keep payloads small. See [Field selections](../field-selections.md).

## Related

- [Data Models](../datamodel.md)
- [Properties](../properties/README.md)

## Requests & Responses

JSON can also carry store requests and responses. Wrap operations in `Requests` and pass a `RequestContext` for parsing/writing.

### Example: Serialize a Scan request

Use the `User` model above. Put the imports at the top of the file.

```kotlin
import maryk.core.query.dsl.select
import maryk.core.query.dsl.unaryPlus
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.query.DefinitionsContext
import maryk.core.query.RequestContext
import maryk.core.query.requests.Requests
import maryk.core.query.requests.scan
import maryk.json.JsonWriter

// Build a scan that selects only username and filters soft deletes
val req = Requests(
    User.scan(select = User.select { +username }, filterSoftDeleted = true)
)

// Context with known models
val defs = DefinitionsContext().apply {
    dataModels["User"] = DataModelReference(User)
}
val ctx = RequestContext(defs)

// Write JSON (pretty)
val out = StringBuilder()
Requests.Serializer.writeObjectAsJson(req, JsonWriter(pretty = true) { out.append(it) }, ctx)
```

### Example: Read a ValuesResponse from JSON

Decode the response from the store in a separate function. Use the context
imports from the request example and supply the response as `jsonString`.

```kotlin
import maryk.core.query.responses.ValuesResponse
import maryk.json.JsonReader

val it = jsonString.iterator()
val reader = JsonReader { if (it.hasNext()) it.nextChar() else null }
val ctx = RequestContext(DefinitionsContext(mutableMapOf("User" to DataModelReference(User))))

// Parse a typed response
val response = ValuesResponse.Serializer.readJson(reader, ctx).toDataObject()
```

Batched requests run in order and stop at the first failure. Earlier writes can remain committed. Use an explicit [write boundary](../query.md#choosing-a-write-boundary) when all writes must commit together.

## Floating-point text identity

JSON and YAML preserve raw NaN bits in ordinary Float32/Float64 values, including
collection values, query operands and schema defaults. The standard positive
canonical NaN keeps its existing `NaN` spelling. Other NaNs use `NaN:0x7fc00001`
for Float32 or `NaN:0x7ff8000000000001` for Float64: exactly 8 or 16 hexadecimal
digits encoding a NaN at the declared width. Finite nonzero values and infinity
keep their existing spellings. Negative zero always uses `-0.0`, including on
JavaScript where the native numeric string conversion drops its sign. This also
preserves distinct signed-zero map keys and collection reference names. JSON
quotes floating values as before.

Older text readers do not understand the explicit raw-bit form; update both
endpoints before exchanging it. Existing text containing only `NaN` cannot
recover a discarded payload. ProtoBuf and stored numeric bytes are unchanged,
so this adds no storage migration. Numeric map keys and set-item reference names
keep canonical NaN identity. JavaScript may canonicalize a NaN before a serializer
receives it; explicit text cannot recover bits already lost at that boundary.
