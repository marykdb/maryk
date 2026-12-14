package maryk.datastore.shared

import kotlinx.coroutines.flow.Flow
import maryk.core.models.IsRootDataModel
import maryk.core.query.requests.IsFlowRequest
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.responses.IsDataResponse
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.ProcessResponse

/** A proxy can report the upstream policy independently of its own merge support. */
interface HardDeleteHistoryProvider {
    val retainsHardDeletedHistory: Boolean?
}

/** Whether historical values survive hard deletion. Null means the backend did not report a policy. */
val IsDataStore.retainsHardDeletedHistory: Boolean?
    get() = when {
        !keepAllVersions -> false
        this is HardDeleteHistoryProvider -> this.retainsHardDeletedHistory
        retainedDeletedHistorySource is HardDeleteHistoryProvider ->
            (retainedDeletedHistorySource as HardDeleteHistoryProvider).retainsHardDeletedHistory
        retainedDeletedHistorySource != null -> true
        this is AbstractDataStore -> false
        else -> null
    }

/** Processes actions on data stores. */
interface IsDataStore {
    val dataModelsById: Map<UInt, IsRootDataModel>
    val dataModelIdsByString: Map<String, UInt>
    val keepAllVersions: Boolean
    val keepUpdateHistoryIndex: Boolean

    val supportsFuzzyQualifierFiltering: Boolean
    val supportsSubReferenceFiltering: Boolean

    /** Store delegates forward the authoritative check along with ordinary queries. */
    val supportsRestoreTargetEmptiness: Boolean get() = false

    suspend fun verifyEmptyRestoreTarget(model: IsRootDataModel) = requireEmptyRestoreTarget(model)

    /** Resolves the merge verifier through store delegates, including remote proxies. */
    val restoreTargetAbsenceVerifier: RestoreTargetAbsenceVerifier? get() = this as? RestoreTargetAbsenceVerifier

    /** Resolves retained deletion history through store delegates, including remote proxies. */
    val retainedDeletedHistorySource: RetainedDeletedHistorySource? get() = this as? RetainedDeletedHistorySource

    /** Execute a single store [request] and retrieve response */
    suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(
        request: RQ
    ): RP

    /** Execute a single store [request] and retrieve a flow of responses */
    suspend fun <DM : IsRootDataModel, RQ: IsFlowRequest<DM, RP>, RP: IsDataResponse<DM>> executeFlow(
        request: RQ
    ): Flow<IsUpdateResponse<DM>>

    /**
     * Processes an update response to sync its results in this data store.
     *
     * Callers must submit replication input in source-version order and await each call before
     * submitting the next update for the same target store. Implementations serialize arrival
     * order, but do not reorder, buffer, or provide a general unordered-delivery guarantee.
     */
    suspend fun <DM : IsRootDataModel> processUpdate(
        updateResponse: UpdateResponse<DM>
    ): ProcessResponse<DM>

    /** Close the data store */
    suspend fun close()

    /** Close all open listeners */
    suspend fun closeAllListeners()
}
