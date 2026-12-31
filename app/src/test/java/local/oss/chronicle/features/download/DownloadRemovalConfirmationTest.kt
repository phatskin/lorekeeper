package local.oss.chronicle.features.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadRemovalConfirmationTest {
    @Test
    fun `opening and non-confirming paths perform zero removals`() {
        var removals = 0
        val confirmation = DownloadRemovalConfirmation { removals++ }

        assertFalse(confirmation.isConfirmed)
        assertEquals(0, removals)
    }

    @Test
    fun `explicit confirmation performs exactly one removal`() {
        var removals = 0
        val confirmation = DownloadRemovalConfirmation { removals++ }

        assertTrue(confirmation.confirm())
        confirmation.dispatch()
        assertFalse(confirmation.confirm())

        assertTrue(confirmation.isConfirmed)
        assertEquals(1, removals)
    }
}

