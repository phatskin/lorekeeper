package local.oss.chronicle.features.download

import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadCancellationConfirmationTest {
    @Test
    fun `confirmation dispatches once`() {
        var calls = 0
        val confirmation = DownloadCancellationConfirmation { calls++ }

        assertEquals(true, confirmation.confirm())
        confirmation.dispatch()
        assertEquals(false, confirmation.confirm())
        assertEquals(1, calls)
    }
}
