package io.maryk.cli

import com.varabyte.kotter.foundation.session
import com.varabyte.kotter.runtime.Session

internal actual fun runTerminalSession(block: Session.() -> Unit) = session(block = block)

actual fun isInteractiveTerminal(): Boolean {
    return isInteractiveTerminal(
        consolePresent = System.console() != null,
        term = System.getenv("TERM"),
        osName = System.getProperty("os.name"),
    )
}

internal fun isInteractiveTerminal(
    consolePresent: Boolean,
    term: String?,
    osName: String,
): Boolean = consolePresent && (
    osName.startsWith("Windows", ignoreCase = true) || (term != null && term.lowercase() != "dumb")
)
