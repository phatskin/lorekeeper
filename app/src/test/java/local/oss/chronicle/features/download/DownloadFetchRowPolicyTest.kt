package local.oss.chronicle.features.download

import com.tonyodev.fetch2.Status
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadFetchRowPolicyTest {
    @Test
    fun `active and queued rows remain owned by Fetch`() {
        assertTrue(DownloadFetchRowPolicy.isSchedulerOwned(Status.DOWNLOADING))
        assertTrue(DownloadFetchRowPolicy.isSchedulerOwned(Status.QUEUED))
        assertTrue(DownloadFetchRowPolicy.isSchedulerOwned(Status.ADDED))
        assertTrue(DownloadFetchRowPolicy.isSchedulerOwned(Status.NONE))
        assertFalse(DownloadFetchRowPolicy.isSchedulerOwned(Status.PAUSED))
    }

    @Test
    fun `only an intentional removed group is ignored by completion handling`() {
        assertTrue(DownloadFetchRowPolicy.isIntentionalRemovalOnly(listOf(Status.REMOVED, Status.DELETED)))
        assertTrue(DownloadFetchRowPolicy.isIntentionalRemovalOnly(listOf(Status.CANCELLED, Status.CANCELLED)))
        assertFalse(DownloadFetchRowPolicy.isIntentionalRemovalOnly(listOf(Status.REMOVED, Status.COMPLETED)))
        assertFalse(DownloadFetchRowPolicy.isIntentionalRemovalOnly(emptyList()))
    }
}
