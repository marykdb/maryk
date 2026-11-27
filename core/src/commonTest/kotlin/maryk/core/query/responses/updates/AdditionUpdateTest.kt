package maryk.core.query.responses.updates

import maryk.checkJsonConversion
import maryk.checkProtoBufConversion
import maryk.checkYamlConversion
import maryk.core.models.IsRootDataModel
import maryk.core.models.SimpleQueryModel
import maryk.core.models.key
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.protobuf.WriteCache
import maryk.core.query.RequestContext
import maryk.core.values.SimpleObjectValues
import maryk.test.ByteCollector
import kotlin.test.assertEquals
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.expect

internal class AdditionUpdateTest {
    private val values = SimpleMarykModel.create {
        value with "nice value"
    }

    private val key = SimpleMarykModel.key("0ruQCs38S2QaByYof-IJgA")

    private val additionUpdate = AdditionUpdate(
        key = key,
        version = 1uL,
        firstVersion = 0uL,
        insertionIndex = 5,
        values = values,
        isDeleted = false
    )

    private val context = RequestContext(
        mapOf(
            SimpleMarykModel.Meta.name to DataModelReference(SimpleMarykModel)
        ),
        dataModel = SimpleMarykModel
    )

    @Test
    fun legacyAndCurrentAdditionReadersCanExchangeProtoBuf() {
        assertEquals(additionUpdate, transcode(additionUpdate, LegacyAdditionUpdate, AdditionUpdate))
        val current = additionUpdate.copy(version = 8uL, recordVersion = 3uL)
        assertEquals(additionUpdate.copy(version = 8uL), transcode(current, AdditionUpdate, LegacyAdditionUpdate))
    }

    private fun transcode(
        value: AdditionUpdate<*>,
        writer: SimpleQueryModel<AdditionUpdate<*>>,
        reader: SimpleQueryModel<AdditionUpdate<*>>,
    ): AdditionUpdate<*> {
        val bytes = ByteCollector()
        val cache = WriteCache()
        val writeContext = writer.Serializer.transformContext(context)
        val length = writer.Serializer.calculateObjectProtoBufLength(value, cache, writeContext)
        bytes.reserve(length)
        writer.Serializer.writeObjectProtoBuf(value, cache, bytes::write, writeContext)
        return reader.Serializer.readProtoBuf(length, bytes::read, reader.Serializer.transformContext(context)).toDataObject()
    }

    @Test
    fun checkpointAdditionRetainsRecordVersionOnCopyAndTransport() {
        val snapshot = additionUpdate.copy(version = 8uL, recordVersion = 3uL)
        expect(3uL) { snapshot.copy(insertionIndex = 0).recordVersion }
        checkJsonConversion(snapshot, AdditionUpdate, { context })
        checkProtoBufConversion(snapshot, AdditionUpdate, { context })
        checkYamlConversion(snapshot, AdditionUpdate, { context })
    }

    @Test
    fun convertToProtoBufAndBack() {
        checkProtoBufConversion(this.additionUpdate, AdditionUpdate, { this.context })
    }

    @Test
    fun convertToJSONAndBack() {
        checkJsonConversion(this.additionUpdate, AdditionUpdate, { this.context })
    }

    @Test
    fun convertToYAMLAndBack() {
        expect(
            """
            key: 0ruQCs38S2QaByYof-IJgA
            version: 1
            firstVersion: 0
            insertionIndex: 5
            isDeleted: false
            values:
              value: nice value

            """.trimIndent()
        ) {
            checkYamlConversion(this.additionUpdate, AdditionUpdate, { this.context })
        }
    }
}

// The previous field set, including the original wire tags and contextual definitions.
private object LegacyAdditionUpdate : SimpleQueryModel<AdditionUpdate<*>>() {
    init {
        listOf(AdditionUpdate.key, AdditionUpdate.version, AdditionUpdate.firstVersion,
            AdditionUpdate.insertionIndex, AdditionUpdate.isDeleted, AdditionUpdate.values).forEach(::addSingle)
    }

    override fun invoke(values: SimpleObjectValues<AdditionUpdate<*>>) = AdditionUpdate<IsRootDataModel>(
        key = values(1u), version = values(2u), firstVersion = values(3u),
        insertionIndex = values(4u), isDeleted = values(5u), values = values(6u),
    )
}
