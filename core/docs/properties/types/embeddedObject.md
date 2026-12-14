# Embedded Object Property
Use `embedObject` to serialize a nested Kotlin object using its object model.
The model supplies getters for writing the fields and a constructor for
reading them back. Both are defined in Kotlin code.

For a nested record in a datastore model, use [embedded values](embeddedValues.md).
They let you query individual fields using the stored schema.

- Kotlin Definition: `EmbeddedObjectDefinition`
- Kotlin Value: an instance of the nested Kotlin class

## Usage options
- Value
- Map value

## Validation Options
- `required` - default true
- `final` - default false

## Other options
- `default` - the default value to be used if value was not set.
- `dataModel` - Refers to DataModel to be embedded

## Examples

**A contact with an optional address**

The `getter` reads the address from a `Contact`. The nested `Address` model
handles its own fields.

```kotlin
import maryk.core.models.ObjectDataModel
import maryk.core.properties.definitions.embedObject
import maryk.core.properties.definitions.string
import maryk.core.values.ObjectValues

data class Address(val city: String) {
    companion object : ObjectDataModel<Address, Companion>(Address::class) {
        val city by string(index = 1u, getter = Address::city)

        override fun invoke(values: ObjectValues<Address, Companion>) =
            Address(city = values(city.index))
    }
}

data class Contact(val address: Address?) {
    companion object : ObjectDataModel<Contact, Companion>(Contact::class) {
        val address by embedObject(
            index = 1u,
            getter = Contact::address,
            required = false,
            dataModel = { Address }
        )

        override fun invoke(values: ObjectValues<Contact, Companion>) =
            Contact(address = values(address.index))
    }
}
```

**Standalone definition using the same address model**

```kotlin
import maryk.core.properties.definitions.EmbeddedObjectDefinition

val def = EmbeddedObjectDefinition(
    required = false,
    dataModel = { Address }
)
```

## Transport Byte representation
Uses the [embedded-message encoding](../../serialization/protobuf.md#embedded-messages).
The nested model determines the property indexes and wire types within the payload.
