package local.oss.chronicle.features.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import local.oss.chronicle.data.model.MediaItemTrack
import local.oss.chronicle.data.model.getTrackStartTime
import local.oss.chronicle.data.sources.plex.model.PlexOffsetProvenance

class ProgressIntegrityPolicyTest {
    @Test
    fun `newer local and further local receives both badges`() {
        val result = reconcile(local(position = 500_000L, savedAt = 20_000L), remote(position = 300_000L, savedAt = 10_000L))

        assertTrue(ProgressBadge.MOST_RECENT in result.local.badges)
        assertTrue(ProgressBadge.FURTHEST_PROGRESS in result.local.badges)
        assertTrue(ProgressBadge.RECOMMENDED in result.local.badges)
        assertEquals(ProgressCandidateSource.LOCAL_DEVICE, result.recommendedSource)
    }

    @Test
    fun `newer local and further Plex keeps badges separate`() {
        val result = reconcile(local(position = 300_000L, savedAt = 20_000L), remote(position = 500_000L, savedAt = 10_000L))

        assertTrue(ProgressBadge.MOST_RECENT in result.local.badges)
        assertFalse(ProgressBadge.FURTHEST_PROGRESS in result.local.badges)
        assertTrue(ProgressBadge.FURTHEST_PROGRESS in result.remote.badges)
        assertNull(result.recommendedSource)
    }

    @Test
    fun `newer Plex and further local keeps badges separate`() {
        val result = reconcile(local(position = 500_000L, savedAt = 10_000L), remote(position = 300_000L, savedAt = 20_000L))

        assertTrue(ProgressBadge.FURTHEST_PROGRESS in result.local.badges)
        assertTrue(ProgressBadge.MOST_RECENT in result.remote.badges)
        assertFalse(ProgressBadge.FURTHEST_PROGRESS in result.remote.badges)
        assertNull(result.recommendedSource)
    }

    @Test
    fun `newer Plex and further Plex receives both badges`() {
        val result = reconcile(local(position = 300_000L, savedAt = 10_000L), remote(position = 500_000L, savedAt = 20_000L))

        assertTrue(ProgressBadge.MOST_RECENT in result.remote.badges)
        assertTrue(ProgressBadge.FURTHEST_PROGRESS in result.remote.badges)
        assertTrue(ProgressBadge.RECOMMENDED in result.remote.badges)
        assertEquals(ProgressCandidateSource.PLEX, result.recommendedSource)
    }

    @Test
    fun `equivalent positions do not receive furthest badge`() {
        val result = reconcile(local(position = 500_000L, savedAt = 20_000L), remote(position = 495_000L, savedAt = 10_000L))

        assertEquals(ProgressReconciliationResult.EQUIVALENT, result.result)
        assertEquals(ProgressCandidateSource.LOCAL_DEVICE, result.automaticSource)
        assertFalse(ProgressBadge.FURTHEST_PROGRESS in result.local.badges)
        assertFalse(ProgressBadge.FURTHEST_PROGRESS in result.remote.badges)
        assertFalse(result.requiresUserChoice)
    }

    @Test
    fun `positions at or below two minute tolerance resolve without a conflict`() {
        listOf(0L, 30_000L, 119_000L, 120_000L).forEach { differenceMs ->
            val result = reconcile(
                local(position = 500_000L, savedAt = 10_000L),
                remote(position = 500_000L + differenceMs, savedAt = 20_000L),
            )

            assertEquals("difference=$differenceMs", ProgressReconciliationResult.EQUIVALENT, result.result)
            assertFalse("difference=$differenceMs", result.requiresUserChoice)
            assertEquals("difference=$differenceMs", ProgressCandidateSource.PLEX, result.automaticSource)
        }
    }

    @Test
    fun `position just beyond tolerance remains an unresolved conflict`() {
        val result = reconcile(
            local(position = 500_000L, savedAt = 10_000L),
            remote(position = 621_000L, savedAt = 20_000L),
        )

        assertEquals(ProgressReconciliationResult.REMOTE_NEWER, result.result)
        assertTrue(result.requiresUserChoice)
        assertNull(result.automaticSource)
    }

    @Test
    fun `equal or unavailable timestamps use deterministic local fallback`() {
        val equalTimestamp = reconcile(
            local(position = 500_000L, savedAt = 20_000L),
            remote(position = 550_000L, savedAt = 20_000L),
        )
        val unavailableTimestamp = reconcile(
            local(position = 500_000L, savedAt = null),
            remote(position = 550_000L, savedAt = null),
        )

        assertEquals(ProgressCandidateSource.LOCAL_DEVICE, equalTimestamp.automaticSource)
        assertEquals(ProgressCandidateSource.LOCAL_DEVICE, unavailableTimestamp.automaticSource)
        assertFalse(equalTimestamp.requiresUserChoice)
        assertFalse(unavailableTimestamp.requiresUserChoice)
    }

