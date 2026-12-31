package local.oss.chronicle.features.download

import com.tonyodev.fetch2.Download
import com.tonyodev.fetch2.Error
import com.tonyodev.fetch2.Status
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadActionTest {
    @Test
    fun `waiting network exposes retry and never cancel`() {
        val state = DownloadState("plex:125635", DownloadStatus.WAITING_NETWORK)

        assertEquals(DownloadPrimaryAction.RETRY, DownloadActionProjection.forState(state))
    }

    @Test
    fun `downloading retains cancel semantics`() {
        assertEquals(
            DownloadPrimaryAction.CANCEL,
            DownloadActionProjection.forState(DownloadState("plex:1", DownloadStatus.DOWNLOADING)),
        )
    }

    @Test
    fun `paused and failed states use retry semantics`() {
        assertEquals(
            DownloadPrimaryAction.RETRY,
            DownloadActionProjection.forState(DownloadState("plex:1", DownloadStatus.PAUSED)),
        )
        assertEquals(
            DownloadPrimaryAction.RETRY,
            DownloadActionProjection.forState(DownloadState("plex:1", DownloadStatus.FAILED)),
        )
    }

    @Test
    fun `repairable exposes retry and repairing exposes cancel`() {
        assertEquals(
            DownloadPrimaryAction.RETRY,
            DownloadActionProjection.forState(DownloadState("plex:1", DownloadStatus.REPAIRABLE)),
        )
        assertEquals(
            DownloadPrimaryAction.CANCEL,
            DownloadActionProjection.forState(DownloadState("plex:1", DownloadStatus.REPAIRING)),
        )
    }

    @Test
    fun `completed state remains unaffected`() {
        val state = DownloadState("plex:1", DownloadStatus.COMPLETED, progressPercent = 100)

        assertEquals(DownloadPrimaryAction.REMOVE, DownloadActionProjection.forState(state, bookCached = true))
        assertEquals(DownloadPrimaryAction.NONE, DownloadActionProjection.forState(state, bookCached = false))
    }

    @Test
    fun `context menu exposes the state-specific download action`() {
        assertEquals(
            DownloadMenuAction.DOWNLOAD,
            DownloadMenuActionProjection.forState(null),
        )
        assertEquals(
            DownloadMenuAction.REMOVE_DOWNLOAD,
            DownloadMenuActionProjection.forState(DownloadState("plex:1", DownloadStatus.COMPLETED)),
        )
        assertEquals(
            DownloadMenuAction.PAUSE_DOWNLOAD,
            DownloadMenuActionProjection.forState(DownloadState("plex:1", DownloadStatus.DOWNLOADING)),
        )
        assertEquals(
            DownloadMenuAction.RESUME_DOWNLOAD,
            DownloadMenuActionProjection.forState(DownloadState("plex:1", DownloadStatus.PAUSED)),
        )
        assertEquals(
            DownloadMenuAction.REPAIR_DOWNLOAD,
            DownloadMenuActionProjection.forState(DownloadState("plex:1", DownloadStatus.REPAIRABLE)),
        )
        assertEquals(
            DownloadMenuAction.REPAIR_DOWNLOAD,
            DownloadMenuActionProjection.forState(DownloadState("plex:1", DownloadStatus.FAILED)),
        )
    }

    @Test
    fun `waiting and active states expose pause or resume plus cancel`() {
        assertEquals(
            listOf(DownloadMenuAction.PAUSE_DOWNLOAD, DownloadMenuAction.CANCEL_DOWNLOAD),
            DownloadMenuActionProjection.actionsForState(DownloadState("plex:1", DownloadStatus.WAITING_NETWORK)),
        )
        assertEquals(
            listOf(DownloadMenuAction.RESUME_DOWNLOAD, DownloadMenuAction.CANCEL_DOWNLOAD),
            DownloadMenuActionProjection.actionsForState(DownloadState("plex:1", DownloadStatus.PAUSED)),
        )
        assertEquals(
            listOf(DownloadMenuAction.PAUSE_DOWNLOAD, DownloadMenuAction.CANCEL_DOWNLOAD),
            DownloadMenuActionProjection.actionsForState(DownloadState("plex:1", DownloadStatus.QUEUED)),
        )
    }

    @Test
    fun `incomplete state exposes repair and cancel`() {
        assertEquals(
            listOf(DownloadMenuAction.REPAIR_DOWNLOAD, DownloadMenuAction.CANCEL_DOWNLOAD),
            DownloadMenuActionProjection.actionsForState(DownloadState("plex:1", DownloadStatus.REPAIRABLE)),
        )
    }

    @Test
    fun `unknown state is never presented as remove download`() {
        assertEquals(
            DownloadMenuAction.DOWNLOAD,
            DownloadMenuActionProjection.forState(DownloadState("plex:1", DownloadStatus.CANCELLED)),
        )
    }

    @Test
    fun `resumable paused Fetch record resumes its group`() {
        assertEquals(
            FetchRetryOperation.RESUME_GROUP,
            DownloadRetryPlanner.plan(listOf(download(Status.PAUSED))),
        )
    }

    @Test
    fun `queued Fetch record is resumed rather than reconstructed`() {
        assertEquals(
            FetchRetryOperation.RESUME_GROUP,
            DownloadRetryPlanner.plan(listOf(download(Status.QUEUED))),
        )
    }

    @Test
    fun `recoverable failed Fetch record is retried`() {
        assertEquals(
            FetchRetryOperation.RETRY_GROUP,
            DownloadRetryPlanner.plan(listOf(download(Status.FAILED, Error.CONNECTION_TIMED_OUT))),
        )
    }

    @Test
    fun `missing Fetch record reconstructs the group`() {
        assertEquals(FetchRetryOperation.RECONSTRUCT_GROUP, DownloadRetryPlanner.plan(emptyList()))
    }

    @Test
    fun `completed Fetch record is reconciled instead of enqueued again`() {
        assertEquals(
            FetchRetryOperation.RECONCILE_COMPLETION,
            DownloadRetryPlanner.plan(listOf(download(Status.COMPLETED))),
        )
    }

    @Test
    fun `active Fetch record is not duplicated`() {
        assertEquals(
            FetchRetryOperation.NO_OP,
            DownloadRetryPlanner.plan(listOf(download(Status.DOWNLOADING))),
        )
    }

    @Test
    fun `retry dispatch becomes active when Fetch starts a transfer`() {
        assertEquals(
            FetchRetryDispatchAction.ACTIVE,
            DownloadRetryDispatchPlanner.plan(
                groupDownloads = listOf(download(Status.DOWNLOADING)),
                allDownloads = listOf(download(Status.DOWNLOADING)),
                concurrentLimit = 3,
                fetchClosed = false,
            ),
        )
    }

    @Test
    fun `queued retry waits for genuine capacity instead of reconstructing`() {
        val active = listOf(download(Status.DOWNLOADING, id = 1), download(Status.DOWNLOADING, id = 2))

        assertEquals(
            FetchRetryDispatchAction.WAITING_FOR_CAPACITY,
            DownloadRetryDispatchPlanner.plan(
                groupDownloads = listOf(download(Status.QUEUED, id = 3)),
                allDownloads = active + download(Status.QUEUED, id = 3),
                concurrentLimit = 2,
                fetchClosed = false,
            ),
        )
    }

    @Test
    fun `queued retry with free capacity is eligible for one stale-group reconstruction`() {
        assertEquals(
            FetchRetryDispatchAction.RECONSTRUCT,
            DownloadRetryDispatchPlanner.plan(
                groupDownloads = listOf(download(Status.QUEUED)),
                allDownloads = listOf(download(Status.QUEUED)),
                concurrentLimit = 3,
                fetchClosed = false,
            ),
        )
    }

    @Test
    fun `closed Fetch never triggers reconstruction`() {
        assertEquals(
            FetchRetryDispatchAction.FETCH_CLOSED,
            DownloadRetryDispatchPlanner.plan(
                groupDownloads = listOf(download(Status.QUEUED)),
                allDownloads = emptyList(),
                concurrentLimit = 3,
                fetchClosed = true,
            ),
        )
    }

    @Test
    fun `repeated retry taps are gated until the first decision finishes`() {
        val gate = DownloadRetryGate()

        assertEquals(true, gate.begin("plex:125635"))
        assertEquals(false, gate.begin("plex:125635"))
        gate.finish("plex:125635")
        assertEquals(true, gate.begin("plex:125635"))
    }

    private fun download(
        status: Status,
        error: Error = Error.NONE,
        id: Int = 0,
    ): Download {
        val result = mockk<Download>()
        every { result.id } returns id
        every { result.status } returns status
        every { result.error } returns error
        return result
    }
}
