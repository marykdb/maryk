package maryk.datastore.remote

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SshForwardConfirmationTest {
    @Test
    fun requiresAnExactCompleteConfirmationLine() {
        val confirmation = SshForwardConfirmation()
        fun accept(text: String): Boolean = text.encodeToByteArray().any(confirmation::accept)

        assertFalse(accept("Waiting for SSH\n"))
        assertFalse(accept("$SSH_FORWARD_READY-extra\n"))
        assertFalse(accept(SSH_FORWARD_READY))
        assertTrue(accept("\n"))
        assertTrue(accept("$SSH_FORWARD_READY\r\n"))
    }
}
