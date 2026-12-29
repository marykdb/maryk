# Maryk Core

Core data modeling, validation, serialization, querying and versioning APIs.

Start here when you want to understand the data contract. Stores and tools build on these APIs.

## Start Here

- [Data Design](docs/data-design.md): choose embedding, references, keys, indexes and graphs.
- [Data Model Definition](docs/datamodel.md): define typed model structures.
- [Index Design](docs/index-design.md): compose ordered and search-oriented indexes.
- [Property Types](docs/properties/README.md): supported property definitions and validation.
- [Keys](docs/key.md): compose model keys and key parts.
- [Querying](docs/query.md): typed requests, atomic change sets, serializable transactions and update streams.
- [Versioning](docs/versioning.md): historical reads and compatibility.
- [Serialization](docs/serialization/README.md): YAML/JSON/ProtoBuf for models, values, and requests.

For full navigation, see [core/docs/README.md](docs/README.md).

## Constructing objects inside Core

Keep the concrete `invoke` on the model. Existing JVM clients call that exact
method, including its return type. For one to twelve arguments, pass the typed fields in
constructor order followed by the Kotlin constructor reference.

```kotlin
val code by enum(1u, AtomicFailure::code, enum = AtomicFailureCode)
val limit by string(2u, AtomicFailure::limit)
val maximum by number(3u, UInt64, AtomicFailure::maximum)
val actual by number(4u, UInt64, AtomicFailure::actual)

override fun invoke(values: ObjectValues<AtomicFailure, Companion>) =
    values.construct(code, limit, maximum, actual, ::AtomicFailure)
```

The functions in `maryk.core.models.getters` preserve the Kotlin getter type
for scalars, embedded objects, references, MultiType, lists, sets, maps and
incrementing maps.
Here `limit` supplies `String?` and `maximum` supplies `ULong?`. A nullable
field cannot be passed to a non-null parameter. A runtime `required` flag
controls the schema independently. Constructor references are positional, so
Kotlin cannot detect a swap of two arguments with identical types.

The collection getter retains the nullability of the whole collection.
For example, the following model accepts an empty list and an absent set.
An empty set stays distinct from a missing set when reading object values.

```kotlin
data class Group(val names: List<String>, val tags: Set<String>?)

object Groups : SimpleObjectModel<Group, Groups>() {
    val names by list(1u, Group::names, StringDefinition())
    val tags by set(2u, Group::tags, StringDefinition())

    override fun invoke(values: ObjectValues<Group, Groups>) =
        values.construct(names, tags, ::Group)
}
```

The item type stays `String` for both `names.at(0u)` and `tags.item("active")`.
Use `values.read(tags)` to read a `Set<String>?` in a custom mapping.

Within Core, import `maryk.core.values.construct` to pass an existing
required list wrapper directly, as in `values.construct(filters, ::And)`.
The element type must match the constructor. For optional legacy lists,
pass the registered Kotlin getter so the argument keeps its nullability.
The typed collection DSL carries that information on the field itself.

Generic native models can bind getters to the concrete constructor result.
For example, the wire name of the reference in
`Sum` is `of`. The registered getter still identifies the right field.

```kotlin
override fun invoke(values: SimpleObjectValues<Sum<*>>): Sum<Comparable<Any>> =
    values.construct(Sum<Comparable<Any>>::reference, ::Sum)
```

A native model resolves each constructor getter on first use and reuses
the binding on later rows. Adding a field invalidates these bindings.
Each row still applies its own defaults, context and conversions. Models
that share a Kotlin class keep separate bindings. Prefer the wrapper when
available, especially when a lambda validates or transforms the getter.
A request can mix both forms, as in
`values.construct(to, ChangeRequest<IsRootDataModel>::objects, ::ChangeRequest)`.
Arguments follow Kotlin constructor order, independently of field indices.
Kotlin cannot detect two arguments of the same type in the wrong order.
Use named arguments or test the round trip with distinct values.

For example, the index descriptor `Split` stores its row format under a
different name from its constructor parameter. Use the wrapper in the
correct position so old encodings keep their original format.

```kotlin
override fun invoke(values: ObjectValues<Split, Model>) =
    values.construct(reference, on, rowFormat, ::Split)
```

For legacy wrappers, bind a conversion once on the model. The binding
checks the field owner and decodes each row with its own context.
For example, older index scans omit the exclusive-start flag.

```kotlin
private val exclusive = startKeyExclusive.orDefault(false)

override fun invoke(values: SimpleObjectValues<FetchByIndexScan>) =
    values.construct(
        index.nullable(), direction, startKey.nullable(), stopKey.nullable(),
        exclusive, ::FetchByIndexScan
    )
```

Here `.nullable()` widens the constructor argument without altering the
schema. Use it only when the legacy wrapper lost the getter's nullability.
A typed getter that already carries `?` can be passed directly.

A trailing lambda can finish the mapping when the last argument depends
on another field. In a list definition the decoded element determines the
type of the default list.

```kotlin
values.construct(required, final, minSize.nullable(), maxSize.nullable(), valueDefinition) {
    required, final, min, max, element ->
    ListDefinition(required, final, min, max, element, values(default.index))
}
```

For any number of arguments, use a regular Kotlin constructor call in the
inline block. Model fields are directly in scope, even for names such as
`dataModel` and `context`. Kotlin checks argument types and missing non-default
parameters. Explicitly map fields with defaults when stored values should
override those defaults.

```kotlin
override fun invoke(values: ObjectValues<AtomicFailure, Companion>) = values.construct {
    AtomicFailure(
        code = required(code),
        limit = optional(limit),
        maximum = optional(maximum),
        actual = optional(actual)
    )
}
```

Field reads check wrapper identity. Getter reads resolve the registered property.
Both use the registered conversions and injection context. Choose `required` or `optional` for the Kotlin argument.
This does not change schema requiredness or install defaults. For a wire type
that differs from the getter type, use an explicit read such as
`values<Bytes?>(minValue.index)` and convert it to the target key.
Keep context checks before construction. For example, a regex predicate
checks the pattern against the request policy before converting it to a
Kotlin `Regex`. A time definition needs the decoded precision before
rounding its default. Keep these steps explicit when shortening a mapping.

These helpers are internal to Core.
Application models can use the
[public constructor APIs](docs/datamodel.md#bind-an-existing-data-class).
