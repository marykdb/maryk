package maryk.datastore.shared

import maryk.core.models.IsRootDataModel
import maryk.core.query.responses.statuses.ValidationFail
import maryk.core.query.responses.statuses.VersionMismatch

/** Existing clients recognize the object-level value by its 0.15 prefix. Use versionMismatch in new code. */
fun <D : IsRootDataModel> changeVersionFailure(expected: ULong, actual: ULong): ValidationFail<D> {
    val comparison = if (expected < actual) "<" else ">"
    return ValidationFail(
        VersionMismatch(expected, actual),
        "Version of object was different than given: $expected $comparison $actual",
    )
}