    @Test
    fun `newer local rewind remains the local authority outside tolerance`() {
        val result = reconcile(
            local(position = 300_000L, savedAt = 20_000L),
            remote(position = 500_000L, savedAt = 10_000L),
        )

        assertEquals(ProgressReconciliationResult.LOCAL_NEWER, result.result)
        assertFalse(result.requiresUserChoice)
        assertNull(result.automaticSource)
    }

    @Test
    fun `completed positions within tolerance still prefer the reliable update`() {
        val result = reconcile(
            local(position = 1_000_000L, savedAt = 10_000L).copy(totalDurationMs = 1_000_000L),
            remote(position = 940_000L, savedAt = 20_000L).copy(totalDurationMs = 1_000_000L),
        )

        assertEquals(ProgressReconciliationResult.EQUIVALENT, result.result)
        assertEquals(ProgressCandidateSource.PLEX, result.automaticSource)
        assertFalse(result.requiresUserChoice)
    }

    @Test
    fun `unreliable Plex timestamp does not claim most recent`() {
        val result = reconcile(local(position = 500_000L, savedAt = 20_000L), remote(position = 300_000L, savedAt = null))

        assertFalse(ProgressBadge.MOST_RECENT in result.local.badges)
        assertFalse(ProgressBadge.MOST_RECENT in result.remote.badges)
        assertEquals(ProgressReconciliationResult.AMBIGUOUS_CONFLICT, result.result)
    }

    @Test
    fun `retrieval time is never used as Plex save time`() {
        val fetchedAt = 99_000L
        val remote = remote(position = 300_000L, savedAt = null)
        val result = ProgressIntegrityPolicy.reconcile(
            local(position = 500_000L, savedAt = 20_000L),
            remote.copy(updatedAtMs = null),
        )

        assertEquals(null, result.remote.candidate.updatedAtMs)
        assertFalse(ProgressBadge.MOST_RECENT in result.remote.badges)
        assertTrue("save time unavailable" in result.remote.accessibilityDescription)
        assertEquals(ProgressReconciliationResult.AMBIGUOUS_CONFLICT, result.result)
        assertTrue(fetchedAt > 0L) // Documents that a fetch clock is intentionally not an input.
    }

    @Test
    fun `backward device seek can be most recent while less progressed`() {
        val result = reconcile(local(position = 200_000L, savedAt = 20_000L), remote(position = 400_000L, savedAt = 10_000L))

        assertTrue(ProgressBadge.MOST_RECENT in result.local.badges)
        assertTrue(ProgressBadge.FURTHEST_PROGRESS in result.remote.badges)
        assertNull(result.recommendedSource)
    }

    @Test
    fun `recommended is emitted only when one candidate is both signals`() {
        val localOnly = reconcile(local(position = 500_000L, savedAt = 20_000L), remote(position = 300_000L, savedAt = 10_000L))
        val recencyOnly = reconcile(local(position = 300_000L, savedAt = 20_000L), remote(position = 500_000L, savedAt = 10_000L))

        assertEquals(ProgressCandidateSource.LOCAL_DEVICE, localOnly.recommendedSource)
        assertNull(recencyOnly.recommendedSource)
    }

    @Test
    fun `accessibility exposes badges without color`() {
        val result = reconcile(local(position = 500_000L, savedAt = 20_000L), remote(position = 300_000L, savedAt = 10_000L))

        assertTrue("MOST RECENT" in result.local.accessibilityDescription)
        assertTrue("FURTHEST PROGRESS" in result.local.accessibilityDescription)
        assertTrue("RECOMMENDED" in result.local.accessibilityDescription)
    }

    @Test
    fun `untrusted remote zero is rejected when local is meaningful`() {
        val result = reconcile(local(position = 500_000L, savedAt = 20_000L), remote(position = 0L, savedAt = null))

        assertEquals(ProgressReconciliationResult.REMOTE_ZERO_REJECTED, result.result)
        assertFalse(result.requiresUserChoice)
        assertFalse(ProgressBadge.FURTHEST_PROGRESS in result.remote.badges)
    }

    @Test
    fun `missing remote offset is not a competing zero candidate`() {
        val result = reconcile(
            local(position = 500_000L, savedAt = 20_000L),
            remote(position = 0L, savedAt = null).copy(
                remoteOffsetProvenance = PlexOffsetProvenance.MISSING,
            ),
        )

        assertEquals(ProgressReconciliationResult.REMOTE_OFFSET_UNAVAILABLE, result.result)
        assertFalse(result.requiresUserChoice)
        assertNull(result.automaticSource)
    }

