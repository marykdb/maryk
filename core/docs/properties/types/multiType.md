# Multi Type Property
A multi-type property stores one named case and its value. For example, a
contact method can hold either an email address with a verification flag
or a phone number with a country code. Each case defines its own fields.
Use an [enum](enum.md) when the case name alone is enough.

The type reference selects the case ID. You can include this ID in a
secondary index or, for a required field with an immutable case, in the
record key. See [property types](../README.md#property-type-characteristics)
for the values each case can hold.

- Kotlin Definition: `MultiTypeDefinition`
- Kotlin Value: `TypedValue`
- Maryk Yaml Definition: `MultiType`

## Usage options
- Value
- Map value
- Case inside another multi type

## Validation Options
- `required` - default true
- `final` - default false

## Other options
- `default` - the default value to be used if value was not set.
- `typeIsFinal` - defaults to true. Once set, the case stays the same. Its value can still change if the field is editable. A final field requires a final case.
- `typeEnum` - `MultiTypeEnumDefinition` which maps ids to definitions

## Examples

**A reusable enum with a string, a number and an embedded record**
```kotlin
object EmbeddedModel : DataModel<EmbeddedModel>() {
    val value by string(index = 1u)
}

sealed class MultiType<T: Any>(
    index: UInt,
    override val definition: IsUsableInMultiType<T, IsPropertyContext>?
) : IndexedEnumImpl<MultiType<*>>(index), MultiTypeEnum<T> {
    object S1: MultiType<String>(1u, StringDefinition())
    object S2: MultiType<Short>(2u, NumberDefinition(type = SInt16))
    object S3: MultiType<Values<EmbeddedModel>>(3u, EmbeddedValuesDefinition(dataModel = { EmbeddedModel }))

    class UnknownMultiType(index: UInt, override val name: String): MultiType<Any>(index, null)

    companion object : MultiTypeEnumDefinition<MultiType<out Any>>(
        MultiType::class,
        values = { listOf(S1, S2, S3) },
        unknownCreator = ::UnknownMultiType
    )
}
```

**Example of a multi type property definition for use within a Model**
```kotlin
val category by multiType(
    index = 1u,
    required = false,
    final = true,
    typeEnum = MultiType,
    default = MultiType.S1("default")
)
```

**Example of a separate MultiType property definition**
```kotlin
val def = MultiTypeDefinition(
    required = false,
    final = true,
    typeEnum = MultiType,
    default = MultiType.S1("a value")
)
```

## Setting Values (invoke DSL)
Call the case with its value to create a `TypedValue`. Use the
`maryk.core.properties.types.invoke` import for a scalar and
`maryk.core.properties.enum.invoke` for the embedded builder.
Both examples use the `MultiType` enum above.

```kotlin
object Entry : RootDataModel<Entry>() {
    val content by multiType(index = 1u, typeEnum = MultiType)
}

val textEntry = Entry.create {
    content with MultiType.S1("value")
}

val embeddedEntry = Entry.create {
    content with MultiType.S3 {
        value with "v1"
    }
}
```

## Design recipes

**Contact methods on a user**
```kotlin
object EmailContact : DataModel<EmailContact>() {
    val address by string(index = 1u)
    val verified by boolean(index = 2u)
}

object PhoneContact : DataModel<PhoneContact>() {
    val number by string(index = 1u)
    val country by string(index = 2u)
}

// Define a MultiType enum for contact variants
sealed class ContactMT<T: Any>(index: UInt, override val definition: IsUsableInMultiType<T, IsPropertyContext>?) : IndexedEnumImpl<ContactMT<*>>(index), MultiTypeEnum<T> {
    object Email: ContactMT<Values<EmailContact>>(1u, EmbeddedValuesDefinition(dataModel = { EmailContact }))
    object Phone: ContactMT<Values<PhoneContact>>(2u, EmbeddedValuesDefinition(dataModel = { PhoneContact }))

    companion object : MultiTypeEnumDefinition<ContactMT<out Any>>(ContactMT::class, values = { listOf(Email, Phone) })
}

object User : RootDataModel<User>() {
    val name by string(index = 1u)
    val contact by multiType(index = 2u, typeEnum = ContactMT)
}
```

Select the name and the two fields of the email variant.
```kotlin
import maryk.core.query.dsl.*

val emailFields = User.select {
    +name
    contact[ContactMT.Email] { +address; +verified }
}
```

**Attachments with different fields**
```kotlin
object ImageAttachment : DataModel<ImageAttachment>() {
    val url by string(index = 1u)
    val width by number(index = 2u, type = SInt32)
}

object FileAttachment : DataModel<FileAttachment>() {
    val name by string(index = 1u)
    val bytes by flexBytes(index = 2u)
}

// MultiType enum for attachments
sealed class AttachmentMT<T: Any>(index: UInt, override val definition: IsUsableInMultiType<T, IsPropertyContext>?) : IndexedEnumImpl<AttachmentMT<*>>(index), MultiTypeEnum<T> {
    object Image: AttachmentMT<Values<ImageAttachment>>(1u, EmbeddedValuesDefinition(dataModel = { ImageAttachment }))
    object File: AttachmentMT<Values<FileAttachment>>(2u, EmbeddedValuesDefinition(dataModel = { FileAttachment }))

    companion object : MultiTypeEnumDefinition<AttachmentMT<out Any>>(AttachmentMT::class, values = { listOf(Image, File) })
}

object Message : RootDataModel<Message>() {
    val text by string(index = 1u)
    val attachments by map(
        index = 2u,
        keyDefinition = NumberDefinition(type = UInt32),
        valueDefinition = MultiTypeDefinition(typeEnum = AttachmentMT),
    )
}

// Each map key identifies one attachment.
val messageFields = Message.select { +text; +attachments }
```

Use a keyed map for structured or multi-type collection entries; public list/set
elements must have a collection-compatible scalar or fixed-value definition.

The order of key components determines which records are adjacent. Here the
key starts with the user, then sorts by descending timestamp. The case ID
distinguishes entries at the same time for that user. A second entry with all
three components identical would have the same key.
```kotlin
object Activity : RootDataModel<Activity>(
    keyDefinition = { Multiple(Activity.user.ref(), Reversed(Activity.timestamp.ref()), Activity.ref { item.type }) }
) {
    val user by reference(index = 1u, dataModel = { User }, final = true)
    val timestamp by dateTime(index = 2u, final = true)
    val item by multiType(index = 3u, typeEnum = ContactMT)
}
```

## Storage Byte representation
Depends on the specific implementation. The type id is stored as UInt16 and the value in its
native form.

## Transport Byte representation
The multitype is encoded as an embedded object within a length delimited tag/value. It then 
contains 1 tag/value pair in which the tag is the type index and the value contains the actual value. 

Repeated occurrences of the same case can accumulate collection entries.
Changing the case starts a new payload; entries from the preceding case do not
carry over. Contextual definitions preserve the same continuation rules.

In JSON, a typed value is an array containing exactly its type name and payload,
for example `["S1", "a value"]`. Extra elements are rejected.

## String representation
The string form is the JSON representation of the complete typed value, for
example `["S1", "a value"]`. A type reference identifies only the case.
