# YAML Serialization

Use YAML for hand-edited data and definitions that use Maryk tags and complex keys.
These examples use the `User` model and `userValues` from the
[serialization example](README.md#round-trip-the-same-user-in-three-formats).
Use the [YAML module](../../../yaml/README.md) for output and
`MarykYamlReader` for Maryk-specific tags.

## Model Definition Example

This is the schema. It defines which fields each user can have.

```yaml
name: User
version: 1.0
key: !UUIDv4
? 1: username
: !String { required: true, final: true, unique: true }
? 2: email
: !String { required: true, final: false, unique: true }
```

## Data Example

The values for one user contain only the field names and their values.

```yaml
username: john.smith
email: john.smith@example.org
```

Maryk serializers use the JSON-like reader/writer interface for both JSON and YAML.
Pass `YamlWriter` or `MarykYamlReader` to `Serializer.writeJson` / `readJson`;
there are no separate `writeYaml` / `readYaml` model methods.

## Serialize Values to YAML
```kotlin
import maryk.yaml.YamlWriter

val out = StringBuilder()
User.Serializer.writeJson(userValues, YamlWriter { out.append(it) })
```

## Deserialize Values from YAML
```kotlin
import maryk.core.yaml.MarykYamlReader

val yamlString = out.toString()
var position = 0
val reader = MarykYamlReader { yamlString.getOrNull(position++) }
val values = User.Serializer.readJson(reader)
```

Explicit flow collections require their closing `}` or `]`, including after a
tag or anchor. Default order mappings such as `!Desc {}` must be empty and
complete; nonempty mappings are rejected instead of silently discarding fields.

## When to quote text

Quote a username such as `'0123'`. The YAML reader treats bare `0123` as
the octal number 83, so the `User` model rejects it as a username. The same
rule applies to text that looks like a boolean or date. Bare `null` is a
null value. Use `'null'` for those four letters. `YamlWriter`
adds the necessary quotes when you serialize a string.

A timestamp with an offset is converted to UTC. For example,
`2001-12-15 2:59:43.1 +5:30` becomes `2001-12-14T21:29:43.100`.
Quote the original value to preserve its spelling and offset as text.

## Interoperability

- YAML works well for human‑authored content and demos. For production transport, prefer ProtoBuf or JSON.

## Related

- [Properties](../properties/README.md)
- [Field selections](../field-selections.md)

## Requests & Responses

YAML can also carry store requests and responses. Use the `Requests` envelope to send multiple operations in one payload, and provide a `RequestContext` so names and references resolve correctly.

### Example: Serialize a Get request

Use the key from a successful `User` add as `userKey`. Put the imports at the top of the file.

```kotlin
import maryk.core.query.dsl.select
import maryk.core.query.dsl.unaryPlus
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.query.DefinitionsContext
import maryk.core.query.RequestContext
import maryk.core.query.requests.Requests
import maryk.core.query.requests.get
import maryk.yaml.YamlWriter

// Build a request: get one user by key and only select username
val req = Requests(
    User.get(
        userKey,
        select = User.select { +username }
    )
)

// Build a context with known models
val defs = DefinitionsContext().apply {
    dataModels["User"] = DataModelReference(User)
}
val ctx = RequestContext(defs)

// Write YAML
val out = StringBuilder()
Requests.Serializer.writeObjectAsJson(req, YamlWriter { out.append(it) }, ctx)
```

### Example: Read a ValuesResponse from YAML

Decode the response from the store in a separate function. Use the context
imports from the request example and supply the response as `yamlString`.

```kotlin
import maryk.core.query.responses.ValuesResponse
import maryk.core.yaml.MarykYamlReader

val it = yamlString.iterator()
val reader = MarykYamlReader { if (it.hasNext()) it.nextChar() else null }
val ctx = RequestContext(DefinitionsContext(mutableMapOf("User" to DataModelReference(User))))

// Parse a typed response
val response = ValuesResponse.Serializer.readJson(reader, ctx).toDataObject()
```

Batched requests run in order and stop at the first failure. Earlier writes can remain committed. Use an explicit [write boundary](../query.md#choosing-a-write-boundary) when all writes must commit together.
