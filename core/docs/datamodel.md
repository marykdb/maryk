# Data models

A model describes the fields of a record. In Kotlin, `Person` is the definition.
`Person.create { ... }` produces one set of values for that definition. You can
validate the values or serialize them before opening a store.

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
