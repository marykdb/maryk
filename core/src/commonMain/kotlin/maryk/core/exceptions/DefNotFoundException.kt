package maryk.core.exceptions

/** Exception with [message] thrown when definition is not found */
open class DefNotFoundException(message: String) : Exception(message)

internal class RetiredPropertyReferenceException(message: String) : DefNotFoundException(message)
