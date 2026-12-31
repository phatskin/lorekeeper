package local.oss.chronicle.features.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DownloadReconciliationDecisionTest {
    @Test
    fun `valid local tracks clear stale repairable state`() {
        assertEquals(
            DownloadStatus.COMPLETED,
            DownloadReconciliationDecision.decide(true, true, true, DownloadStatus.REPAIRABLE),
        )
    }

    @Test
    fun `missing local track remains repairable when cached evidence exists`() {
        assertEquals(
            DownloadStatus.REPAIRABLE,
            DownloadReconciliationDecision.decide(true, false, true, DownloadStatus.COMPLETED),
        )
    }

    @Test
    fun `unknown book state is not fabricated without track evidence`() {
        assertNull(DownloadReconciliationDecision.decide(true, false, false, null))
    }
}
