package maryk.unified

import kotlinx.serialization.Serializable
import kotlin.test.*
import maryk.boolean
import maryk.core.models.DtoModel
import maryk.core.models.RootObjectDataModel
import maryk.core.models.DataModel
import maryk.core.models.MappedModel
import maryk.core.models.bindDto
import maryk.core.models.ObjectDataModel
import maryk.core.properties.types.numeric.UInt32
import maryk.mappedLayout
import maryk.number
import maryk.refs.Ref
import maryk.refs.ref
import maryk.serializedConstructor
import maryk.string

class SharedGetterTest {
    @Serializable data class Message(val text: String, val count: UInt?, val seen: Boolean)
    object Objects : ObjectDataModel<Message, Objects>(Message::class, serializedConstructor()) {
        val text by string(1u, Message::text, maxSize = 10)
        val count by number(2u, UInt32, Message::count)
        val seen by boolean(3u, Message::seen)
    }
    object Native : DataModel<Native>(), MappedModel<Native, Message> {
        override val bindings = bindDto(serializedConstructor<Message>())
        val text by string(1u, Message::text, maxSize = 10)
        val count by number(2u, UInt32, Message::count)
        val seen by boolean(3u, Message::seen)
    }
    object Root : RootObjectDataModel<Message, Root>(serializedConstructor()) {
        val text by string(1u, Message::text, maxSize = 10)
        val count by number(2u, UInt32, Message::count)
        val seen by boolean(3u, Message::seen)
    }
    object Layout : ObjectDataModel<Message, Layout>(mappedLayout()) {
        val text by string(1u, Message::text, maxSize = 10)
        val count by number(2u, UInt32, Message::count)
        val seen by boolean(3u, Message::seen)
    }

    private fun <R : Any> verify(model: DtoModel<Message, R>, field: Ref<Message, UInt?>) {
        for (dto in listOf(Message("a", null, false), Message("b", 7u, true))) {
            assertEquals(dto, model.decode(model.encode(dto)))
            assertEquals(dto.count, field.read(dto))
            assertEquals(field.path, model.ref(Message::count).path)
        }
        assertFails { model.encode(Message("way too long", 4u, true)) }
    }

    @Test fun identicalImportsAndFieldTypes() {
        verify(Objects, Objects.count)
        verify(Native, Native.count)
        verify(Root, Root.count)
        verify(Layout, Layout.count)
    }
}
