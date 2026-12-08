@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package maryk.datastore.remote

import kotlinx.cinterop.toKString
import maryk.file.File
import platform.posix.chmod
import platform.posix.getenv
import platform.posix.mkdir
import platform.posix.remove
import platform.posix.rmdir
import platform.posix.setenv
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SshTunnelNativeTest {
    @Test
    fun missingSshExecutableFailsDuringSpawn() {
        val directory = "/tmp/maryk-remote-ssh-${Random.nextInt()}"
        val originalPath = getenv("PATH")?.toKString().orEmpty()

        check(mkdir(directory, 0x1C0u) == 0)
        check(setenv("PATH", directory, 1) == 0)

        try {
            val exception = assertFailsWith<IllegalStateException> {
                assertNotNull(defaultSshTunnelFactory()).open(
                    RemoteSshConfig(host = "ssh.example"),
                    SshTarget(host = "127.0.0.1", port = 1),
                )
            }

            assertContains(exception.message.orEmpty(), "Failed to spawn ssh tunnel")
        } finally {
            setenv("PATH", originalPath, 1)
            rmdir(directory)
        }
    }

    @Test
    fun sshProcessExitFailsBeforeTunnelIsReturned() {
        val directory = "/tmp/maryk-remote-ssh-${Random.nextInt()}"
        val sshPath = "$directory/ssh"
        val originalPath = getenv("PATH")?.toKString().orEmpty()

        check(mkdir(directory, 0x1C0u) == 0)
        File.writeText(sshPath, "#!/bin/sh\nexit 73\n")
        check(chmod(sshPath, 0x1EDu) == 0)
        check(setenv("PATH", "$directory:$originalPath", 1) == 0)

        try {
            val exception = assertFailsWith<IllegalStateException> {
                assertNotNull(defaultSshTunnelFactory()).open(
                    RemoteSshConfig(host = "ssh.example"),
                    SshTarget(host = "127.0.0.1", port = 1),
                )
            }

            assertContains(exception.message.orEmpty(), "exited")
        } finally {
            setenv("PATH", originalPath, 1)
            remove(sshPath)
            rmdir(directory)
        }
    }

    @Test
    fun sshProcessTunnelBindsLoopbackAndReleasesPortOnClose() {
        val directory = "/tmp/maryk-remote-ssh-${Random.nextInt()}"
        val sshPath = "$directory/ssh"
        val originalPath = getenv("PATH")?.toKString().orEmpty()

        check(mkdir(directory, 0x1C0u) == 0)
        File.writeText(
            sshPath,
            """
            #!/bin/sh
            while [ "${'$'}#" -gt 0 ]; do
                if [ "${'$'}1" = "-L" ]; then
                    forward="${'$'}2"
                    break
                fi
                shift
            done
            case "${'$'}forward" in
                127.0.0.1:*) remainder="${'$'}{forward#127.0.0.1:}" ;;
                *) exit 74 ;;
            esac
            port="${'$'}{remainder%%:*}"
            nc -4 -lk 127.0.0.1 "${'$'}port" </dev/null >/dev/null &
            listener=${'$'}!
            trap 'kill "${'$'}listener" 2>/dev/null; wait "${'$'}listener" 2>/dev/null' EXIT
            trap 'exit 143' TERM
            attempt=0
            while [ "${'$'}attempt" -lt 100 ]; do
                kill -0 "${'$'}listener" 2>/dev/null || exit 75
                if nc -4 -z -w 1 127.0.0.1 "${'$'}port"; then
                    printf '%s\n' "$SSH_FORWARD_READY"
                    wait "${'$'}listener"
                    exit "${'$'}?"
                fi
                attempt=${'$'}((attempt + 1))
                sleep 0.05
            done
            exit 75
            """.trimIndent() + "\n",
        )
        check(chmod(sshPath, 0x1EDu) == 0)
        check(setenv("PATH", "$directory:$originalPath", 1) == 0)

        try {
            val factory = assertNotNull(defaultSshTunnelFactory())
            val tunnel = factory.open(
                RemoteSshConfig(host = "ssh.example"),
                SshTarget(host = "127.0.0.1", port = 1),
            )
            try {
                assertTrue(tunnel.isActive)
            } finally {
                tunnel.close()
            }
            assertFalse(tunnel.isActive)
            assertFalse(tunnel.isActive)

            factory.open(
                RemoteSshConfig(host = "ssh.example", localPort = tunnel.localPort),
                SshTarget(host = "127.0.0.1", port = 1),
            ).close()
        } finally {
            setenv("PATH", originalPath, 1)
            remove(sshPath)
            rmdir(directory)
        }
    }
}
