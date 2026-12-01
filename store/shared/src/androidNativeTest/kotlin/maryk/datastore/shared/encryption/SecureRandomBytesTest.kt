package maryk.datastore.shared.encryption

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class SecureRandomBytesTest {
    @Test
    fun usesTheSystemSourceWithoutInvokingTheProvider() = runTest {
        for (size in listOf(0, 12, 16, 24, 32, 64)) {
            val bytes = secureRandomBytes(size) { error("Android Native must use the system RNG") }
            assertEquals(size, bytes.size)
        }
    }
}
