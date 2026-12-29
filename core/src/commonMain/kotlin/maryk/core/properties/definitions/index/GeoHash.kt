package maryk.core.properties.definitions.index

import maryk.core.exceptions.ContextNotFoundException
import maryk.core.extensions.bytes.calculateVarByteLength
import maryk.core.extensions.bytes.writeVarBytes
import maryk.core.models.BaseDataModel
import maryk.core.models.IsRootDataModel
import maryk.core.models.TypedObjectDataModel
import maryk.core.properties.definitions.contextual.ContextualPropertyReferenceDefinition
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.wrapper.contextual
import maryk.core.properties.references.IsIndexablePropertyReference
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.GeoPoint
import maryk.core.properties.types.geoHashBits
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.DefinitionsConversionContext
import maryk.core.values.IsValuesGetter
import maryk.core.values.ObjectValues

/** Stable geohash-prefix index transform for a [GeoPoint] [reference]. */
data class GeoHash private constructor(
    val reference: IsIndexablePropertyReference<GeoPoint>,
    val precisionBits: UInt,
    private val useStoredCoordinates: Boolean,
) : IsIndexable {
    constructor(
        reference: IsIndexablePropertyReference<GeoPoint>,
        precisionBits: UInt = 32u,
    ) : this(reference, precisionBits, true)

    fun copy(
        reference: IsIndexablePropertyReference<GeoPoint> = this.reference,
        precisionBits: UInt = this.precisionBits,
    ): GeoHash = GeoHash(reference, precisionBits, useStoredCoordinates)

    private val coordinateFormat get() = if (useStoredCoordinates) STORED_COORDINATES else INPUT_COORDINATES
    internal val usesInputCoordinates get() = !useStoredCoordinates

    override val indexKeyPartType = IndexKeyPartType.GeoHash
    override val referenceStorageByteArray by lazy { Bytes(toReferenceStorageByteArray()) }

    init {
        require(precisionBits in 8u..48u && precisionBits % 8u == 0u) {
            "Geohash precision must be byte-aligned and within 8..48 bits"
        }
    }

    override fun toStorageByteArrays(values: IsValuesGetter): List<ByteArray> =
        reference.getValueOrNull(values)?.let { listOf(encodePoint(it)) } ?: emptyList()

    override fun forEachStorageByteArray(values: IsValuesGetter, emit: (ByteArray) -> Unit) {
        reference.getValueOrNull(values)?.let { emit(encodePoint(it)) }
    }

    internal fun encodePoint(point: GeoPoint): ByteArray {
        val indexed = if (!useStoredCoordinates) point
        else GeoPoint(point.latitudeAsInt(), point.longitudeAsInt())
        return indexed.geoHashBits(precisionBits)
    }

    override fun calculateStorageByteLengthForIndex(values: IsValuesGetter, keySize: Int?): Int {
        if (reference.getValueOrNull(values) == null) return 0
        val valueLength = byteSize
        return valueLength + valueLength.calculateVarByteLength() + (keySize ?: 0)
    }

    override fun writeStorageBytesForIndex(values: IsValuesGetter, key: ByteArray?, writer: (Byte) -> Unit) {
        var written = false
        forEachStorageByteArray(values) { bytes ->
            if (!written) {
                bytes.forEach(writer)
                bytes.size.writeVarBytes(writer)
                key?.forEach(writer)
                written = true
            }
        }
    }

    override fun writeStorageBytes(values: IsValuesGetter, writer: (Byte) -> Unit) {
        var written = false
        forEachStorageByteArray(values) { bytes ->
            if (!written) {
                bytes.forEach(writer)
                written = true
            }
        }
    }

    override fun calculateReferenceStorageByteLength() =
        reference.calculateReferenceStorageByteLength().let { referenceLength ->
            indexReferenceHeaderSize(referenceLength, !useStoredCoordinates) + referenceLength + 1
        }

    override fun writeReferenceStorageBytes(writer: (Byte) -> Unit) {
        writeReferenceDescriptor(reference.calculateReferenceStorageByteLength(), reference::writeReferenceStorageBytes, writer)
    }

    internal fun writeReferenceDescriptor(referenceLength: Int, writeReference: ((Byte) -> Unit) -> Unit, writer: (Byte) -> Unit) {
        writeIndexReferenceHeader(referenceLength, !useStoredCoordinates, writer)
        writeReference(writer)
        writer(precisionBits.toByte())
    }

    override fun isCompatibleWithModel(dataModel: IsRootDataModel) =
        reference.isCompatibleWithModel(dataModel)

    val byteSize get() = (precisionBits.toInt() + 7) / 8

    internal object Model :
        TypedObjectDataModel<GeoHash, Model, DefinitionsConversionContext, DefinitionsConversionContext>() {
        val reference by contextual(
            index = 1u,
            getter = GeoHash::reference,
            definition = ContextualPropertyReferenceDefinition<DefinitionsConversionContext>(
                contextualResolver = {
                    it?.propertyDefinitions as? BaseDataModel<*>? ?: throw ContextNotFoundException()
                }
            ),
            fromSerializable = {
                @Suppress("UNCHECKED_CAST")
                it as IsIndexablePropertyReference<GeoPoint>
            },
        )
        val precisionBits by number(
            index = 2u,
            getter = GeoHash::precisionBits,
            type = UInt32,
            minValue = 8u,
            maxValue = 48u,
            default = 32u,
        )

        val coordinateFormat by number(
            index = 3u,
            getter = GeoHash::coordinateFormat,
            type = UInt32,
            minValue = INPUT_COORDINATES,
            maxValue = STORED_COORDINATES,
            default = INPUT_COORDINATES,
        )

        override fun invoke(values: ObjectValues<GeoHash, Model>) = GeoHash(
            reference = values.required(reference),
            precisionBits = values.required(precisionBits),
            useStoredCoordinates = when (val format = values.required(coordinateFormat)) {
                INPUT_COORDINATES -> false
                STORED_COORDINATES -> true
                else -> throw IllegalArgumentException("Unsupported GeoHash coordinate format $format")
            },
        )
    }
}

private const val INPUT_COORDINATES = 1u
private const val STORED_COORDINATES = 2u
