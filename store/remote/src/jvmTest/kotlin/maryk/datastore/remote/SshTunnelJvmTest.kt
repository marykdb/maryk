package maryk.datastore.remote

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

class SshTunnelJvmTest {
    @Test
    fun sshDiagnosticsKeepActionableErrorsWithoutLeakingSecrets() {
        val diagnostics = SshDiagnostics()
        val output = "Host key verification failed\npassword=not-for-logs"
        diagnostics.append(output.encodeToByteArray(), output.length)

        val suffix = diagnostics.suffix()

        assertContains(suffix, "Host key verification failed")
        assertFalse(suffix.contains("not-for-logs"))
        assertFalse(suffix.contains('\n'))
    }

    @Test
    fun sshLocalForwardIsExplicitlyBoundToIpv4Loopback() {
        val command = sshTunnelCommand(
            RemoteSshConfig(host = "ssh.example"),
            SshTarget(host = "remote.internal", port = 8210),
            9821,
        )

        assertContains(command, "127.0.0.1:9821:remote.internal:8210")
        assertContains(command, "ExitOnForwardFailure=yes")
        assertContains(command, "LocalCommand=echo $SSH_FORWARD_READY")
    }
}
