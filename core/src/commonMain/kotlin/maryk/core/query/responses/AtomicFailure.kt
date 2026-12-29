package maryk.core.query.responses

import maryk.core.models.TypedObjectDataModel
import maryk.core.models.getters.enum
import maryk.core.models.getters.number
import maryk.core.models.getters.string
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.enum.IndexedEnumComparable
import maryk.core.properties.enum.IndexedEnumDefinition
import maryk.core.properties.enum.IsCoreEnum
import maryk.core.properties.types.numeric.UInt64
import maryk.core.values.ObjectValues

enum class AtomicFailureCode(override val index: UInt, override val alternativeNames: Set<String>? = null) :
    IndexedEnumComparable<AtomicFailureCode>, IsCoreEnum {
    LimitExceeded(1u), ChangeSetMismatch(2u), Conflict(3u), Expired(4u), ValidationFailed(5u), InvalidState(6u);
    companion object : IndexedEnumDefinition<AtomicFailureCode>(AtomicFailureCode::class, { entries })
}

/** Stable limit names identify budgets; byte/work counts are backend accounting, not heap usage. */
data class AtomicFailure(
    val code: AtomicFailureCode,
    val limit: String? = null,
    val maximum: ULong? = null,
    val actual: ULong? = null,
) {
    companion object : TypedObjectDataModel<AtomicFailure, Companion, IsPropertyContext, IsPropertyContext>() {
        val code by enum(1u, AtomicFailure::code, enum = AtomicFailureCode)
        val limit by string(2u, AtomicFailure::limit)
        val maximum by number(3u, UInt64, AtomicFailure::maximum)
        val actual by number(4u, UInt64, AtomicFailure::actual)
        override fun invoke(values: ObjectValues<AtomicFailure, Companion>) =
            values.construct(code, limit, maximum, actual, ::AtomicFailure)
    }
}
