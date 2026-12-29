package maryk.core.records

import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.properties.definitions.index.UUIDv4Key
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.types.Version
import maryk.core.values.Values

/** A storage root with the same numbered definitions as its record. No extra embedded field.
 * The record describes the payload. Key, index and version policy belong to this particular root. */
class RecordRoot<M : Any>(
    val record: FieldLayout<M>,
    keyDefinition: () -> IsIndexable = { UUIDv4Key },
    version: Version = Version(1),
    indexes: (() -> List<IsIndexable>)? = null,
    name: String = record.Meta.name,
    minimumKeyScanByteRange: UInt? = null,
) : RootDataModel<RecordRoot<M>>(
    keyDefinition, version, indexes, record.Meta.reservedIndices, record.Meta.reservedNames,
    name, minimumKeyScanByteRange,
) {
    init {
        for (field in record) addSingle(field)
    }

    /** Preserve absent fields, explicit values and request context, also for partial reads. */
    fun recordValues(row: Values<RecordRoot<M>>): RecordValues<M> {
        require(row.dataModel === this) { "Foreign root for ${Meta.name}" }
        return Values(record, row.values, row.context)
    }

    fun rootValues(payload: RecordValues<M>): Values<RecordRoot<M>> {
        require(payload.dataModel === record) { "Foreign payload for ${Meta.name}" }
        return Values(this, payload.values, payload.context)
    }

    override fun validate(
        values: Values<RecordRoot<M>>,
        refGetter: () -> IsPropertyReference<Values<RecordRoot<M>>, IsPropertyDefinition<Values<RecordRoot<M>>>, *>?,
        failOnUnknownProperties: Boolean,
        failOnMissingRequiredValues: Boolean,
    ) {
        require(values.dataModel === this) { "Foreign root for ${Meta.name}" }
        super.validate(values, refGetter, failOnUnknownProperties, failOnMissingRequiredValues)
        record.validateExtras(values, refGetter)
    }
}
