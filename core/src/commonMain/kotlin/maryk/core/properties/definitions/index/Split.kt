package maryk.core.properties.definitions.index

import maryk.core.extensions.bytes.calculateVarByteLength
import maryk.core.extensions.bytes.writeVarBytes
import maryk.core.models.IsRootDataModel
import maryk.core.models.TypedObjectDataModel
import maryk.core.properties.definitions.InternalMultiTypeDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.contextual.ContextTransformerDefinition
import maryk.core.properties.definitions.enum
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.wrapper.contextual
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.IsIndexablePropertyReference
import maryk.core.properties.references.ValueWithFlexBytesPropertyReference
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.TypedValue
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.DefinitionsConversionContext
import maryk.core.values.IsValuesGetter
import maryk.core.values.ObjectValues
import maryk.lib.bytes.calculateUTF8ByteLength

/** A tokenized component can leave a record without an index entry, even after an ordered prefix. */
fun IsIndexable.hasSplitComponent(): Boolean = when (this) {
    is Split -> true
    is Multiple -> references.any { it.hasSplitComponent() }
    is AnyOf -> references.any { it.hasSplitComponent() }
    is Normalize -> reference.hasSplitComponent()
    is LegacyNormalize -> reference.hasSplitComponent()
    is LegacyNormalizeV2 -> reference.hasSplitComponent()
    else -> false
}

