package local.oss.chronicle.application

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChronicleApplicationNetworkTest {
    @Test
    fun `stored server connection is skipped when startup has no network`() {
        assertFalse(ChronicleApplication.shouldAttemptStoredServerConnection(networkConnected = false))
    }

    @Test
    fun `stored server connection remains eligible when startup has network`() {
        assertTrue(ChronicleApplication.shouldAttemptStoredServerConnection(networkConnected = true))
    }
}
