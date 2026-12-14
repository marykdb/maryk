package io.maryk.app.data

import maryk.datastore.shared.rethrowIfFatal
import maryk.json.ExceptionWhileReadingJson
import maryk.json.InvalidJsonContent

/** Parser errors from a user document are validation failures, even though the readers use [Error]. */
internal fun Throwable.rethrowIfFatalUnlessDocumentParse() {
    if (this !is InvalidJsonContent && this !is ExceptionWhileReadingJson) rethrowIfFatal()
}

internal inline fun <T> runCatchingDocumentInput(
    parseFailureIsInput: () -> Boolean = { true },
    block: () -> T,
): Result<T> = runCatching(block).onFailure { failure ->
    if (parseFailureIsInput()) failure.rethrowIfFatalUnlessDocumentParse() else failure.rethrowIfFatal()
}
