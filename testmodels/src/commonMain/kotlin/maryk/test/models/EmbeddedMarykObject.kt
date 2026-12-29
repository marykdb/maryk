package maryk.test.models

import maryk.core.models.ObjectDataModel
import maryk.core.models.mappedConstructor
import maryk.core.models.getters.embed
import maryk.core.models.getters.string

data class EmbeddedMarykObject(
    val value: String,
    val model: EmbeddedMarykObject? = null,
    val marykModel: TestMarykObject? = null
) {
    companion object : ObjectDataModel<EmbeddedMarykObject, Companion>(
        EmbeddedMarykObject::class,
        mappedConstructor { values ->
            EmbeddedMarykObject(
                value = values[EmbeddedMarykObject::value],
                model = values[EmbeddedMarykObject::model],
                marykModel = values[EmbeddedMarykObject::marykModel]
            )
        }
    ) {
        val value by string(
            index = 1u,
            getter = EmbeddedMarykObject::value
        )
        val model by embed(
            index = 2u,
            getter = EmbeddedMarykObject::model,
            dataModel = { EmbeddedMarykObject }
        )
        val marykModel by embed(
            index = 3u,
            getter = EmbeddedMarykObject::marykModel,
            dataModel = { TestMarykObject }
        )

        override fun equals(other: Any?) =
            other is ObjectDataModel<*, *> &&
                Meta.name == other.Meta.name &&
                size == other.size
    }
}
