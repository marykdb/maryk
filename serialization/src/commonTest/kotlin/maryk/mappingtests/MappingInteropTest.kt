package maryk.mappingtests

import maryk.core.models.ObjectDataModel
import maryk.mappedLayout
import maryk.mapping
import maryk.string as dtoString
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import maryk.MappedRoot
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.boolean
import maryk.core.properties.definitions.string
import maryk.core.query.dsl.eq
import maryk.core.query.dsl.path
import maryk.core.query.dsl.project
import maryk.core.query.dsl.FieldValue as ClassicField
import maryk.core.query.dsl.scan
import maryk.core.query.dsl.get
import maryk.core.query.dsl.select
import maryk.core.query.dsl.unaryPlus
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.get
import maryk.core.query.responses.statuses.AddSuccess
import maryk.datastore.memory.InMemoryDataStore
import maryk.datastore.shared.execute
import maryk.datastore.shared.get as getFields
import kotlin.test.assertFailsWith
import maryk.datastore.shared.scan as scanFields
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

object Person : RootDataModel<Person>() {
    val name by string(1u, minSize = 1u)
    val active by boolean(3u, default = true)
    val note by string(4u, required = false)
}

@Serializable
data class Message(val body: String) {
    object Storage : ObjectDataModel<Message, Storage>(mappedLayout("Message")) {
        val body by dtoString(index = 2u, getter = Message::body)
    }
}

class MappingInteropTest {
    @Test
    fun classicQueriesShareAStoreWithAMappedRoot() = runTest {
        val messages = MappedRoot(Message.Storage.mapping())
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to Person, 2u to messages.model))
        try {
            val original = Person.create { name with "First" }
            val key = Person.key(original)
            assertIs<AddSuccess<*>>(store.execute(Person.add(key to original)).statuses.single())
            val stored = store.execute(Person.get(key)).values.single().values
            assertEquals("First", stored[Person.name])

            val payload = Person.create { name with "Second" }
            val nextKey = Person.key(payload)
            assertIs<AddSuccess<*>>(store.execute(Person.add(nextKey to payload)).statuses.single())
            val native = store.execute(Person.get(nextKey)).values.single().values
            assertEquals("Second", native.get { name })
            assertEquals(true, native.get { active })
            assertNull(native.get { note })
            val projection = Person.select {
                +name
                +note
            }
            val request = Person.get(nextKey, select = projection, where = Person.active eq true)
            val projected = store.execute(request).values.single().values
            assertEquals("Second", projected[Person.name])
            assertNull(projected[Person.note])
            assertNull(projected[Person.active])
            val personName = Person.path { name }
            val pair = project(personName, Person.path { note }, ::Pair)
            val summary = Person.get(nextKey, select = pair)
            val summaries: List<Pair<String?, String?>> = summary.project(store.execute(summary), pair)
            val direct = store.getFields(nextKey, select = pair)
            assertEquals(summaries, direct.values)
            val bound = store.execute(summary.project(pair))
            assertEquals(direct.values, bound.values)
            assertEquals(nextKey, bound.rows.single().key)
            assertEquals(direct.rows.single().value, bound.rows.single().value)
            assertEquals(bound.response.nextCursor, bound.nextCursor)
            assertEquals(bound.response.aggregations, bound.aggregations)
            assertEquals(bound.response.dataFetchType, bound.dataFetchType)
            assertFailsWith<IllegalStateException> { summary.project(Person.path { active }) }
            assertEquals(nextKey, direct.response.values.single().key)
            assertNull(direct.response.values.single().values[Person.active])
            val titles: List<String?> = store.scanFields(select = personName, where = personName eq "Second", allowTableScan = true).values
            assertEquals(listOf<String?>("Second"), titles)
            assertEquals(listOf<Pair<String?, String?>>("Second" to null), summaries)
            val enabled = Person.path { active }
            val view = request.project(projected)
            assertEquals(ClassicField.Present(null), view.read(Person.path { note }))
            assertEquals(ClassicField.NotSelected, view.read(enabled))
            assertEquals("Second", view[personName])
            val byKey = Person.get(nextKey, select = personName, where = enabled eq true)
            val named = store.execute(byKey).values.single().values
            assertEquals("Second", named[personName])
            assertNull(named[enabled])
            val byName = Person.scan(select = personName, where = personName eq "Second", allowTableScan = true)
            assertEquals("Second", store.execute(byName).values.single().values[personName])
            val message = Message("Hello")
            val row = messages.encode(message)
            val messageKey = messages.model.key(row)
            assertIs<AddSuccess<*>>(store.execute(messages.model.add(messageKey to row)).statuses.single())
            val retrieved = store.execute(messages.model.get(messageKey)).values.single().values
            assertEquals(message, messages.decode(retrieved))
        } finally {
            store.close()
        }
    }
}
