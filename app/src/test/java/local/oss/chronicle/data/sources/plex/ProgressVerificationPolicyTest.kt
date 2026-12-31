package local.oss.chronicle.data.sources.plex

import local.oss.chronicle.data.sources.plex.model.PlexOffsetProvenance
import org.junit.Assert.assertEquals
import org.junit.Test

class ProgressVerificationPolicyTest {
    @Test
    fun `matching explicit zero is verified as a real zero`() {
        val result =
            ProgressVerificationPolicy.evaluate(
                expectedPositionMs = 0L,
                observedPositionMs = 0L,
                observedProvenance = PlexOffsetProvenance.EXPLICIT_ZERO,
                attempts = 1,
            )

        assertEquals(ProgressVerificationStatus.MATCHED, result.status)
    }

    @Test
    fun `different present offset is a mismatch`() {
        val result =
            ProgressVerificationPolicy.evaluate(
                expectedPositionMs = 100_000L,
                observedPositionMs = 0L,
                observedProvenance = PlexOffsetProvenance.EXPLICIT_ZERO,
                attempts = 3,
            )

        assertEquals(ProgressVerificationStatus.MISMATCH, result.status)
    }

    @Test
    fun `missing offset is unavailable rather than zero`() {
        val result =
            ProgressVerificationPolicy.evaluate(
                expectedPositionMs = 100_000L,
                observedPositionMs = null,
                observedProvenance = PlexOffsetProvenance.MISSING,
                attempts = 3,
            )

        assertEquals(ProgressVerificationStatus.UNAVAILABLE, result.status)
    }
}
