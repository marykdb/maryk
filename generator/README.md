# Maryk Generator

Generate Kotlin and Proto3 source from Maryk model definitions. Choose one
generation path per schema:

- call the multiplatform generator library directly;
- use the Gradle plugin for JVM, Android, or Kotlin Multiplatform builds.

## Generator library

Read a canonical Maryk YAML definition:

```kotlin
val yaml = """
name: Person
? 1: username
: !String { required: true, final: true, unique: true }
""".trimIndent()

val reader = MarykYamlReader(yaml)
val context = DefinitionsConversionContext()

val model = RootDataModel.Model.Serializer.readJson(reader, context).toDataObject()
```

## Generate Kotlin

```kotlin
model.generateKotlin("package.name") { kotlinCode ->
    // write kotlinCode
}
```

When generating several models into one package, pass the same `GenerationContext`
to each call. Inline enums, including those inside collections and maps, are emitted
once. Conflicting definitions with the same enum name fail generation. The Gradle
plugin shares this context automatically across its input schemas.

Generated Kotlin uses `Model.create(setDefaults = false) { … }` for embedded
defaults. This preserves the fields in the schema, including the absence of an
optional field that has its own default. Typed defaults use the public enum
case operator, for example `Variant.Count(23L)`. An enum bound or default
outside the declared cases retains its original index and name through the
generated unknown-case constructor. Regenerate sources that still
call `TypedValue(...)` or refer to `Model.Properties`.

## Generate Proto3 schema

Use a generation context to avoid duplicate enum/submodel output.

```kotlin
val generationContext = GenerationContext()

model.generateProto3Schema(generationContext) { protoSchema ->
    // write protoSchema
}
```

Nanosecond `Time` fields use `uint64` to preserve the full time of day; second and
millisecond fields use `uint32`. Regenerate older Proto3 schemas before exchanging
nanosecond time values beyond the first few seconds of the day. Nanosecond
`DateTime` fields use a message with `seconds` and `nanos`; maps with these keys
use repeated entry messages. Generated helper names are checked for collisions.
Generated scalar fields outside standard maps and oneofs use explicit presence.
Regenerate schemas when round-tripping explicitly set defaults such as zero,
false, or an empty string through a Proto3 client.

Generated collection fields have a companion optional bytes field named
`maryk_empty_<tag>`. To send an explicitly empty collection, set that
field to empty bytes and leave the collection field unset. Leave both
unset to send an absent collection. The companion field preserves empty
collection values through a generated client's binary round trip.

The library APIs remain useful when the caller owns file discovery or output.
The Gradle integration uses the same parser and Kotlin generator.

## Gradle plugin

Add the Maryk plugin to the Gradle project that owns the schemas. The example
assumes a Kotlin/JVM project. Make Maven Central available for plugin and
dependency resolution in the build. Keep the Kotlin plugin declaration in your
existing build configuration.

```kotlin
plugins {
    id("io.maryk.generator") version "<maryk-version>"
}

dependencies {
    implementation("io.maryk:maryk-core:<maryk-version>")
}

marykGenerator {
    schemas.from("src/main/maryk")
    packageName.set("com.example.models")
    outputDirectory.set(layout.buildDirectory.dir("generated/maryk"))
    baselineDirectory.set(layout.projectDirectory.dir("schemas/baseline"))
}
```

`marykGenerateModels` recursively discovers `.yaml`, `.yml`, and `.json`
schemas, orders them by normalized path, generates stable `<Model>.kt` files,
and removes stale files only from its managed output directory. The first run
creates a `.maryk-generator-output` ownership marker; later runs refuse to
replace a non-empty directory without that marker. Use a dedicated generated
directory (normally under `build/`), never a source or project root; an output
directory itself cannot be a symbolic link.

Maryk wires the output into `main` for Kotlin/JVM and Android projects with
Kotlin support, or into `commonMain` for Kotlin Multiplatform. Apply the relevant
project plugin in the same Gradle project to enable this wiring. Declare the
`maryk-core` dependency in `commonMain` for Multiplatform. To generate sources
without compiling them, apply only the Maryk plugin and run
`./gradlew marykGenerateModels`.

Generation fails with the schema path and reason for missing input, malformed
definitions, or duplicate model names. Generated source is cacheable and
up-to-date when schemas, package, output, and generator version are unchanged.

## Compatibility baseline

Baselines are normal Maryk schema files. They are never changed by a check.

```bash
# Explicitly copy the current schemas into schemas/baseline.
./gradlew marykUpdateSchemaBaseline

# Compare current models against that baseline.
./gradlew marykCheckSchemaCompatibility
```

The comparison calls Maryk's existing candidate-against-stored migration rules.
Safe optional additions pass. Required additions, incompatible property changes,
and removals without the required reserved index/name declarations fail with
model/property-specific reasons. A current model with no matching baseline is a
compatible new model. A baseline model missing from current schemas fails by
default; allow intentional model removal explicitly:

```kotlin
marykGenerator {
    allowRemovedModels.set(true)
}
```

Commit baseline updates only after reviewing the compatibility result.
