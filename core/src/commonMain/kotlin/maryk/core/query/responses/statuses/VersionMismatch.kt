package maryk.core.query.responses.statuses

import maryk.core.models.QueryModel
import maryk.core.models.getters.number
import maryk.core.properties.types.numeric.UInt64
import maryk.core.values.ObjectValues

/** A change or delete guard failed against an existing record. Neither version is a retry instruction. */
data class VersionMismatch(val expectedVersion: ULong, val actualVersion: ULong) {
    internal companion object : QueryModel<VersionMismatch, Companion>() {
        val expectedVersion by number(1u, UInt64, VersionMismatch::expectedVersion)
        val actualVersion by number(2u, UInt64, VersionMismatch::actualVersion)

        override fun invoke(values: ObjectValues<VersionMismatch, Companion>) =
            values.construct(expectedVersion, actualVersion, ::VersionMismatch)
    }
}