    @Test
    fun `explicit remote zero remains acceptable when local is also at zero`() {
        val result = reconcile(
            local(position = 0L, savedAt = null),
            remote(position = 0L, savedAt = 20_000L).copy(
                remoteOffsetProvenance = PlexOffsetProvenance.EXPLICIT_ZERO,
            ),
        )

        assertEquals(ProgressReconciliationResult.EQUIVALENT, result.result)
    }

    @Test
    fun `short but meaningful local position still rejects an untrusted remote zero`() {
        val result = reconcile(local(position = 30_000L, savedAt = 20_000L), remote(position = 0L, savedAt = null))

        assertEquals(ProgressReconciliationResult.REMOTE_ZERO_REJECTED, result.result)
        assertFalse(result.requiresUserChoice)
    }

    @Test
    fun `physical oversized local candidate is rejected instead of becoming a conflict`() {
        val result = ProgressIntegrityPolicy.reconcile(
            local(position = 8_205_483_992L, savedAt = 20_000L).copy(totalDurationMs = 40_000_000L),
            remote(position = 28_999_482L, savedAt = 10_000L).copy(totalDurationMs = 40_000_000L),
        )

        assertEquals(ProgressReconciliationResult.INVALID_CANDIDATE_REJECTED, result.result)
        assertFalse(result.requiresUserChoice)
        assertFalse(ProgressBadge.FURTHEST_PROGRESS in result.local.badges)
        assertFalse(ProgressBadge.FURTHEST_PROGRESS in result.remote.badges)
    }

    @Test
    fun `book-relative offset excludes tracks from other books`() {
        val priorBook = MediaItemTrack(
            id = "plex:prior-track",
            parentKey = "plex:prior-book",
            index = 0,
            duration = 8_176_484_510L,
        )
        val targetBookTrack = MediaItemTrack(
            id = "plex:target-track",
            parentKey = "plex:target-book",
            index = 0,
            duration = 40_000_000L,
            progress = 28_999_482L,
        )
        val allLibraryTracks = listOf(priorBook, targetBookTrack).sorted()
        val targetBookTracks = allLibraryTracks.filter { it.parentKey == targetBookTrack.parentKey }

        assertEquals(8_205_483_992L, allLibraryTracks.getTrackStartTime(targetBookTrack) + targetBookTrack.progress)
        assertEquals(28_999_482L, targetBookTracks.getTrackStartTime(targetBookTrack) + targetBookTrack.progress)
    }

    @Test
    fun `older asynchronous remote write is rejected by timestamp policy`() {
        assertFalse(
            ProgressWritePolicy.accepts(
                currentUpdatedAtMs = 8 * 60 * 60 * 1_000L,
                incomingUpdatedAtMs = 7 * 60 * 60 * 1_000L,
                reason = ProgressWriteReason.REMOTE_REFRESH,
            ),
        )
        assertTrue(
            ProgressWritePolicy.accepts(
                currentUpdatedAtMs = 8 * 60 * 60 * 1_000L,
                incomingUpdatedAtMs = 1L,
                reason = ProgressWriteReason.EXPLICIT_RESTART,
            ),
        )
    }

    @Test
    fun `write policy accepts zero but rejects unresolved and out of range positions`() {
        val validZero = ProgressWritePolicy.validate(
            expectedTrackId = "plex:track-1",
            trackId = "plex:track-1",
            bookId = "plex:book-1",
            trackPositionMs = 0L,
            trackDurationMs = 100_000L,
            bookPositionMs = 0L,
            bookDurationMs = 100_000L,
            provenance = ProgressPositionProvenance.EXPLICIT_USER_NAVIGATION,
        )
        val invalid = ProgressWritePolicy.validate(
            expectedTrackId = "plex:track-1",
            trackId = "plex:track-1",
            bookId = "plex:book-1",
            trackPositionMs = 101_001L,
            trackDurationMs = 100_000L,
            bookPositionMs = 101_001L,
            bookDurationMs = 100_000L,
        )

        assertTrue(validZero.accepted)
        assertFalse(invalid.accepted)
    }

    @Test
    fun `cancelling a conflict keeps both candidates unresolved`() {
        val reconciliation = reconcile(local(position = 300_000L, savedAt = null), remote(position = 800_000L, savedAt = null))
        val store = ProgressConflictStore()
        val conflict = ProgressConflict("book:track", reconciliation)
        store.publishIfNeeded(conflict)

        store.cancel("book:track")
        store.publishIfNeeded(conflict)

        assertEquals(reconciliation, store.active.value?.reconciliation)
    }

