package maryk.core.query

import maryk.core.exceptions.RequestException
import maryk.core.exceptions.RequestAdmissionException
import maryk.core.inject.Inject
import maryk.core.inject.InjectWithReference
import maryk.core.models.IsDataModel
import maryk.core.models.IsObjectDataModel
import maryk.core.models.IsRootDataModel
import maryk.core.properties.definitions.IsSerializablePropertyDefinition
import maryk.core.properties.definitions.contextual.IsDataModelReference
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.IsPropertyReference
import maryk.core.query.changes.IncMapChange
import maryk.core.query.requests.IsTransportableRequest
import maryk.core.query.responses.IsResponse
import maryk.core.values.AbstractValues

sealed class ModelTypeToCollect<DM : IsDataModel>(val model: DM) {
    class Request<RP : IsResponse>(val request: IsTransportableRequest<RP>) :
        ModelTypeToCollect<IsObjectDataModel<in RP>>(request.responseModel)

    class Model<DM : IsDataModel>(value: DM) : ModelTypeToCollect<DM>(value)
}

/**
 * Saves the context while writing and parsing Requests and Responses
 * Context does not need to be cached since it is present in all phases.
 */
class RequestContext(
    val definitionsContext: ContainsDefinitionsContext,
    override var dataModel: IsDataModel? = null,
    var reference: IsPropertyReference<*, IsSerializablePropertyDefinition<*, *>, *>? = null
) : ContainsDataModelContext<IsDataModel>, ContainsDefinitionsContext by definitionsContext {
    /** Reject unknown protobuf fields and conflicting scalar assignments in lossless decoding paths. */
    var rejectUnknownProtoBufFields: Boolean = false

    /** Optional admission budget shared by all nested ProtoBuf objects in a remote request. */
    var remainingProtoBufFields: Int? = null

    /** Check a serialized pattern before constructing its Regex object. */
    var validateRegexPattern: ((String) -> Unit)? = null

    internal fun consumeProtoBufField() {
        val remaining = remainingProtoBufFields ?: return
        if (remaining <= 0) throw RequestAdmissionException("ProtoBuf field count exceeds remote request limit")
        remainingProtoBufFields = remaining - 1
    }

    /** Reject unknown and duplicate fields in JSON or YAML data imports. */
    var requireKnownJsonFields: Boolean = false

    /** Reject explicit null object fields instead of treating them as absent. */
    var rejectNullJsonFields: Boolean = false

    /** Whether update responses may encode ordered rows by reference to their addition events. */
    var allowSharedOrderedView: Boolean = true

    internal var filterNestingDepth = 0
    internal var legacyValueStorage = false
    internal var legacyNanosDateTime = false
    internal var releasedTransportForFingerprint = false
    internal var readingRetainedChangeReferences = false
    /** For test use */
    internal constructor(
        dataModels: Map<String, IsDataModelReference<*>>,
        dataModel: IsDataModel? = null,
        reference: IsPropertyReference<*, IsSerializablePropertyDefinition<*, *>, *>? = null
    ) : this(
        DefinitionsContext(dataModels.toMutableMap()),
        dataModel,
        reference
    )

    private var toCollect: MutableMap<String, ModelTypeToCollect<*>>? = null
    private var collectedResults: MutableMap<String, AbstractValues<*, *>>? = null

    internal var collectedInjects: MutableList<InjectWithReference>? = null

    private var collectedLevels: MutableList<Any>? = null
    private var collectedReferenceCreators: MutableList<(AnyPropertyReference?) -> IsPropertyReference<Any, *, *>>? = null

    private var collectedIncMapChanges: MutableList<IncMapChange>? = null

    /** Add to collect values by [model] into [collectionName] */
    fun addToCollect(collectionName: String, model: IsDataModel) {
        if (toCollect == null) {
            toCollect = mutableMapOf()
        }
        toCollect!![collectionName] = ModelTypeToCollect.Model(model)
    }

    /** Add to collect values by [model] into [collectionName] */
    fun addToCollect(collectionName: String, model: IsTransportableRequest<*>) {
        if (toCollect == null) {
            toCollect = mutableMapOf()
        }
        toCollect!![collectionName] = ModelTypeToCollect.Request(model)
    }

    /** Get model of to be collected value by [collectionName] */
    fun getToCollectModel(collectionName: String) = toCollect?.get(collectionName)

    /** Collect result [values] by [collectionName] */
    fun collectResult(collectionName: String, values: AbstractValues<*, *>) {
        val toCollect = toCollect?.get(collectionName)
            ?: throw RequestException("$collectionName was not defined as to collect in RequestContext")

        if (values.dataModel !== toCollect.model) {
            throw RequestException("Collect($collectionName): Value $values is not of right dataModel $toCollect ")
        }

        if (collectedResults == null) {
            collectedResults = mutableMapOf()
        }
        collectedResults!![collectionName] = values
    }

    /** Retrieve result values by [collectionName] */
    fun retrieveResult(collectionName: String) =
        collectedResults?.get(collectionName)

    /**
     * Collects Injects [inject] so they can be encoded in a higher Requests object
     * This because ProtoBuf does not allow encoding Injects in place
     */
    fun collectInject(
        inject: Inject<*, *>
    ) {
        var reference: IsPropertyReference<Any, *, *>? = null

        if (collectedReferenceCreators != null) {
            // Create the reference by walking all parent reference creators
            for (creator in collectedReferenceCreators!!) {
                reference = creator(reference)
            }
        }

        if (collectedInjects == null) {
            collectedInjects = mutableListOf()
        }

        collectedInjects!!.add(
            InjectWithReference(inject, reference!!)
        )
    }

    /** Collect the [propertyRefCreator] for the level defined by [levelItem] */
    fun collectInjectLevel(
        levelItem: Any,
        propertyRefCreator: (AnyPropertyReference?) -> IsPropertyReference<in Any, *, *>
    ) {
        if (!collectedLevels.isNullOrEmpty() && levelItem == collectedLevels!!.last()) {
            collectedReferenceCreators?.removeAt(collectedReferenceCreators!!.size - 1)
        } else {
            if (collectedLevels == null) {
                collectedLevels = mutableListOf()
            }
            collectedLevels!!.add(levelItem)
        }

        if (collectedReferenceCreators == null) {
            collectedReferenceCreators = mutableListOf()
        }

        collectedReferenceCreators!!.add(propertyRefCreator)
    }

    /** Removes the last injection [levelItem] and its reference creator */
    fun closeInjectLevel(
        levelItem: Any
    ) {
        if (!collectedLevels.isNullOrEmpty() && levelItem == collectedLevels!!.last()) {
            collectedLevels!!.removeAt(collectedLevels!!.size - 1)
            if (!collectedReferenceCreators.isNullOrEmpty()) {
                collectedReferenceCreators!!.removeAt(collectedReferenceCreators!!.size - 1)
            }
        }
    }

    /** Collect [incMapChange] so IncMapAdditions can be resolved */
    fun collectIncMapChange(incMapChange: IncMapChange) {
        if(collectedIncMapChanges == null) {
            collectedIncMapChanges = mutableListOf()
        }

        if (!collectedIncMapChanges!!.contains(incMapChange)) {
            collectedIncMapChanges!!.add(incMapChange)
        }
    }

    /** Get all collected Incrementing Map Changes */
    fun getCollectedIncMapChanges(): List<IncMapChange> =
        collectedIncMapChanges.orEmpty()
}

/** Create fresh parsing/serialization state with this root model registered by name. */
fun IsRootDataModel.createRequestContext(): RequestContext = RequestContext(
    DefinitionsContext(mutableMapOf(Meta.name to DataModelReference(this))),
    dataModel = this,
)
