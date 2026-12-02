package io.maryk.cli

import com.varabyte.kotter.foundation.session
import com.varabyte.kotter.runtime.Session
import com.varabyte.kotter.runtime.terminal.Terminal
import com.varabyte.kotter.terminal.native.NativeTerminal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.shareIn
import platform.posix.STDIN_FILENO
import platform.posix.STDOUT_FILENO
import platform.posix.isatty

actual fun isInteractiveTerminal(): Boolean {
    val stdinInteractive = isatty(STDIN_FILENO) != 0
    val stdoutInteractive = isatty(STDOUT_FILENO) != 0
    return stdinInteractive && stdoutInteractive
}

internal actual fun runTerminalSession(block: Session.() -> Unit) =
    session(terminal = Utf8InputTerminal(NativeTerminal()), block = block)

/** Kotter 1.4's native terminal emits raw bytes. The input editor expects UTF-16 characters. */
private class Utf8InputTerminal(private val terminal: Terminal) : Terminal by terminal {
    private val scope = CoroutineScope(Dispatchers.Default)
    private val input = terminal.read().decodeTerminalUtf8().shareIn(scope, SharingStarted.Lazily)

    override fun read() = input

    override fun close() {
        scope.cancel()
        terminal.close()
    }
}
