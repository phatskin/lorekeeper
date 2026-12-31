package local.oss.chronicle.features.player

import local.oss.chronicle.data.local.ProgressSyncStateEntity
import local.oss.chronicle.data.sources.plex.ProgressSyncRequestState
import local.oss.chronicle.data.sources.plex.model.PlexOffsetProvenance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DurableProgressReconciliationPolicyTest {
    @Test
    fun `no baseline never invents a trusted synchronization decision`() {
        val result = decide(state = null, local = 500_000L, remote = 0L, provenance = PlexOffsetProvenance.EXPLICIT_ZERO)

        assertEquals(DurableProgressDecision.NO_BASELINE, result.decision)
        assertFalse(result.requiresUserChoice)
    }

    @Test
    fun `local-only change preserves intentional rewind without conflict`() {
        val result = decide(state = baseline(500_000L), local = 200_000L, remote = 500_000L)

        assertEquals(DurableProgressDecision.LOCAL_ONLY, result.decision)
        assertFalse(result.requiresUserChoice)
        assertEquals(null, result.automaticSource)
    }

    @Test
    fun `remote-only change can be imported without a dialogue`() {
        val result = decide(state = baseline(500_000L), local = 500_000L, remote = 700_000L)

        assertEquals(DurableProgressDecision.REMOTE_ONLY, result.decision)
        assertEquals(ProgressCandidateSource.PLEX, result.automaticSource)
        assertFalse(result.requiresUserChoice)
    }

    @Test
    fun `independent changes remain a genuine conflict`() {
        val result = decide(state = baseline(500_000L), local = 650_000L, remote = 900_000L)

        assertEquals(DurableProgressDecision.INDEPENDENT_CONFLICT, result.decision)
        assertTrue(result.requiresUserChoice)
    }

    @Test
    fun `matching pending intent is not classified as remote activity`() {
        val result = decide(
            state = baseline(500_000L).copy(
                intentRevision = 11L,
                pendingIntentRevision = 11L,
                pendingPositionMs = 700_000L,
                requestState = ProgressSyncRequestState.ACKNOWLEDGED,
            ),
            local = 700_000L,
            remote = 700_000L,
        )

        assertEquals(DurableProgressDecision.OWN_WRITE_OBSERVED, result.decision)
        assertFalse(result.requiresUserChoice)
    }

    @Test
    fun `explicit zero is remote activity when baseline and local are unchanged`() {
        val result = decide(state = baseline(500_000L), local = 500_000L, remote = 0L, provenance = PlexOffsetProvenance.EXPLICIT_ZERO)

        assertEquals(DurableProgressDecision.REMOTE_ONLY, result.decision)
        assertEquals(ProgressCandidateSource.PLEX, result.automaticSource)
    }

    @Test
    fun `missing and invalid offsets are deferred`() {
        listOf(PlexOffsetProvenance.MISSING, PlexOffsetProvenance.INVALID).forEach { provenance ->
            val result = decide(state = baseline(500_000L), local = 500_000L, remote = null, provenance = provenance)
            assertEquals(
                DurableProgressDecision.valueOf("REMOTE_${provenance.name}"),
                result.decision,
            )
            assertFalse(result.requiresUserChoice)
        }
    }

    @Test
    fun `failed synchronization suppresses conflict dialogue`() {
        val result = decide(
            state = baseline(500_000L).copy(requestState = ProgressSyncRequestState.FAILED),
            local = 700_000L,
            remote = 900_000L,
        )

        assertEquals(DurableProgressDecision.LOCAL_SYNC_FAILED, result.decision)
        assertFalse(result.requiresUserChoice)
    }

    private fun decide(
        state: ProgressSyncStateEntity?,
        local: Long,
        remote: Long?,
        provenance: PlexOffsetProvenance = PlexOffsetProvenance.PRESENT,
    ) = DurableProgressReconciliationPolicy.decide(
        state = state,
        localPositionMs = local,
        localActivityAtMs = 20_000L,
        remotePositionMs = remote,
        remoteActivityAtMs = 21_000L,
        remoteProvenance = provenance,
    )

    private fun baseline(positionMs: Long) =
        ProgressSyncStateEntity(
            syncKey = "plex|server|account|library|track",
            serverId = "server",
            accountId = "account",
            libraryId = "library",
            bookId = "book",
            trackId = "track",
            localPositionMs = positionMs,
            localActivityAtMs = 10_000L,
            intentRevision = 10L,
            lastVerifiedPositionMs = positionMs,
            lastVerifiedAtMs = 10_000L,
            lastVerifiedIntentRevision = 10L,
            requestState = ProgressSyncRequestState.VERIFIED,
        )
}
