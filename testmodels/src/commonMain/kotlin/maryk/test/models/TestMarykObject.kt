package maryk.test.models

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import maryk.core.models.ObjectDataModel
import maryk.core.models.mappedConstructor
import maryk.core.models.getters.dateTime
import maryk.core.models.getters.embed
import maryk.core.models.getters.enum
import maryk.core.models.getters.list
import maryk.core.models.getters.map
import maryk.core.models.getters.number
import maryk.core.models.getters.reference
import maryk.core.models.getters.set
import maryk.core.models.getters.string
import maryk.core.models.getters.valueObject
import maryk.core.properties.definitions.DateDefinition
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.TimeDefinition
import maryk.core.properties.definitions.boolean
import maryk.core.properties.definitions.multiType
import maryk.core.properties.types.Key
import maryk.core.properties.types.TypedValue
import maryk.core.properties.types.numeric.Float64
import maryk.core.properties.types.numeric.SInt32
import maryk.core.properties.types.numeric.UInt32

data class TestMarykObject(
    val string: String = "haha",
    val int: Int,
    val uint: UInt,
    val double: Double,
    val dateTime: LocalDateTime,
    val bool: Boolean? = null,
    val enum: Option = Option.V1,
    val list: List<Int>? = null,
    val set: Set<LocalDate>? = null,
    val map: Map<LocalTime, String>? = null,
    val valueObject: TestValueObject? = null,
    val embeddedObject: EmbeddedMarykObject? = null,
    val multi: TypedValue<SimpleMarykTypeEnumWithObject<*>, *>? = null,
    val reference: Key<TestMarykModel>? = null,
    val listOfString: List<String>? = null
) {
    companion object : ObjectDataModel<TestMarykObject, Companion>(
        TestMarykObject::class,
        mappedConstructor { values ->
            TestMarykObject(
                string = values[TestMarykObject::string],
                int = values[TestMarykObject::int],
                uint = values[TestMarykObject::uint],
                double = values[TestMarykObject::double],
                dateTime = values[TestMarykObject::dateTime],
                bool = values[TestMarykObject::bool],
                enum = values[TestMarykObject::enum],
                list = values[TestMarykObject::list],
                set = values[TestMarykObject::set],
                map = values[TestMarykObject::map],
                valueObject = values[TestMarykObject::valueObject],
                embeddedObject = values[TestMarykObject::embeddedObject],
                multi = values[TestMarykObject::multi],
                reference = values[TestMarykObject::reference],
                listOfString = values[TestMarykObject::listOfString]
            )
        }
    ) {
        val string by string(
            index = 1u,
            getter = TestMarykObject::string,
            default = "haha",
            regEx = "ha.*"
        )

        val int by number(
            index = 2u,
            getter = TestMarykObject::int,
            type = SInt32,
            maxValue = 6
        )

        val uint by number(
            index = 3u,
            getter = TestMarykObject::uint,
            type = UInt32,
            final = true
        )

        val double by number(
            index = 4u,
            getter = TestMarykObject::double,
            type = Float64
        )

        val dateTime by dateTime(
            index = 5u,
            getter = TestMarykObject::dateTime
        )

        // This historical schema requires the field even though the DTO allows null.
        val bool by boolean(
            index = 6u,
            getter = TestMarykObject::bool,
            final = true
        )

        val enum by enum(
            index = 7u,
            getter = TestMarykObject::enum,
            enum = Option,
            default = Option.V1,
            final = true
        )

        val list by list(
            index = 8u,
            getter = TestMarykObject::list,
            valueDefinition = NumberDefinition(
                type = SInt32
            )
        )

        val set by set(
            index = 9u,
            getter = TestMarykObject::set,
            valueDefinition = DateDefinition()
        )

        val map by map(
            index = 10u,
            getter = TestMarykObject::map,
            keyDefinition = TimeDefinition(),
            valueDefinition = StringDefinition()
        )

        val valueObject by valueObject(
            index = 11u,
            getter = TestMarykObject::valueObject,
            dataModel = TestValueObject
        )

        val embeddedObject by embed(
            index = 12u,
            getter = TestMarykObject::embeddedObject,
            dataModel = { EmbeddedMarykObject }
        )

        val multi by multiType(
            index = 13u,
            required = false,
            typeEnum = SimpleMarykTypeEnumWithObject,
            getter = TestMarykObject::multi
        )

        val reference by reference(
            index = 14u,
            getter = TestMarykObject::reference,
            dataModel = { TestMarykModel }
        )

        val listOfString by list(
            index = 15u,
            getter = TestMarykObject::listOfString,
            valueDefinition = StringDefinition()
        )
    }
}