    @Test
    fun `multi track offsets are compared as absolute book positions`() {
        val tracks = listOf(
            MediaItemTrack(id = "plex:one", parentKey = "plex:book", index = 0, duration = 100_000L),
            MediaItemTrack(id = "plex:two", parentKey = "plex:book", index = 1, duration = 100_000L, progress = 5_000L),
        ).sorted()
        val current = tracks[1]
        val localOverall = tracks.getTrackStartTime(current) + current.progress
        val remoteOverall = localOverall + 120_000L

        val result = reconcile(
            local(position = localOverall, savedAt = 10_000L).copy(trackId = current.id, logicalId = current.id),
            remote(position = remoteOverall, savedAt = 20_000L).copy(trackId = current.id, logicalId = current.id),
        )

        assertEquals(ProgressReconciliationResult.EQUIVALENT, result.result)
        assertEquals(ProgressCandidateSource.PLEX, result.automaticSource)
    }

    @Test
    fun `equivalent reconciliation retracts a previously active conflict`() {
        val store = ProgressConflictStore()
        val conflict = ProgressConflict(
            "book:track",
            reconcile(local(position = 300_000L, savedAt = null), remote(position = 800_000L, savedAt = null)),
        )
        store.publishIfNeeded(conflict)

        store.retractIfObsolete(conflict.id, ProgressReconciliationResult.EQUIVALENT)

        assertNull(store.active.value)
    }

    @Test
    fun `resolving a conflict suppresses the same stale fingerprint`() {
        val store = ProgressConflictStore()
        val conflict = ProgressConflict(
            "book:track",
            reconcile(local(position = 300_000L, savedAt = null), remote(position = 800_000L, savedAt = null)),
        )
        store.publishIfNeeded(conflict)
        store.resolved(conflict.id, ProgressConflictChoice.LOCAL)
        store.publishIfNeeded(conflict)

        assertNull(store.active.value)
    }

    @Test
    fun `a changed candidate fingerprint can create a new conflict`() {
        val store = ProgressConflictStore()
        val first = ProgressConflict(
            "book:track",
            reconcile(local(position = 300_000L, savedAt = null), remote(position = 800_000L, savedAt = null)),
        )
        store.publishIfNeeded(first)
        store.resolved(first.id, ProgressConflictChoice.LOCAL)

        val changed = first.copy(
            reconciliation = reconcile(
                local(position = 300_000L, savedAt = null),
                remote(position = 900_000L, savedAt = null),
            ),
        )
        store.publishIfNeeded(changed)

        assertEquals(changed, store.active.value)
    }

    @Test
    fun `local resolution suppresses unchanged remote candidate after local timestamp changes`() {
        val store = ProgressConflictStore()
        val first = ProgressConflict(
            "book:track",
            reconcile(local(position = 300_000L, savedAt = 10_000L), remote(position = 800_000L, savedAt = 20_000L)),
        )
        store.publishIfNeeded(first)
        store.resolved(first.id, ProgressConflictChoice.LOCAL)

        val localWrite = ProgressConflict(
            first.id,
            reconcile(local(position = 300_000L, savedAt = 30_000L), remote(position = 800_000L, savedAt = 20_000L)),
        )
        store.publishIfNeeded(localWrite)

        assertNull(store.active.value)
    }

    private fun reconcile(
        local: ProgressCandidate,
        remote: ProgressCandidate,
    ) = ProgressIntegrityPolicy.reconcile(local, remote)

    private fun local(
        position: Long,
        savedAt: Long?,
    ) = candidate(ProgressCandidateSource.LOCAL_DEVICE, position, savedAt)

    private fun remote(
        position: Long,
        savedAt: Long?,
    ) = candidate(ProgressCandidateSource.PLEX, position, savedAt)

    private fun candidate(
        source: ProgressCandidateSource,
        position: Long,
        savedAt: Long?,
    ) = ProgressCandidate(
        logicalId = "plex:track-1",
        bookId = "plex:book-1",
        trackId = "plex:track-1",
        source = source,
        trackPositionMs = position,
        overallPositionMs = position,
        durationMs = 1_000_000L,
        updatedAtMs = savedAt,
        timestampQuality = if (savedAt == null) ProgressTimestampQuality.UNAVAILABLE else ProgressTimestampQuality.TRUSTED,
        chapterTitle = "Chapter 1",
        chapterIndex = 0,
        chapterRelativePositionMs = position,
        totalDurationMs = 1_000_000L,
    )
}
