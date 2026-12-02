package io.maryk.cli

import kotlinx.cinterop.ExperimentalForeignApi
import maryk.foundationdb.FDB
import platform.posix._exit
import platform.posix.fflush
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.OsFamily
import kotlin.native.Platform
import kotlin.system.exitProcess

@OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class)
internal actual fun finishCliProcess(status: Int) {
    if (Platform.osFamily == OsFamily.MACOSX && FDB.isAPIVersionSelected()) {
        // The CLI has closed its stores and stopped FoundationDB. Its bundled OpenSSL can
        // crash in the C exit handlers on macOS, so flush output and skip those handlers.
        fflush(null)
        _exit(status)
    }
    if (status != 0) exitProcess(status)
}

internal actual fun shutdownCliProcessResources() {
    if (FDB.isAPIVersionSelected()) FDB.instance().shutdown()
}
