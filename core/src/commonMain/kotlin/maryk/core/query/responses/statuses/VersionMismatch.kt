package maryk.core.query.responses.statuses

import maryk.core.models.QueryModel
import maryk.core.properties.definitions.number
import maryk.core.properties.types.numeric.UInt64
import maryk.core.values.ObjectValues

/** A change or delete guard failed against an existing record. Neither version is a retry instruction. */
data class VersionMismatch(val expectedVersion: ULong, val actualVersion: ULong) {
    internal companion object : QueryModel<VersionMismatch, Companion>() {
        val expectedVersion by number(1u, VersionMismatch::expectedVersion, type = UInt64)
        val actualVersion by number(2u, VersionMismatch::actualVersion, type = UInt64)

        override fun invoke(values: ObjectValues<VersionMismatch, Companion>) =
            VersionMismatch(values(expectedVersion.index), values(actualVersion.index))
    }
}
