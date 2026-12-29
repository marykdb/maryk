# Data models

A model describes the fields of a record. In Kotlin, `Person` is the definition.
`Person.create { ... }` produces one set of values for that definition. You can
validate the values or serialize them before opening a store. For constructor-based
code, [bind an existing class](#bind-an-existing-data-class) or
[reuse a Kotlin serializer](../../serialization/README.md) for construction.
[Typed selections](typed-queries.md) reuse their field numbers to read
part of a record. Existing native graphs and value-based code remain available.

| Choose | When | Example |
| --- | --- | --- |
| [RootDataModel](#rootdatamodel) | The record needs its own key and can be queried independently. | A person or a diary entry. |
| [DataModel](#basic-datamodels) | The fields belong to a parent record and are read or changed through it. | A postal address. |
| [ValueDataModel](#valuedatamodel) | Several fixed-width fields form a single value. | A role assigned to a person for a date range. |

## Properties with Unique Identifiers

Give every [property](properties/README.md) a name and a number that is unique
within its model. Keep the number stable when you rename a field and reserve it
if you remove the field. The property number identifies the field in stored
data and ProtoBuf. A [secondary index](index-design.md) is a separate choice
that lets you look up records in a different order.

### Define a person

```kotlin
import kotlinx.datetime.LocalDate
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.date
import maryk.core.properties.definitions.string

object Person : RootDataModel<Person>() {
    val firstName by string(index = 1u)
    val lastName by string(index = 2u)
    val dateOfBirth by date(index = 3u)
}
```

### Create and validate values

Add this function to the same file. All three fields are required by default.
Validation reports missing or invalid values with a `ValidationUmbrellaException`.

```kotlin
fun main() {
    val johnSmith = Person.create {
        firstName with "John"
        lastName with "Smith"
        dateOfBirth with LocalDate(2017, 12, 5)
    }
    Person.validate(johnSmith)
    println(johnSmith { firstName }) // John
}
```

Builder blocks (`create { ... }` and `Values.copy { ... }`) run synchronously.
Use the fields of the current model inside each block. Inside an embedded block,
assign the child model’s fields even when the parent uses the same field number.
Finish construction before passing results to another thread. Mutable results
still need application-level synchronization.

## Basic DataModels

Embed an address when it belongs to a single contact. The two fields with
`index = 1u` below belong to different models. To edit the city, follow
the path from the contact through `address` to `city`.

```kotlin
import maryk.core.models.DataModel
import maryk.core.properties.definitions.embed

object Address : DataModel<Address>() {
    val streetName by string(index = 1u)
    val city by string(index = 2u)
    val zipCode by string(index = 3u)
}

object Contact : RootDataModel<Contact>() {
    val name by string(index = 1u)
    val address by embed(index = 2u, dataModel = { Address })
}
```

The remaining examples build on the imports above. Put each additional import
at the top of the file. If many records share an address that can change
independently, make it a root and store a [reference](data-design.md) instead.

## RootDataModel

A root has a [key](key.md), optional secondary indexes and a schema version.
The default key for `Person` is a random UUIDv4. After an [add](query/reads-writes.md#add),
save the key from the success status. Generating another UUID from the same
values would give you a different key.

A diary needs a different order. Group entries by person and put the newest
entry first within that group. A UUID suffix lets the same person post more
than once at the same timestamp. The secondary index creates a lookup for
each tag used by that person.

```kotlin
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.dateTime
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.definitions.index.Reversed
import maryk.core.properties.definitions.index.UUIDv4Key
import maryk.core.properties.definitions.reference
import maryk.core.properties.definitions.set

object PersonalDiaryItem : RootDataModel<PersonalDiaryItem>(
    keyDefinition = {
        Multiple(
            PersonalDiaryItem.user.ref(),
            Reversed(PersonalDiaryItem.dateOfPosting.ref()),
            UUIDv4Key,
        )
    },
    indexes = {
        listOf(
            Multiple(
                PersonalDiaryItem.user.ref(),
                PersonalDiaryItem.ref { tags.any() },
            ),
        )
    },
) {
    val user by reference(index = 1u, dataModel = { Person }, final = true)
    val dateOfPosting by dateTime(index = 2u, final = true)
    val message by string(index = 3u, minSize = 1u)
    val tags by set(index = 4u, valueDefinition = StringDefinition(maxSize = 40u))
}
```

## ValueDataModel

A value model packs its fields into a fixed number of bytes. You can use it
as a map key or an indexed value. Every component must have a fixed width,
which rules out strings, flexible byte arrays and collections.

Here the person key, role and two dates form one value. The Kotlin class
converts the fields to bytes. Its companion describes those fields and
reconstructs the class from `ObjectValues`.

```kotlin
import maryk.core.models.ValueDataModel
import maryk.core.properties.definitions.enum
import maryk.core.properties.enum.IndexedEnumComparable
import maryk.core.properties.enum.IndexedEnumDefinition
import maryk.core.properties.types.Key
import maryk.core.properties.types.ValueDataObject
import maryk.core.values.ObjectValues

enum class Role(override val index: UInt, override val alternativeNames: Set<String>? = null) :
    IndexedEnumComparable<Role> {
    Admin(1u),
    Moderator(2u),
    User(3u);

    companion object : IndexedEnumDefinition<Role>(Role::class, { entries })
}

data class PersonRoleInPeriod(
    val person: Key<Person>,
    val role: Role,
    val startDate: LocalDate,
    val endDate: LocalDate
) : ValueDataObject(toBytes(person, role, startDate, endDate)) {
    companion object : ValueDataModel<PersonRoleInPeriod, Companion>(PersonRoleInPeriod::class) {
        val person by reference(1u, dataModel = { Person }, getter = PersonRoleInPeriod::person)
        val role by enum(2u, enum = Role, getter = PersonRoleInPeriod::role)
        val startDate by date(3u, getter = PersonRoleInPeriod::startDate)
        val endDate by date(4u, getter = PersonRoleInPeriod::endDate)

        override fun invoke(values: ObjectValues<PersonRoleInPeriod, Companion>) = PersonRoleInPeriod(
            person = values(person.index),
            role = values(role.index),
            startDate = values(startDate.index),
            endDate = values(endDate.index)
        )
    }
}
```

## Evolving model references

Referenced and embedded model names are part of schema identity. Changing a
property to point at another model requires migration, including changing it to
the containing model. Recursive references follow the same identity rules.
Changing the referenced model's key byte size also requires migration of its
referencing properties. Retained keys cannot be read using a different width.

## Creating Derived DataModels

If timeline entries share a key layout but carry different kinds of data,
use a multi-type property. Each case has a stable numeric identifier and its
own definition. This example stores a short note or a longer link as text.
For structured cases, use embedded definitions as the payloads.

```kotlin
import maryk.core.properties.definitions.multiType
import maryk.core.properties.enum.MultiTypeEnum
import maryk.core.properties.enum.MultiTypeEnumDefinition

enum class TimelineItemType(
    override val index: UInt,
    override val definition: StringDefinition,
) : IndexedEnumComparable<TimelineItemType>, MultiTypeEnum<String> {
    Note(1u, StringDefinition(maxSize = 280u)),
    Link(2u, StringDefinition(maxSize = 2048u));

    override val alternativeNames: Set<String>? = null

    companion object : MultiTypeEnumDefinition<TimelineItemType>(
        TimelineItemType::class, { entries }
    )
}

object TimelineItem : RootDataModel<TimelineItem>(
    keyDefinition = {
        Multiple(
            Reversed(TimelineItem.dateOfPosting.ref()),
            TimelineItem.item.typeRef(),
            UUIDv4Key,
        )
    }
) {
    val dateOfPosting by dateTime(index = 1u, final = true)
    val item by multiType(index = 2u, final = true, typeEnum = TimelineItemType)
}
```

The type identifier participates in the key, so the item is final. If users
need to change the type, keep it out of the key and consider a secondary index.

## Bind an existing data class

Choose the model by how Maryk will use the data.

- `DataModel` describes embedded values without a DTO.
- `RootDataModel` owns the key, indexes and version of an independently stored row.
  `RootObjectDataModel` adds the same conversion contract through `MappedModel`.
- `ObjectDataModel<D, M>` maps an embedded DTO. The constructor selects native getters or a numbered layout.

Use the getter overloads from `maryk.core.models` for native fields. Both
mapped classes infer requiredness from the Kotlin getter. Keys, indexes and
queries use the original Maryk wrappers.

```kotlin
import maryk.core.models.RootObjectDataModel
import maryk.core.models.mappedConstructor
import maryk.core.models.number
import maryk.core.models.string
import maryk.core.properties.types.numeric.UInt32

data class Entry(val id: UInt, val note: String?)

object Entries : RootObjectDataModel<Entry, Entries>(
    mappedConstructor { Entry(it[Entry::id], it[Entry::note]) },
    keyDefinition = { Entries.id.ref() }
) {
    val id by number(1u, UInt32, Entry::id, final = true)
    val note by string(2u, Entry::note, maxSize = 100u)
}
```

### Reuse an object declaration for storage

When the wire and embedded storage fields agree, define them once. This
example reuses `Entry` and the getter imports above.

```kotlin
import maryk.core.models.ObjectDataModel
import maryk.core.models.get

object Transport : ObjectDataModel<Entry, Transport>(
    Entry::class, mappedConstructor { Entry(it[Entry::id], it[Entry::note]) }
) {
    val id by number(1u, UInt32, Entry::id)
    val note by string(2u, Entry::note, maxSize = 100u)
}

val entry = Entry(7u, null)
val message = Transport.encode(entry)  // ObjectValues
val row = Transport.toValues(entry)    // Values
val id: UInt = row[Entry::id]
val note: String? = message[Entry::note]
val restored: Entry = Transport.fromValues(row)
```

A root can embed the same declaration directly. For a DTO with a property
`val entry: Entry?`, use `val entry by embed(3u, Transport, Post::entry)` in
`RootObjectDataModel<Post, Posts>` with `maryk.core.models.embed`. A classic
`RootDataModel` uses `val entry by embed(3u, Transport, required = false)`
with `maryk.core.properties.definitions.embed`. Check the child schema name
as well as the field bytes when replacing an existing embedded model.

The storage view is cached per object model. It uses the object schema name,
field numbers, names, aliases and native definitions. Nested object fields
use embedded values with their own child model. A single getter reads only
that field. Reading an embedded DTO constructs the child. Use the existing
projection API when a field may be unselected and you need its selection status.

For an explicit persisted name or representation, use the same
`ObjectDataModel<D, M>` with `mappedLayout()` from the optional Serialization module.
Its object serializer and datastore use the same numbered fields. Use
`mapping(name, ...)` to bind a separate representation. Parameterized layouts
need a concrete serializer before use. A handwritten decoder, custom serializer,
conversion callbacks or embedded defaults can require a separate native
`DataModel` with explicit bindings. Check the stored schema before replacing
an existing mapping. Use `RootObjectDataModel` for keys, indexes and versions.

The getter functions in `maryk.core.models` cover `string`, `boolean`, `number`, `decimal`, `date`, `time`,
`dateTime`, `geoPoint`, `fixedBytes`, `flexBytes`, `enum`, `valueObject`, `list`,
`set`, `map`, `incrementingMap`, `multiType`, `reference` and `embed`. Use a child
object model for an object field and a child mapped model for embedded values.
Use native definitions for custom conversions and specialized storage options.

A manual constructor controls which DTO members are used. Core checks that
every registered property has a binding. Checking for omitted DTO members,
including defaulted members, requires a descriptor such as the one supplied
by `serializedConstructor()` in the optional Serialization module.

Both object model types implement `DtoModel<D, Row>`. Use `model.field(Entry::note)`
to look up a getter and its persisted name and index. Shared code can round-trip
complete rows without casting.

```kotlin
fun <D : Any, Row : Any> roundTrip(model: DtoModel<D, Row>, dto: D): D =
    model.decode(model.encode(dto))
```

`ObjectDataModel` keeps its object serializer and `ObjectValues`. A mapped model
keeps the datastore's `Values`. Only a root declares its own key and indexes.
Keep partial reads as values or projections. Existing object models can keep
overriding `invoke(ObjectValues)`, including custom conversions and lambda
getters. For automatic construction, pass a constructor after the object class
and bind each property with a Kotlin property reference. Completeness is
checked on first use with a serialized constructor. Lambda getters cannot be
looked up by property reference. Automatic models infer requiredness from the
getter type. The original definition imports still default to
required fields, including nullable Kotlin getters.

### Typed getters for object models

Import the functions you need from `maryk.core.models.getters` to infer
requiredness from Kotlin properties in object models. This
works on both `ObjectDataModel` and `TypedObjectDataModel` in Core.

```kotlin
import maryk.core.models.ObjectDataModel
import maryk.core.models.getters.number
import maryk.core.models.getters.string
import maryk.core.properties.types.numeric.UInt32
import maryk.core.models.mappedConstructor

data class Entry(val id: UInt, val note: String?) {
    companion object : ObjectDataModel<Entry, Companion>(
        Entry::class,
        mappedConstructor { Entry(it[Entry::id], it[Entry::note]) }
    ) {
        val id by number(1u, UInt32, Entry::id)
        val description by string(7u, Entry::note, maxSize = 120u)
    }
}
```

For a DTO annotated with `@Serializable`, the optional serialization adapter can build
it without a manual field list. Import `maryk.serializedConstructor` and use
`ObjectDataModel<Entry, Companion>(serializedConstructor())` with the same
getters. The adapter checks every serialized property, including properties
with defaults. It does not choose Maryk field numbers. Use `mappedConstructor`
in Core when no Kotlin serializer is available or construction needs custom logic.

Here `values[Entry::id]` returns `UInt` and `values[Entry::note]` returns
`String?`. The registered getter identifies the field even when its stored
name is `description`. The decoder uses the existing field conversion and
fails for an unregistered getter. A lambda such as `{ it.note }` has no
property identity. Keep the existing index read for such a conversion.

When switching imports, compare the stored required flag with the Kotlin
type. For example, a nullable DTO property can still be mandatory in an
existing schema. Keep the original definition for that field, using an
import alias if needed. The two styles can coexist in one model. Custom
delegates can also use the getter read when they register the original
property reference unchanged.

### Mapping multiple representations

For a serializable class with multiple representations the optional serialization
module provides `ObjectDataModel<Details, DetailsModel>(mappedLayout())`.
Its getter functions from `maryk` expose typed DTO references. Use separate
`mapping(name, ...)` calls for different storage adapters. A generic declaration
uses `parameterizedLayout` and a concrete serializer at each binding site.

For native object fields, use a constructor and the Core getter imports.
A root can embed this declaration using `embed(1u, Labels, Item::label)`.
For a list, map or MultiType branch, use `EmbeddedValuesDefinition(dataModel = Labels)`.
The native row type is `StoredValues<Label, Labels>`.

```kotlin
import maryk.core.models.ObjectDataModel
import maryk.core.models.mappedConstructor
import maryk.core.models.string

data class Label(val text: String)

object Labels : ObjectDataModel<Label, Labels>(
    Label::class, mappedConstructor { Label(it[Label::text]) }
) {
    val text by string(1u, Label::text)
}
```

The example needs no serializer or generated sources. Every native field must
be bound. Kotlin checks getter types. The explicit constructor must account for
any DTO-only defaults itself. For a DTO with a serializer the optional
[serialization adapter](../../serialization/README.md#map-a-classic-model-directly) checks
the full serialized field set. Decode complete records only. Use typed
selections to distinguish unselected fields from missing stored values.

### Keep an existing model base class

A classic model can implement `MappedModel` directly. This is useful when
a project already has a base class above `RootDataModel` or `DataModel`.
Declare the bindings before the getters. Use the same DTO in another model
with different field numbers when the two layouts have separate lifecycles.

```kotlin
import maryk.core.models.*

data class Note(val text: String)

object Notes : RootDataModel<Notes>(), MappedModel<Notes, Note> {
    override val bindings = bindDto { Note(it[Note::text]) }
    val text by string(1u, Note::text, maxSize = 100u)
}

val row = Notes.encode(Note("tea"))
val note = Notes.decode(row)
```

`RootObjectDataModel` provides these bindings directly. A mapped constructor still supplies the DTO creation step. No
compiler plugin, serializer or generated record is needed for this example.

## Check a schema before opening a store

Validate the actual declarations in a common test. Keep a previous schema
fixture independent of the current code, for example definitions loaded from
the last released schema and paired with the original store IDs.

```kotlin
import maryk.core.models.IsRootDataModel
import maryk.core.models.migration.checkCompatibility
import maryk.core.models.migration.validateSchema
import maryk.core.query.orders.ascending
import maryk.core.query.orders.checkOrder

fun checkPeople(previous: Map<UInt, IsRootDataModel>) {
    val current = mapOf(1u to Person)
    current.values.validateSchema()
    val statuses = current.checkCompatibility(previous)
    println(statuses.keys)
    Person.checkOrder(Person.name.ref().ascending())
}
```

The example assumes an index beginning with `Person.name`. Pass the complete
set of registered models. The map overload guards the association between IDs
and storage names. The collection overload matches by storage name only.
Both compare evaluated definitions, including embedded fields and reservations.
A removed model or a required migration raises an error. Compatible changes
return a `MigrationStatus` per model, including any index rebuild work.

For a new project, use `validateSchema()` alone. Compatibility already runs
validation. Pass `requireUnchangedConstraints = true` to flag changes to size
bounds, value bounds and regular expressions even when they relax a rule.
For rollback, compare in the reverse direction as well. A relaxed
constraint can accept data that an older reader rejects. A schema test cannot
prove that every existing row satisfies a new constraint or that a custom
conversion preserves its meaning.

Changing a required field to optional publishes the relaxed schema before
writers can omit that field. This also applies to embedded models. Restoring
the required definition then needs a migration. Backfill missing values
before tightening the constraint.
