package maryk.core.query.requests

import maryk.core.models.IsRootDataModel
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.IsChange
import maryk.core.query.changes.change

/** Build a guarded change using only the supplied operations, even for a projected row. */
fun <DM : IsRootDataModel> ValuesWithMetaData<DM>.changeIfCurrent(vararg changes: IsChange): ChangeRequest<DM> =
    values.dataModel.change(key.change(*changes, lastVersion = lastVersion))

/** Build a single-record delete guarded by the revision read. Soft deletion is the default. */
fun <DM : IsRootDataModel> ValuesWithMetaData<DM>.deleteIfCurrent(hardDelete: Boolean = false): DeleteRequest<DM> =
    values.dataModel.delete(key, hardDelete = hardDelete, lastVersion = lastVersion)
