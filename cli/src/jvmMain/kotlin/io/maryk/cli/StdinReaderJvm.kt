package io.maryk.cli

internal actual fun readStdinBytes(maxBytes: Int): ByteArray =
    readBoundedInput(maxBytes, System.`in`::read)
