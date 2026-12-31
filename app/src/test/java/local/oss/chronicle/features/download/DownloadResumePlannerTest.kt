package local.oss.chronicle.features.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadResumePlannerTest {
    @Test
    fun `nonzero Fetch offset with empty destination is rejected`() {
        val result = DownloadResumePlanner.inspect(
            downloadedBytes = 83_337_216L,
            fetchTotalBytes = 176_115_510L,
            expectedBytes = 176_115_510L,
            destinationExists = true,
            destinationBytes = 0L,
            requestIdentityMatches = true,
        )

        assertEquals(DownloadResumePlanner.Decision.REJECT_EMPTY_DESTINATION, result.decision)
        assertEquals(0L, result.resumeOffset)
    }

    @Test
    fun `destination shorter than persisted offset is rejected`() {
        val result = DownloadResumePlanner.inspect(
            downloadedBytes = 100L,
            fetchTotalBytes = 1_000L,
            expectedBytes = 1_000L,
            destinationExists = true,
            destinationBytes = 99L,
            requestIdentityMatches = true,
        )

        assertEquals(DownloadResumePlanner.Decision.REJECT_SHORT_DESTINATION, result.decision)
    }

    @Test
    fun `destination longer than persisted offset remains resumable`() {
        val result = DownloadResumePlanner.inspect(
            downloadedBytes = 100L,
            fetchTotalBytes = 1_000L,
            expectedBytes = 1_000L,
            destinationExists = true,
            destinationBytes = 150L,
            requestIdentityMatches = true,
        )

        assertTrue(result.accepted)
        assertEquals(100L, result.resumeOffset)
    }

    @Test
    fun `identity mismatch is rejected even when file length looks resumable`() {
        val result = DownloadResumePlanner.inspect(
            downloadedBytes = 100L,
            fetchTotalBytes = 1_000L,
            expectedBytes = 1_000L,
            destinationExists = true,
            destinationBytes = 100L,
            requestIdentityMatches = false,
        )

        assertEquals(DownloadResumePlanner.Decision.REJECT_IDENTITY, result.decision)
    }

    @Test
    fun `zero offset can create a missing destination without stale resume`() {
        val result = DownloadResumePlanner.inspect(
            downloadedBytes = 0L,
            fetchTotalBytes = 1_000L,
            expectedBytes = 1_000L,
            destinationExists = false,
            destinationBytes = null,
            requestIdentityMatches = true,
        )

        assertTrue(result.accepted)
        assertEquals(0L, result.resumeOffset)
    }
}
