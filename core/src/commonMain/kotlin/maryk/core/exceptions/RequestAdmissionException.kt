package maryk.core.exceptions

/** Fixed, caller-safe reason to reject a request before constructing its value graph. */
class RequestAdmissionException(message: String) : RequestException(message)
