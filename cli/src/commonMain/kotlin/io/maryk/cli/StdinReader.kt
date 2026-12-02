package io.maryk.cli

internal expect fun readStdinBytes(maxBytes: Int = MAX_STDIN_BYTES): ByteArray

internal const val MAX_STDIN_BYTES = 64 * 1024 * 1024
internal const val INTERACTIVE_RECORD_STDIN_ERROR =
    "Use a file in the interactive CLI, or pipe standard input to `maryk --exec`."
