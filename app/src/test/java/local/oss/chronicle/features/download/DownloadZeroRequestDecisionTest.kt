package local.oss.chronicle.features.download

import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadZeroRequestDecisionTest {
    @Test
    fun `all required tracks valid reconciles to complete before network state`() {
        assertEquals(
            DownloadZeroRequestOutcome.COMPLETE,
            DownloadZeroRequestDecision.decide(
                requiredTrackCount = 3,
                validTrackCount = 3,
                waitingForNetwork = true,
                metadataAvailable = true,
                repairing = true,
            ),
        )
    }

    @Test
    fun `repair with missing track remains repairable`() {
        assertEquals(
            DownloadZeroRequestOutcome.REPAIRABLE,
            DownloadZeroRequestDecision.decide(
                requiredTrackCount = 3,
                validTrackCount = 2,
                waitingForNetwork = false,
                metadataAvailable = true,
                repairing = true,
            ),
        )
    }

    @Test
    fun `missing track with unavailable connection waits for network`() {
        assertEquals(
            DownloadZeroRequestOutcome.WAITING_NETWORK,
            DownloadZeroRequestDecision.decide(
                requiredTrackCount = 3,
                validTrackCount = 2,
                waitingForNetwork = true,
                metadataAvailable = true,
                repairing = false,
            ),
        )
    }

    @Test
    fun `missing metadata fails instead of claiming repairable`() {
        assertEquals(
            DownloadZeroRequestOutcome.FAILED,
            DownloadZeroRequestDecision.decide(
                requiredTrackCount = 0,
                validTrackCount = 0,
                waitingForNetwork = false,
                metadataAvailable = false,
                repairing = true,
            ),
        )
    }
}
