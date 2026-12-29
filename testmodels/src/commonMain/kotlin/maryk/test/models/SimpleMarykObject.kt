package maryk.test.models

import maryk.core.models.ObjectDataModel
import maryk.core.models.mappedConstructor
import maryk.core.models.getters.string

data class SimpleMarykObject(
    val value: String = "haha"
) {
    companion object : ObjectDataModel<SimpleMarykObject, Companion>(
        SimpleMarykObject::class,
        mappedConstructor { SimpleMarykObject(value = it[SimpleMarykObject::value]) }
    ) {
        val value by string(
            index = 1u,
            getter = SimpleMarykObject::value,
            default = "haha",
            regEx = "ha.*"
        )
    }
}
