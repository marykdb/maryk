package maryk.core.properties.definitions.index

import maryk.core.extensions.bytes.calculateVarByteLength
import maryk.core.extensions.bytes.calculateVarIntWithExtraInfoByteSize
import maryk.core.extensions.bytes.writeVarBytes
import maryk.core.extensions.bytes.writeVarIntWithExtraInfo

internal fun indexReferenceHeaderSize(referenceLength: Int, legacy: Boolean): Int =
    if (legacy) referenceLength.calculateVarIntWithExtraInfoByteSize() else 2 + referenceLength.calculateVarByteLength()

internal fun IsIndexable.writeIndexReferenceHeader(referenceLength: Int, legacy: Boolean, writer: (Byte) -> Unit) {
    if (legacy) {
        referenceLength.writeVarIntWithExtraInfo(descriptorKeyPartType.index.toByte(), writer)
    } else {
        // Mark the framed descriptor and retain all bits of the type tag.
        writer(0)
        writer(descriptorKeyPartType.index.toByte())
        referenceLength.writeVarBytes(writer)
    }
}
