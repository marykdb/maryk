package io.maryk.cli

import kotlin.system.exitProcess

internal actual fun finishCliProcess(status: Int) {
    if (status != 0) exitProcess(status)
}

internal actual fun shutdownCliProcessResources() = Unit
