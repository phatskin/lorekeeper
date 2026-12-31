package local.oss.chronicle.features.bookdetails

import local.oss.chronicle.features.download.DownloadState
import local.oss.chronicle.features.download.DownloadStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BookDownloadStateProjectionTest {
    private val bookId = "plex:125633"

    @Test
    fun `waiting network is replaced by connecting in the observable projection`() {
        val state = BookDownloadStateProjection.forBook(
            states = mapOf(bookId to DownloadState(bookId, DownloadStatus.CONNECTING)),
            bookId = bookId,
            bookCached = false,
        )

        assertEquals(DownloadStatus.CONNECTING, state.status)
        assertEquals("Connecting", state.displayLabel)
    }

    @Test
    fun `waiting network is replaced by downloading progress`() {
        val state = BookDownloadStateProjection.forBook(
            states = mapOf(
                bookId to DownloadState(
                    bookId = bookId,
                    status = DownloadStatus.DOWNLOADING,
                    bytesDownloaded = 10L,
                    totalBytes = 100L,
                    progressPercent = 10,
                ),
            ),
            bookId = bookId,
            bookCached = false,
        )

        assertEquals(DownloadStatus.DOWNLOADING, state.status)
        assertEquals("Downloading 10%", state.displayLabel)
    }

    @Test
    fun `newer canonical state cannot be overridden by an older waiting value`() {
        val canonicalStates = mapOf(
            bookId to DownloadState(
                bookId = bookId,
                status = DownloadStatus.DOWNLOADING,
                progressPercent = 25,
            ),
        )

        val state = BookDownloadStateProjection.forBook(canonicalStates, bookId, bookCached = false)

        assertEquals(DownloadStatus.DOWNLOADING, state.status)
        assertTrue(state.displayLabel.startsWith("Downloading"))
    }

    @Test
    fun `recreated details projects the current canonical state immediately`() {
        val canonicalStates = mapOf(bookId to DownloadState(bookId, DownloadStatus.DOWNLOADING, progressPercent = 42))

        val firstScreen = BookDownloadStateProjection.forBook(canonicalStates, bookId, bookCached = false)
        val recreatedScreen = BookDownloadStateProjection.forBook(canonicalStates, bookId, bookCached = false)

        assertEquals(firstScreen, recreatedScreen)
        assertEquals(42, recreatedScreen.progressPercent)
    }

    @Test
    fun `completed local projection survives without a live Fetch state`() {
        val state = BookDownloadStateProjection.forBook(emptyMap(), bookId, bookCached = true)

        assertEquals(DownloadStatus.COMPLETED, state.status)
        assertEquals(100, state.progressPercent)
    }
}
