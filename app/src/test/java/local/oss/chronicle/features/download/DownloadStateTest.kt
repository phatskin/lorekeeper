package local.oss.chronicle.features.download

import com.tonyodev.fetch2.Download
import com.tonyodev.fetch2.Error
import com.tonyodev.fetch2.Status
import io.mockk.every
import io.mockk.mockk
import local.oss.chronicle.data.sources.plex.CachedFileManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadStateTest {
    @Test
    fun `queued state is observable without network availability`() {
        val state = DownloadStateMapper.fromDownloads("plex:1", listOf(download(Status.QUEUED)))

        assertEquals(DownloadStatus.QUEUED, state.status)
        assertNull(state.progressPercent)
    }

    @Test
    fun `progress maps from actual aggregate bytes`() {
        val state = DownloadStateMapper.fromDownloads(
            "plex:1",
            listOf(download(Status.DOWNLOADING, downloaded = 25L, total = 100L)),
        )

        assertEquals(DownloadStatus.DOWNLOADING, state.status)
        assertEquals(25, state.progressPercent)
        assertEquals(25L, state.bytesDownloaded)
        assertEquals(100L, state.totalBytes)
    }

    @Test
    fun `multi track progress aggregates known sizes`() {
        val state = DownloadStateMapper.fromDownloads(
            "plex:1",
            listOf(
                download(Status.DOWNLOADING, downloaded = 25L, total = 100L, id = 1),
                download(Status.QUEUED, downloaded = 50L, total = 100L, id = 2),
            ),
        )

        assertEquals(75L, state.bytesDownloaded)
        assertEquals(200L, state.totalBytes)
        assertEquals(37, state.progressPercent)
    }

    @Test
    fun `partially known multi track size keeps total unknown`() {
        val state = DownloadStateMapper.fromDownloads(
            "plex:1",
            listOf(
                download(Status.DOWNLOADING, downloaded = 25L, total = 100L, id = 1),
                download(Status.QUEUED, downloaded = 50L, total = 0L, id = 2),
            ),
        )

        assertEquals(75L, state.bytesDownloaded)
        assertNull(state.totalBytes)
        assertNull(state.progressPercent)
    }

    @Test
    fun `aggregate byte counts saturate instead of overflowing`() {
        val state = DownloadStateMapper.fromDownloads(
            "plex:1",
            listOf(
                download(Status.DOWNLOADING, downloaded = Long.MAX_VALUE, total = Long.MAX_VALUE, id = 1),
                download(Status.QUEUED, downloaded = 1L, total = 1L, id = 2),
            ),
        )

        assertEquals(Long.MAX_VALUE, state.bytesDownloaded)
        assertEquals(Long.MAX_VALUE, state.totalBytes)
    }

    @Test
    fun `waiting network remains distinct from not downloaded`() {
        val state = DownloadStateMapper.fromDownloads(
            "plex:1",
            listOf(download(Status.QUEUED)),
            waitingForNetwork = true,
        )

        assertEquals(DownloadStatus.WAITING_NETWORK, state.status)
    }

    @Test
    fun `completed maps to one hundred percent`() {
        val state = DownloadStateMapper.fromDownloads(
            "plex:1",
            listOf(download(Status.COMPLETED, downloaded = 100L, total = 100L)),
        )

        assertEquals(DownloadStatus.COMPLETED, state.status)
        assertEquals(100, state.progressPercent)
    }

    @Test
    fun `queued downloading completed lifecycle remains canonical`() {
        assertEquals(
            DownloadStatus.QUEUED,
            DownloadStateMapper.fromDownloads("plex:1", listOf(download(Status.QUEUED))).status,
        )
        assertEquals(
            DownloadStatus.DOWNLOADING,
            DownloadStateMapper.fromDownloads("plex:1", listOf(download(Status.DOWNLOADING))).status,
        )
        assertEquals(
            DownloadStatus.COMPLETED,
            DownloadStateMapper.fromDownloads("plex:1", listOf(download(Status.COMPLETED))).status,
        )
    }

    @Test
    fun `recoverable Fetch network error becomes waiting state`() {
        val failed = download(Status.FAILED, error = Error.CONNECTION_TIMED_OUT)

        val state = DownloadStateMapper.fromDownloads("plex:1", listOf(failed))

        assertEquals(DownloadStatus.WAITING_NETWORK, state.status)
        assertEquals(Error.CONNECTION_TIMED_OUT.name, state.failureReason)
    }

    @Test
    fun `terminal Fetch error remains failed`() {
        val failed = download(Status.FAILED, error = Error.HTTP_NOT_FOUND)

        val state = DownloadStateMapper.fromDownloads("plex:1", listOf(failed))

        assertEquals(DownloadStatus.FAILED, state.status)
        assertEquals(Error.HTTP_NOT_FOUND.name, state.failureReason)
    }

    @Test
    fun `authoritative progress event replaces stale waiting group snapshot`() {
        val staleGroupDownload = download(Status.QUEUED, id = 7)
        val progressEvent = download(Status.DOWNLOADING, downloaded = 50L, total = 100L, id = 7)

        val state = DownloadStateMapper.fromGroupEvent(
            bookId = "plex:1",
            groupDownloads = listOf(staleGroupDownload),
            authoritativeDownload = progressEvent,
            waitingForNetwork = true,
        )

        assertEquals(DownloadStatus.DOWNLOADING, state.status)
        assertEquals(50, state.progressPercent)
    }

    @Test
    fun `track start keeps aggregate progress from the rest of the group`() {
        val completedTrack = download(Status.COMPLETED, downloaded = 100L, total = 100L, id = 1)
        val startedTrack = download(Status.DOWNLOADING, downloaded = 10L, total = 100L, id = 2)
        val staleStartedTrack = download(Status.DOWNLOADING, downloaded = 0L, total = 100L, id = 2)

        val state = DownloadStateMapper.fromGroupEvent(
            bookId = "plex:1",
            groupDownloads = listOf(completedTrack, staleStartedTrack),
            authoritativeDownload = startedTrack,
            waitingForNetwork = false,
        )

        assertEquals(110L, state.bytesDownloaded)
        assertEquals(200L, state.totalBytes)
        assertEquals(55, state.progressPercent)
        assertEquals(DownloadStatus.DOWNLOADING, state.status)
    }

    @Test
    fun `local completion state is independent from Plex connectivity`() {
        val completed = DownloadState(
            bookId = "plex:1",
            status = DownloadStatus.COMPLETED,
            progressPercent = 100,
        )

        assertEquals(DownloadStatus.COMPLETED, completed.status)
    }

    @Test
    fun `download context connection failure becomes recoverable waiting state`() {
        val state = CachedFileManager.preparationFailureState("plex:1", waitingForNetwork = true)

        assertEquals(DownloadStatus.WAITING_NETWORK, state.status)
        assertEquals("CONNECTION_UNAVAILABLE", state.failureReason)
    }

    @Test
    fun `active duplicate is ignored but context waiting request may retry`() {
        assertTrue(
            CachedFileManager.shouldIgnoreDownloadRequest(
                DownloadState.queued("plex:1"),
                contextWaitingForNetwork = false,
            ),
        )
        assertFalse(
            CachedFileManager.shouldIgnoreDownloadRequest(
                DownloadState(
                    bookId = "plex:1",
                    status = DownloadStatus.WAITING_NETWORK,
                ),
                contextWaitingForNetwork = true,
            ),
        )
    }

    @Test
    fun `retry reconstruction may replace its transitional queued marker`() {
        assertFalse(
            CachedFileManager.shouldIgnoreDownloadRequest(
                currentState = DownloadState.queued("plex:1"),
                contextWaitingForNetwork = false,
                allowWaitingNetworkRetry = true,
            ),
        )
    }

    private fun download(
        status: Status,
        downloaded: Long = 0L,
        total: Long = 0L,
        error: Error = Error.NONE,
        id: Int = 0,
    ): Download {
        val result = mockk<Download>()
        every { result.id } returns id
        every { result.status } returns status
        every { result.downloaded } returns downloaded
        every { result.total } returns total
        every { result.error } returns error
        return result
    }
}
