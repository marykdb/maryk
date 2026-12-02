package io.maryk.cli

internal expect fun finishCliProcess(status: Int)

internal expect fun shutdownCliProcessResources()
