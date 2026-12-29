# ProtoBuf Transport

Maryk encodes binary messages directly from the property numbers in a model.
Start with the [complete Kotlin example](README.md#round-trip-the-same-user-in-three-formats)
to see the same user encoded as JSON, YAML and ProtoBuf.

## What You Can Serialize

| Payload | Use |
| --- | --- |
| Data | values for any RootDataModel. |
| Requests & Responses | compactly encode `Requests` envelopes and typed responses for store interactions. |
| Models | Maryk can encode a root model with `RootDataModel.Model` and `DefinitionsConversionContext`. Use the [generator](../../../generator/README.md) for a Proto3 schema that other tools can read. |

## When to Use
- Service‑to‑service or store transport where both ends are Maryk‑aware.
- Large payloads and latency‑sensitive paths that benefit from compact binary.

## How It Works

### Key–Value Pairs
ProtoBuf messages consist of key–value pairs. Each key combines a field tag (here: the property’s stable index) with a wire type that defines how the value is encoded. The [Properties documentation](../properties/README.md) lists the encoding used for each property type.

### Wire Types
Maryk uses the standard ProtoBuf wire types:

| Wire type | Representation |
| --- | --- |
| VarInt | variable‑length integers for numeric values. |
| Length‑Delimited | values prefixed by byte length; also used for embedded messages. |
| 32‑bit | fixed‑width 4‑byte values. |
| 64‑bit | fixed‑width 8‑byte values. |

For background details and examples, see the official [ProtoBuf encoding documentation](https://developers.google.com/protocol-buffers/docs/encoding).

### Embedded messages

An embedded object or embedded values property is a length-delimited field.
Its payload contains the nested model's fields, each with its own property index
and wire type. The outer length is the byte size of that payload.

The decoder limits nesting to 128 length-bounded frames. Embedded messages, map
entries, and typed values can each add a frame.

## Optimized Writing
- Precompute message size for buffer allocation: `calculateProtoBufLength(values, cache)`.
- Use `WriteCache` to reuse computed sizes across nested values.
- Write directly to a byte sink.

### Example: Serialize to Bytes
Use the `userValues` from the [serialization overview](README.md). The length
and write calls must share a cache and operate on the same values.

```kotlin
import maryk.core.protobuf.WriteCache

val cache = WriteCache()
val byteLength = User.Serializer.calculateProtoBufLength(userValues, cache)
val bytes = ByteArray(byteLength)
var offset = 0
User.Serializer.writeProtoBuf(userValues, cache, { bytes[offset++] = it })
```

### Example: Deserialize from Bytes
```kotlin
offset = 0
val values = User.Serializer.readProtoBuf(byteLength, { bytes[offset++] })
check(values == userValues)
```

## Compatibility and Versioning

Keep property indexes stable and upgrade both transport endpoints when introducing
new wire representations. The current source branch adds framing and presence
rules that older readers do not always understand.

### NANOS DateTime compatibility

NANOS DateTime uses a framed seconds/nanos message. Known legacy scalar fields can
be read, but packed legacy collections need authoritative source-format metadata.
See [NANOS compatibility](protobuf-compatibility.md#nanos-datetime-compatibility).

### Repeated map entries

A complete entry replaces an earlier entry for the same key. Repeated fields
inside that entry follow its collection, message and typed-case continuation rules.
See [repeated entries](protobuf-compatibility.md#repeated-map-entries).

### Complete collection values and empty presence

Empty and absent collections have distinct encodings. Older/generated readers may
skip Maryk presence markers. See [collection compatibility](protobuf-compatibility.md#complete-collection-values-and-empty-presence)
before exchanging empty values or collection-valued incrementing-map commands.

## Tips
- Combine with field selections to serialize only required fields, reducing bytes on the wire. See [Field selections](../field-selections.md).
- Length‑delimited embedded values make nested selections efficient.

## Related
- [Serialization Overview](../serialization/README.md)
- [Data Models](../datamodel.md)
- [Properties](../properties/README.md)

## Requests & Responses

Use a `Requests` envelope and a shared `RequestContext` to compute the
payload size and write a batch. The example uses the key from a successful
add as `userKey` and writes each byte to `byteSink.write(Byte)`.

### Example: Serialize a batched Requests payload
```kotlin
import maryk.core.query.dsl.select
import maryk.core.query.dsl.unaryPlus
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.protobuf.WriteCache
import maryk.core.query.DefinitionsContext
import maryk.core.query.RequestContext
import maryk.core.query.requests.Requests
import maryk.core.query.requests.get
import maryk.core.query.requests.scan

val req = Requests(
    User.get(userKey, select = User.select { +username }),
    User.scan(select = User.select { +username })
)

// Context with known models
val defs = DefinitionsContext().apply { dataModels["User"] = DataModelReference(User) }
val ctx = RequestContext(defs)

val cache = WriteCache()
val byteLength = Requests.Serializer.calculateObjectProtoBufLength(req, cache, ctx)
Requests.Serializer.writeObjectProtoBuf(req, cache, byteSink::write, ctx)
```

### Example: Deserialize a ValuesResponse

Read a single values response in a separate function. Use the response
length for `byteLength`, a `byteSource.read()` that returns the next byte
and the context imports above.

```kotlin
import maryk.core.query.responses.ValuesResponse

val ctx = RequestContext(DefinitionsContext(mutableMapOf("User" to DataModelReference(User))))
val resp = ValuesResponse.Serializer.readProtoBuf(byteLength, byteSource::read, ctx).toDataObject()
```

Batched requests run in order and stop at the first failure. Earlier writes can remain committed. Use an explicit [write boundary](../query.md#choosing-a-write-boundary) when all writes must commit together.

For batched requests, ProtoBuf encodes injected references at the envelope level.
`RequestContext` records them while the serializer computes the payload size.
