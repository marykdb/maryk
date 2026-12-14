# Serialization

A **model** describes the fields, a set of **values** contains the data for one
record, and a **request** tells a store what to do. Choose which of the three
you need to send. A service that already knows the model can receive just the
values.

## Choosing a format

| Format | Good fit | What the reader needs |
| --- | --- | --- |
| [JSON](json.md) | API payloads and browser integrations. | Field names and their expected types. |
| [YAML](yaml.md) | Editable examples, configuration and model definitions. | A reader that understands any Maryk tags and complex keys you use. |
| [ProtoBuf](protobuf.md) | Compact binary messages between applications. | Matching field numbers and wire types, plus the payload length. |

## Round-trip the same user in three formats

This complete Kotlin example uses Maryk Core. Each read produces values for
the same `User` model. The JSON and YAML paths share a serializer but use
different writers and readers. ProtoBuf writes to a byte array sized for the
message.

```kotlin
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.string
import maryk.core.protobuf.WriteCache
import maryk.core.yaml.MarykYamlReader
import maryk.yaml.YamlWriter

object User : RootDataModel<User>() {
    val username by string(index = 1u, final = true, unique = true)
    val email by string(index = 2u, unique = true)
}

fun main() {
    val userValues = User.create {
        username with "john.smith"
        email with "john.smith@example.org"
    }
    User.validate(userValues)

    val json = User.Serializer.writeJson(userValues)
    val fromJson = User.Serializer.readJson(json)

    val yaml = buildString {
        User.Serializer.writeJson(userValues, YamlWriter { append(it) })
    }
    var position = 0
    val reader = MarykYamlReader { yaml.getOrNull(position++) }
    val fromYaml = User.Serializer.readJson(reader)

    val cache = WriteCache()
    val size = User.Serializer.calculateProtoBufLength(userValues, cache)
    val bytes = ByteArray(size)
    var offset = 0
    User.Serializer.writeProtoBuf(userValues, cache, { bytes[offset++] = it })
    offset = 0
    val fromBytes = User.Serializer.readProtoBuf(size, { bytes[offset++] })

    check(fromJson == userValues && fromYaml == userValues && fromBytes == userValues)
    println(fromBytes { username }) // john.smith
}
```

## Models and requests

- **Model definitions.** Use JSON or YAML for a [model](../datamodel.md)
  that someone will read and review. Maryk can also encode a root model
  definition in ProtoBuf using `RootDataModel.Model` and a
  `DefinitionsConversionContext`. The [generator](../../../generator/README.md)
  exports a Proto3 schema when another system needs a `.proto` file.
- **Requests and responses.** Register the models in a `RequestContext`
  so the reader can resolve model names and references. A
  [Requests](../../src/commonMain/kotlin/maryk/core/query/requests/Requests.kt)
  envelope carries several operations. To make changes commit together,
  [choose a write boundary](../query.md#choosing-a-write-boundary).
- **Kotlin objects.** Use `writeObjectAsJson` for JSON and YAML.
  For ProtoBuf, use `calculateObjectProtoBufLength` followed by
  `writeObjectProtoBuf`. Convert the decoded `ObjectValues` back to an
  object with `toDataObject()`.

## Reducing message size and memory use

| Technique | How it helps |
| --- | --- |
| **Stable property indexes** | Each property has a stable `UInt` index. Encoders write compact tags without reflection, and decoders can skip unknown fields safely. See [Versioning](../versioning.md). |
| **Streaming encoders/decoders** | YAML and JSON use streaming writers/readers, avoiding large intermediate trees. See the module docs for [YAML](../../../yaml/README.md) and [JSON](../../../json/README.md). |
| **ProtoBuf write cache** | Compute size once with `calculateProtoBufLength` and stream to a byte sink using `writeProtoBuf` and `WriteCache`. |
| **Select just what you need** | Query using property reference graphs to return only required fields before serialization. See [Selecting with Graphs](../reference-graphs.md). |

## Floating-point values

JSON and YAML retain signed zero and supported NaN bit patterns. Explicit NaN
payload text requires compatible readers, and JavaScript may discard payload bits
before serialization. See [floating-point text identity](json.md#floating-point-text-identity)
for representations and compatibility limits.

## Related Topics

- [Properties](../properties/README.md)
- [Property References](../properties/references.md)
- [Versioning](../versioning.md)
