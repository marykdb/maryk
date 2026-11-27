package maryk.datastore.foundationdb.processors

internal const val SOFT_DELETE_INDICATOR: Byte = 0
internal const val REPLAY_WATERMARK_INDICATOR: Byte = 0b1000

internal const val TRUE: Byte = 1

internal val EMPTY_BYTEARRAY = byteArrayOf()
internal val HISTORIC_REMOVAL_MARKER = byteArrayOf(TRUE)
internal val HISTORIC_DELETE_MARKER = byteArrayOf()

internal fun ByteArray.isHistoricIndexMarker() = isEmpty() || contentEquals(HISTORIC_REMOVAL_MARKER)
