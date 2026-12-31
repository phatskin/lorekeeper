package local.oss.chronicle.features.download

import com.tonyodev.fetch2.Status
import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadDispatchPlannerTest {
    @Test
    fun `online idle queue is eligible immediately`() {
        assertEquals(
            DownloadDispatchAction.ELIGIBLE,
            DownloadDispatchPlanner.plan(
                groupStatuses = listOf(Status.QUEUED),
                activeCount = 0,
                concurrentLimit = 3,
                networkUsable = true,
                fetchClosed = false,
            ),
        )
    }

    @Test
    fun `offline queue remains waiting`() {
        assertEquals(
            DownloadDispatchAction.WAITING_NETWORK,
            DownloadDispatchPlanner.plan(listOf(Status.QUEUED), 0, 3, false, false),
        )
    }

    @Test
    fun `capacity keeps a legitimate queue queued`() {
        assertEquals(
            DownloadDispatchAction.WAITING_FOR_CAPACITY,
            DownloadDispatchPlanner.plan(listOf(Status.QUEUED), 3, 3, true, false),
        )
    }

    @Test
    fun `active group is not kicked twice`() {
        assertEquals(
            DownloadDispatchAction.ALREADY_ACTIVE,
            DownloadDispatchPlanner.plan(listOf(Status.DOWNLOADING), 1, 3, true, false),
        )
    }

    @Test
    fun `closed fetch is never kicked`() {
        assertEquals(
            DownloadDispatchAction.FETCH_CLOSED,
            DownloadDispatchPlanner.plan(listOf(Status.QUEUED), 0, 3, true, true),
        )
    }
}
