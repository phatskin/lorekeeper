package local.oss.chronicle.features.download

import com.tonyodev.fetch2.Status
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadRecoveryIntentDecisionTest {
    @Test
    fun `removed fetch rows retain recovery intent when verification is incomplete`() {
        assertTrue(
            DownloadRecoveryIntentDecision.retainAfterFetchFinished(
                fetchStatuses = listOf(Status.REMOVED),
                finalStatus = DownloadStatus.REPAIRABLE,
            ),
        )
    }

    @Test
    fun `invalid completed files remain explicit repair instead of auto retrying`() {
        assertFalse(
            DownloadRecoveryIntentDecision.retainAfterFetchFinished(
                fetchStatuses = listOf(Status.COMPLETED),
                finalStatus = DownloadStatus.REPAIRABLE,
            ),
        )
    }

    @Test
    fun `recoverable network failure retains recovery intent`() {
        assertTrue(
            DownloadRecoveryIntentDecision.retainAfterFetchFinished(
                fetchStatuses = listOf(Status.FAILED),
                finalStatus = DownloadStatus.WAITING_NETWORK,
            ),
        )
    }
}
