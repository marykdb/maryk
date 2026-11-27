package maryk.core.properties.references

import maryk.core.extensions.bytes.initUIntByVarWithExtraInfo
import maryk.core.extensions.bytes.calculateVarIntWithExtraInfoByteSize
import maryk.lib.exceptions.ParseException

/** Decode Storage index from [reader] and then creates object with [objectCreator] */
fun <T : Any?> decodeStorageIndex(reader: () -> Byte, objectCreator: (UInt, ReferenceType) -> T): T {
    var width = 0
    return initUIntByVarWithExtraInfo({ reader().also { width++ } }) { index, byte ->
        if (width != index.calculateVarIntWithExtraInfoByteSize()) {
            throw ParseException("Noncanonical storage qualifier index")
        }
        objectCreator(index, referenceStorageTypeOf(byte))
    }
}

/** Named property qualifiers keep their type in the low bits of the first index byte. */
internal fun AnyPropertyReference.requireNamedStorageType(type: ReferenceType) {
    var firstByte = true
    writeSelfStorageBytes { byte ->
        if (firstByte) {
            if (referenceStorageTypeOf(byte) != type) {
                throw ParseException("Unexpected storage qualifier type $type for $completeName")
            }
            firstByte = false
        }
    }
}
