package io.maryk.cli

import com.varabyte.kotter.runtime.Session

/** Determines if the current process is attached to an interactive terminal. */
expect fun isInteractiveTerminal(): Boolean

internal expect fun runTerminalSession(block: Session.() -> Unit)
