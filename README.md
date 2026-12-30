[![GitHub license](https://img.shields.io/badge/license-Apache%20License%202.0-blue.svg?style=flat)](https://www.apache.org/licenses/LICENSE-2.0)
[![Download](https://img.shields.io/maven-central/v/io.maryk/maryk-core)](https://central.sonatype.com/artifact/io.maryk/maryk-core)

# Maryk: Kotlin Multiplatform Data Modeling and Storage

Maryk is a Kotlin Multiplatform library for typed data models and versioned storage.
Define a model with Kotlin delegates. Use its fields to validate a value, query just
the parts you need, change a nested property and read an earlier revision.

Start with Core and a store. Use [typed paths](core/docs/query.md#select-fields-without-generating-records)
for projections, filters and ordering directly on classic models. Add
[Kotlin records](serialization/README.md) per model when you need a serializer-backed constructor or
a mapping to an existing transport type. Services, session-aware clients and
offline synchronization are optional. The application controls authorization
and decides what leaves the store.

Use Maryk when you want:

- One schema shared by clients, servers, tools, and tests.
- Stable binary-compatible property indexes instead of reflection-heavy runtime mapping.
- Version-aware storage: historic reads, change queries, update streams, and efficient sync.
- Typed queries and mutations, atomic change sets, and serializable transaction scopes over the same models.
- One request API across in-memory, browser IndexedDB, embedded RocksDB, distributed FoundationDB, and remote stores.
- Portable JSON, YAML, and ProtoBuf serialization built from the same model definitions.

Maryk is a good fit for local-first apps, cross-platform products, Kotlin-heavy backends, tools that need typed data files, and systems where schema evolution and incremental sync matter.

Start with the [Maryk documentation](https://maryk.io/). Source docs live in this repository and the website is maintained in `website/`.

Use the [typed request API](https://maryk.io/querying/) for application reads, writes, history, and sync. [SQL](https://maryk.io/querying/sql/) adds reporting, ad hoc queries, and tabular integrations.

## What a successful request guarantees

- **Writes** — An ordinary multi-record request can partially succeed. Check each status. Use an [atomic request](core/docs/query/atomic.md) for a known set of changes or a [transaction](core/docs/query/transactions.md) when writes depend on reads.
- **Power loss** — RocksDB's default `AsyncWal` may acknowledge a commit before its log reaches durable storage. Choose `SyncWal` when the caller must wait for a log sync; see [write acknowledgements](store/rocksdb/documentation/configuration.md#write-acknowledgements).
- **Lost replies** — A write may have committed even if the caller timed out. [Resolve the outcome](store/README.md#if-a-write-loses-its-reply) before submitting another write.
- **Paging** — A [scan cursor](core/docs/query/reads-writes.md#scan) preserves your position. Each page can see later commits. Use a fixed `toVersion` when paging through retained history.
- **Recovery** — A hard delete erases even retained record history on persistent stores. Use soft deletion for reversible removal and [backups](store/shared/docs/backup-restore.md) for recovery outside the live store.

## Getting Started

These docs describe the current source branch. When using a published artifact,
read the matching release tag and use the same version for every Maryk module.

Add the core dependency:

```kotlin
repositories {
    mavenCentral()
}

dependencies {
    implementation("io.maryk:maryk-core:<maryk-version>")
}
```

Define a model:

```kotlin
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.date
import maryk.core.properties.definitions.string
import kotlinx.datetime.LocalDate

object Person : RootDataModel<Person>() {
    val firstName by string(index = 1u)
    val lastName by string(index = 2u)
    val dateOfBirth by date(index = 3u)
}

fun main() {
    val johnSmith = Person.create {
        firstName with "John"
        lastName with "Smith"
        dateOfBirth with LocalDate(2017, 12, 5)
    }
    Person.validate(johnSmith)

    val json = Person.Serializer.writeJson(johnSmith, pretty = true)
    println(json)
    val fromJson = Person.Serializer.readJson(json)
    println(fromJson { firstName })
}
```

[Getting Started](website/src/content/docs/getting-started.mdx) covers Core and choosing a store.
To save a record, edit it and read the earlier version, run the
[First Store Tutorial](website/src/content/docs/tutorials/first-store.mdx) in a fresh project.
It uses a two-field `Person` model and shows how to reopen the saved data in the desktop app.

## Storage Engines

- [Memory](store/memory/README.md): in-memory, non-persistent, best for tests and fast local feedback.
- [IndexedDB](store/indexeddb/README.md): persistent browser storage for JS and WasmJS apps.
- [RocksDB](store/rocksdb/README.md): embedded persistent storage for desktop, mobile, and single-node server use.
- [FoundationDB](store/foundationdb/README.md): distributed transactional storage on supported platforms with `libfdb_c`.
- [Remote Store](store/remote/README.md): expose a local Maryk store over HTTP and optionally SSH-tunnel it.

See [store/README.md](store/README.md) for the decision guide.

## Platform Support

Platform support varies by module. The Kotlin/Native macOS target is ARM64.

- Core modeling, validation, querying, SQL, JSON/YAML serialization, generator support, Memory Store, shared store logic, test models, and test helpers target JVM, Android, JS, WasmJS, Linux x64 and ARM64, Windows, iOS, macOS, watchOS, tvOS, and Android Native.
- IndexedDB Store targets JS browser and WasmJS browser for persistent browser storage.
- File IO targets JVM, Linux x64 and ARM64, Windows, iOS, macOS, watchOS, tvOS, and Android Native.
- RocksDB Store targets JVM, Android, Linux x64 and ARM64, Windows, iOS, macOS, watchOS, tvOS, and Android Native through the `rocksdb-multiplatform` bindings.
- FoundationDB Store targets JVM, Linux x64 and ARM64, and macOS where the FoundationDB client library (`libfdb_c`) is available.
- Remote Store targets JVM, Linux x64 and ARM64, and macOS.
- CLI native binaries target Linux x64 and macOS, with JVM execution also available.
- The desktop App runs on the JVM.

## Documentation Map

- [Core](core/README.md) – Data models, property types, keys, queries, versioning, serialization.
- [Library](lib/README.md) – Shared utilities for things like Strings and ByteArrays.
- [File](file/README.md) – Minimal cross-platform file IO layer used by tooling and stores.
- [SQL (optional)](sql/README.md) – Bounded SQL queries and mutations for reporting, ad hoc queries, and tabular integrations.
- [JSON](json/README.md) & [YAML](yaml/README.md) – Streaming parsers and writers.
- [Generator](generator/README.md) – Code generation from YAML and JSON models.
- [Kotlin serialization and object mappings](serialization/README.md) – Bind existing transport types to numbered fields and validate their mappings.
- [Test Library](testlib/README.md) – Testing utilities and helpers.
- [CLI](cli/README.md) – Interactive terminal client for browsing and editing stores.
- [App](app/README.md) – Desktop UI for browsing and editing stores.
- **Stores**:
  - [Shared](store/shared/README.md) – Shared logic for building stores.
  - [Memory](store/memory/README.md) – In-memory store (non-persistent).
  - [IndexedDB](store/indexeddb/README.md) – Persistent browser store for JS and WasmJS.
  - [RocksDB](store/rocksdb/README.md) – Persistent, high-performance store.
  - [FoundationDB](store/foundationdb/README.md) – Persistent, scalable transactional store (multiplatform where `libfdb_c` is available).
  - [Remote](store/remote/README.md) – HTTP/SSH gateway and client for remote access.
  - [Tests](store/test/README.md) – Common tests to ensure store reliability.

## Repository Development

Requires JDK 21. Confirm with `java -version` before running Gradle.

Useful commands:

```bash
./gradlew jvmTest
./gradlew :store:memory:jvmTest
./gradlew :cli:jvmTest
cd website && yarn build
```

When editing website pages generated from repository docs, update the source file listed in [website/README.md](website/README.md).

## Contributing

Issues, discussions, docs fixes, examples, store improvements, and PRs are welcome. Good first contributions usually live in docs, examples, tests, CLI/App workflows, or store-specific edge cases.
