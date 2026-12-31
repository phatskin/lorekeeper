package local.oss.chronicle.views

import local.oss.chronicle.features.download.DownloadState
import local.oss.chronicle.features.download.DownloadStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadCoverProgressTest {
    @Test
    fun `zero progress reveals no colour`() {
        assertFraction(0f, DownloadStatus.DOWNLOADING, 0)
    }

    @Test
    fun `twenty five percent reveals the left quarter`() {
        assertFraction(0.25f, DownloadStatus.DOWNLOADING, 25)
    }

    @Test
    fun `fifty percent reveals the left half`() {
        assertFraction(0.5f, DownloadStatus.DOWNLOADING, 50)
    }

    @Test
    fun `seventy five percent reveals the left three quarters`() {
        assertFraction(0.75f, DownloadStatus.DOWNLOADING, 75)
    }

    @Test
    fun `completed progress reveals the entire cover`() {
        assertFraction(1f, DownloadStatus.COMPLETED, 100)
    }

    @Test
    fun `progress is clamped to the cover bounds`() {
        assertFraction(0f, DownloadStatus.DOWNLOADING, -20)
        assertFraction(1f, DownloadStatus.DOWNLOADING, 140)
    }

    @Test
    fun `unknown active progress stays desaturated instead of implying completion`() {
        assertEquals(
            0f,
            DownloadCoverProgress.fraction(DownloadState("plex:1", DownloadStatus.QUEUED)),
            0f,
        )
        assertEquals(
            0f,
            DownloadCoverProgress.fraction(DownloadState("plex:1", DownloadStatus.FAILED)),
            0f,
        )
    }

    @Test
    fun `paused and resumed progress retain the known fraction`() {
        assertFraction(0.5f, DownloadStatus.PAUSED, 50)
        assertFraction(0.75f, DownloadStatus.DOWNLOADING, 75)
    }

    @Test
    fun `non-download state restores the normal full colour cover`() {
        assertEquals(1f, DownloadCoverProgress.fraction(null), 0f)
        assertFraction(1f, DownloadStatus.CANCELLED, null)
    }

    private fun assertFraction(
        expected: Float,
        status: DownloadStatus,
        progress: Int?,
    ) {
        assertEquals(
            expected,
            DownloadCoverProgress.fraction(
                DownloadState(
                    bookId = "plex:1",
                    status = status,
                    progressPercent = progress,
                ),
            ),
            0.001f,
        )
    }
}