/** Class to split string values by [on] for [reference] in index. */
data class Split private constructor(
    val reference: IsIndexablePropertyReference<String>,
    val on: SplitOn,
    private val indexRowFormat: UInt,
) : IsIndexablePropertyReference<String> {
    constructor(
        reference: IsIndexablePropertyReference<String>,
        on: SplitOn,
    ) : this(reference, on, COMPLETE_SPLIT_ROWS)

    fun copy(
        reference: IsIndexablePropertyReference<String> = this.reference,
        on: SplitOn = this.on,
    ): Split = Split(reference, on, indexRowFormat)

    override val indexKeyPartType = IndexKeyPartType.Split
    override val referenceStorageByteArray by lazy { Bytes(this.toReferenceStorageByteArray()) }
    internal val usesLegacyRows get() = indexRowFormat == LEGACY_SPLIT_ROWS

    init {
        require(indexRowFormat in LEGACY_SPLIT_ROWS..COMPLETE_SPLIT_ROWS) { "Unsupported Split row format $indexRowFormat" }
    }

    override fun getValue(values: IsValuesGetter) =
        splitValues(referenceValues(values)).first().decodeToString()

    override fun getValueOrNull(values: IsValuesGetter) =
        splitValues(referenceValues(values)).firstOrNull()?.decodeToString()

    override fun toStorageByteArrays(values: IsValuesGetter): List<ByteArray> =
        splitValues(referenceValues(values)).distinctBy(::Bytes)

    override fun toStorageByteArraysForIndex(values: IsValuesGetter, key: ByteArray?): List<ByteArray> =
        buildList { forEachStorageByteArrayForIndex(values, key, ::add) }

    override fun forEachStorageByteArrayForIndex(values: IsValuesGetter, key: ByteArray?, emit: (ByteArray) -> Unit) {
        if (indexRowFormat == LEGACY_SPLIT_ROWS) {
            super<IsIndexablePropertyReference>.toStorageByteArraysForIndex(values, key).forEach(emit)
            return
        }
        val seen = mutableSetOf<Bytes>()
        forEachStorageByteArray(values) { token ->
            val component = encodeIndexComponent(token)
            if (seen.add(Bytes(component))) {
                val length = component.size
                val entry = component.copyOf(length + length.calculateVarByteLength() + (key?.size ?: 0))
                var offset = length
                length.writeVarBytes { entry[offset++] = it }
                key?.copyInto(entry, offset)
                emit(entry)
            }
        }
    }

    override fun forEachStorageByteArray(values: IsValuesGetter, emit: (ByteArray) -> Unit) {
        val source = when (reference) {
            is Normalize -> reference.reference
            else -> reference
        }
        // Only the built-in string codec has an identity UTF-8 round trip.
        if (source::class == ValueWithFlexBytesPropertyReference::class && source.componentDefinition() is StringDefinition) {
            val text = source.getValueOrNull(values) ?: return
            text.calculateUTF8ByteLength() // Reject malformed UTF-16 before emitting any component.
            fun emitToken(part: String) {
                // Preserve both normalization passes of splitTokens and Normalize.writeStorageBytes.
                val token = if (reference is Normalize) normalizeStringForIndex(normalizeStringForIndex(part)) else part
                emit(token.encodeToByteArray())
            }
            if (on == SplitOn.Whitespace) text.forEachWhitespaceToken(::emitToken)
            else splitStringForIndex(text, on).forEach(::emitToken)
            return
        }
        source.forEachStorageByteArray(values) { bytes ->
            reference.splitTokens(bytes, on).forEach { splitValue ->
                emit(ByteArray(reference.calculateStorageByteLength(splitValue)).also { byteArray ->
                    var writeIndex = 0
                    reference.writeStorageBytes(splitValue) { byteArray[writeIndex++] = it }
                })
            }
        }
    }

    private fun referenceValues(values: IsValuesGetter) = when (reference) {
        is Normalize -> reference.reference.toStorageByteArrays(values)
        else -> reference.toStorageByteArrays(values)
    }

    private fun splitValues(values: List<ByteArray>): List<ByteArray> =
        values.flatMap { bytes ->
            reference.splitTokens(bytes, on)
        }.map { splitValue ->
            ByteArray(reference.calculateStorageByteLength(splitValue)).also { byteArray ->
                var writeIndex = 0
                reference.writeStorageBytes(splitValue) { byteArray[writeIndex++] = it }
            }
        }

    override fun calculateStorageByteLength(value: String) =
        reference.calculateStorageByteLength(reference.splitQueryTokens(value, on).firstOrNull() ?: "")

    override fun writeStorageBytes(value: String, writer: (byte: Byte) -> Unit) =
        reference.writeStorageBytes(reference.splitQueryTokens(value, on).firstOrNull() ?: "", writer)

    override fun readStorageBytes(length: Int, reader: () -> Byte): String =
        reference.readStorageBytes(length, reader)

    override fun isForPropertyReference(propertyReference: AnyPropertyReference) =
        reference.isForPropertyReference(propertyReference)

    override fun calculateReferenceStorageByteLength() =
        reference.calculateReferenceStorageByteLength().let { refLength ->
            indexReferenceHeaderSize(refLength, indexRowFormat == LEGACY_SPLIT_ROWS) + refLength + 1
        }

    override fun writeReferenceStorageBytes(writer: (Byte) -> Unit) {
        writeReferenceDescriptor(reference.calculateReferenceStorageByteLength(), reference::writeReferenceStorageBytes, writer)
    }

    internal fun writeReferenceDescriptor(referenceLength: Int, writeReference: ((Byte) -> Unit) -> Unit, writer: (Byte) -> Unit) {
        writeIndexReferenceHeader(referenceLength, indexRowFormat == LEGACY_SPLIT_ROWS, writer)
        writeReference(writer)
        writer(on.index.toByte())
    }

    override fun isCompatibleWithModel(dataModel: IsRootDataModel) =
        reference.isCompatibleWithModel(dataModel)

    override fun toQualifierStorageByteArray() = reference.toQualifierStorageByteArray()

    internal object Model : TypedObjectDataModel<Split, Model, DefinitionsConversionContext, DefinitionsConversionContext>() {
        @Suppress("UNCHECKED_CAST")
        val reference by contextual(
            index = 1u,
            getter = Split::reference,
            definition = ContextTransformerDefinition(
                contextTransformer = { context: DefinitionsConversionContext? -> context },
                definition = InternalMultiTypeDefinition(
                    typeEnum = IndexKeyPartType,
                    definitionMap = mapOfStringIndexKeyPartDefinitions,
                    keepAsValues = true
                )
            ),
            toSerializable = { value, _ -> value?.let { TypedValue(it.descriptorKeyPartType, it) } },
            fromSerializable = { it?.toStringIndexablePropertyReference() }
        )

        val on by enum(
            index = 2u,
            getter = Split::on,
            enum = SplitOn
        )

        val rowFormat by number(
            index = 3u,
            getter = Split::indexRowFormat,
            type = UInt32,
            minValue = LEGACY_SPLIT_ROWS,
            maxValue = COMPLETE_SPLIT_ROWS,
            default = LEGACY_SPLIT_ROWS,
        )

        override fun invoke(values: ObjectValues<Split, Model>) =
            values.construct(reference, on, rowFormat, ::Split)
    }
}

private const val LEGACY_SPLIT_ROWS = 1u
private const val COMPLETE_SPLIT_ROWS = 2u

private fun IsIndexablePropertyReference<String>.splitTokens(bytes: ByteArray, on: SplitOn): List<String> = when (this) {
    is Normalize -> this.reference.splitTokens(bytes, on).map(::normalizeStringForIndex)
    else -> {
        var readIndex = 0
        splitStringForIndex(this.readStorageBytes(bytes.size) { bytes[readIndex++] }, on)
    }
}

private fun IsIndexablePropertyReference<String>.splitQueryTokens(value: String, on: SplitOn): List<String> = when (this) {
    is Normalize -> this.reference.splitQueryTokens(value, on).map(::normalizeStringForIndex)
    else -> splitStringForIndex(value, on)
}
