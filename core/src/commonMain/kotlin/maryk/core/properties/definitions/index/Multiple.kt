package maryk.core.properties.definitions.index

import maryk.core.extensions.bytes.calculateVarByteLength
import maryk.core.extensions.bytes.writeVarBytes
import maryk.core.models.IsRootDataModel
import maryk.core.models.SingleValueDataModel
import maryk.core.properties.definitions.InternalMultiTypeDefinition
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.references.ValueWithFlexBytesPropertyReference
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.TypedValue
import maryk.core.query.DefinitionsConversionContext
import maryk.core.values.IsValuesGetter
import maryk.core.values.ObjectValues
import maryk.core.values.construct

/** Class to encode multiple [references] for key or other indexable usages */
data class Multiple private constructor(
    val references: List<IsIndexable>,
    private val legacyDescriptor: Boolean,
) : IsIndexable {
    constructor(references: List<IsIndexable>) : this(references, false)

    fun copy(references: List<IsIndexable> = this.references): Multiple = Multiple(references, legacyDescriptor)

    init {
        require(references.isNotEmpty()) { "Multiple index requires at least one reference" }
    }

    override val indexKeyPartType = IndexKeyPartType.Multiple
    internal val versionedDescriptorType: IndexKeyPartType<Multiple>
        get() = if (legacyDescriptor) IndexKeyPartType.Multiple else IndexKeyPartType.MultipleV2
    override val referenceStorageByteArray by lazy { Bytes(this.toReferenceStorageByteArray()) }
    override val indexPartCount by lazy { references.sumOf { it.indexPartCount } }

    /** Convenience method to set with each [reference] as separate argument */
    constructor(vararg reference: IsIndexable) : this(listOf(*reference))

    override fun toStorageByteArraysForIndex(values: IsValuesGetter, key: ByteArray?): List<ByteArray> =
        buildList {
            forEachStorageByteArrayForIndex(values, key, ::add)
        }

    override fun forEachStorageByteArrayForIndex(
        values: IsValuesGetter,
        key: ByteArray?,
        emit: (ByteArray) -> Unit
    ) {
        val selectedValues = arrayOfNulls<ByteArray>(references.size)
        val partLengths = IntArray(references.size)
        val keySize = key?.size ?: 0

        val suffix = if (references.size == 2 && references[0] is Split) {
            (references[1] as? Split)?.takeIf {
                it.reference::class == ValueWithFlexBytesPropertyReference::class &&
                    it.reference.componentDefinition() is StringDefinition
            }?.let(::SplitSuffix)
        } else null

        fun appendCombination(depth: Int, valueBytesLength: Int, lengthBytesLength: Int) {
            if (depth == references.size) {
                val totalLength = valueBytesLength
                    .checkedIndexByteLengthPlus(lengthBytesLength)
                    .checkedIndexByteLengthPlus(keySize)

                emit(ByteArray(totalLength).also { output ->
                    var writeIndex = 0
                    selectedValues.forEach { selectedValue ->
                        val bytes = selectedValue ?: return@forEach
                        bytes.copyInto(output, writeIndex)
                        writeIndex += bytes.size
                    }

                    for (sizeIndex in partLengths.lastIndex downTo 0) {
                        partLengths[sizeIndex].writeVarBytes { output[writeIndex++] = it }
                    }

                    key?.copyInto(output, writeIndex)
                })
                return
            }

            val consume: (ByteArray) -> Unit = { option ->
                selectedValues[depth] = option
                partLengths[depth] = option.size
                appendCombination(
                    depth = depth + 1,
                    valueBytesLength = valueBytesLength.checkedIndexByteLengthPlus(option.size),
                    lengthBytesLength = lengthBytesLength.checkedIndexByteLengthPlus(option.size.calculateVarByteLength())
                )
            }
            if (depth == 1 && suffix != null) suffix.emitComponents(values, consume)
            else references[depth].forEachIndexComponent(values, consume)
        }

        appendCombination(depth = 0, valueBytesLength = 0, lengthBytesLength = 0)
    }

    override fun calculateStorageByteLengthForIndex(values: IsValuesGetter, keySize: Int?): Int {
        val subValues = references.map { it.indexComponents(values) }
        if (subValues.any { it.isEmpty() }) {
            return 0
        }

        val longestCombination = subValues.sumOf { options ->
            val maxLength = options.maxOf { it.size }
            maxLength.checkedIndexByteLengthPlus(maxLength.calculateVarByteLength())
        }

        return longestCombination.checkedIndexByteLengthPlus(keySize ?: 0)
    }

    override fun writeStorageBytesForIndex(values: IsValuesGetter, key: ByteArray?, writer: (byte: Byte) -> Unit) {
        var written = false
        forEachStorageByteArrayForIndex(values, key) { bytes ->
            if (!written) {
                bytes.forEach(writer)
                written = true
            }
        }
    }

    override fun writeStorageBytes(values: IsValuesGetter, writer: (byte: Byte) -> Unit) {
        for (reference in references) {
            var found = false
            reference.forEachStorageByteArray(values) { bytes ->
                if (!found) {
                    bytes.forEach(writer)
                    found = true
                }
            }
            if (!found) return
        }
    }

    override fun isCompatibleWithModel(dataModel: IsRootDataModel): Boolean {
        for (reference in this.references) {
            if (!reference.isCompatibleWithModel(dataModel)) {
                return false
            }
        }
        return true
    }

    override fun calculateReferenceStorageByteLength(): Int {
        val bodyLength = references.sumOf {
            it.calculateReferenceStorageByteLength().let { length ->
                length + length.calculateVarByteLength()
            }
        }
        val headerLength = if (legacyDescriptor) indexKeyPartType.index.calculateVarByteLength()
        else indexReferenceHeaderSize(bodyLength, legacy = false)
        return headerLength + bodyLength
    }

    /**
     * Frame the whole descriptor so the namespace of a shorter tuple cannot contain a longer one.
     */
    override fun writeReferenceStorageBytes(writer: (Byte) -> Unit) {
        val bodyLength = references.sumOf { it.calculateReferenceStorageByteLength().let { size -> size + size.calculateVarByteLength() } }
        writeDescriptorHeader(bodyLength, writer)
        for (reference in this.references) {
            reference.calculateReferenceStorageByteLength().writeVarBytes(writer)
            reference.writeReferenceStorageBytes(writer)
        }
    }

    internal fun writeDescriptorHeader(bodyLength: Int, writer: (Byte) -> Unit) {
        if (legacyDescriptor) indexKeyPartType.index.writeVarBytes(writer)
        else writeIndexReferenceHeader(bodyLength, legacy = false, writer)
    }

    internal object Model :
        SingleValueDataModel<List<TypedValue<IndexKeyPartType<*>, IsIndexable>>, List<IsIndexable>, Multiple, Model, DefinitionsConversionContext>(
            singlePropertyDefinitionGetter = { Model.references }
        ) {
        override fun invoke(values: ObjectValues<Multiple, Model>) =
            values.construct(references, ::Multiple)

        val references by list(
            1u,
            getter = Multiple::references,
            valueDefinition = InternalMultiTypeDefinition(
                typeEnum = IndexKeyPartType,
                definitionMap = mapOfSimpleIndexKeyPartDefinitions +
                    (IndexKeyPartType.AnyOf to mapOfIndexKeyPartDefinitions.getValue(IndexKeyPartType.AnyOf))
            ),
            toSerializable = { value ->
                TypedValue(value.descriptorKeyPartType, value)
            },
            fromSerializable = { typedValue ->
                typedValue.value
            }
        )
    }

    internal object LegacyModel :
        SingleValueDataModel<List<TypedValue<IndexKeyPartType<*>, IsIndexable>>, List<IsIndexable>, Multiple, LegacyModel, DefinitionsConversionContext>(
            singlePropertyDefinitionGetter = { LegacyModel.references }
        ) {
        override fun invoke(values: ObjectValues<Multiple, LegacyModel>) =
            Multiple(references = values.required(references), legacyDescriptor = true)

        val references by list(
            1u,
            getter = Multiple::references,
            valueDefinition = InternalMultiTypeDefinition(
                typeEnum = IndexKeyPartType,
                definitionMap = mapOfSimpleIndexKeyPartDefinitions,
            ),
            toSerializable = { value -> TypedValue(value.descriptorKeyPartType, value) },
            fromSerializable = { it.value },
        )
    }
}

internal fun Int.checkedIndexByteLengthPlus(addend: Int): Int {
    require(addend >= 0) { "Index byte length cannot be negative: $addend" }
    require(this <= Int.MAX_VALUE - addend) { "Index byte length exceeds Int range" }
    return this + addend
}

/** Replay a small built-in token suffix for this record only. Keep the first pass streaming. */
private class SplitSuffix(private val split: Split) {
    private var firstPass = true
    private var components: MutableList<ByteArray>? = ArrayList()

    fun emitComponents(values: IsValuesGetter, emit: (ByteArray) -> Unit) {
        if (!firstPass) {
            components?.forEach(emit) ?: split.forEachIndexComponent(values, emit)
            return
        }
        firstPass = false
        var remaining = 16 * 1024
        split.forEachIndexComponent(values) { bytes ->
            components?.let { retained ->
                if (retained.size == 64 || bytes.size > remaining) {
                    components = null
                } else {
                    remaining -= bytes.size
                    retained.add(bytes)
                }
            }
            emit(bytes)
        }
    }
}
