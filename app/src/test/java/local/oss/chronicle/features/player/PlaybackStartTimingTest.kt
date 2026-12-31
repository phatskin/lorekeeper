package local.oss.chronicle.features.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackStartTimingTest {
    @Test
    fun `startup classification is deterministic for resume reprepare reconstruction and selection`() {
        val base = PlaybackStartClassificationInput(
            playerHasMedia = true,
            requestedMediaMatchesCurrent = true,
            playerIsPrepared = true,
            rebuildsMediaSource = false,
            restoredFromDurableState = false,
        )
        assertEquals(PlaybackStartClassification.RESUME_EXISTING_PLAYER, classifyPlaybackStart(base))
        assertEquals(
            PlaybackStartClassification.REPREPARE_EXISTING_PLAYER,
            classifyPlaybackStart(base.copy(rebuildsMediaSource = true)),
        )
        assertEquals(
            PlaybackStartClassification.NEW_MEDIA_SELECTION,
            classifyPlaybackStart(base.copy(requestedMediaMatchesCurrent = false)),
        )
        assertEquals(
            PlaybackStartClassification.RECONSTRUCT_PLAYBACK,
            classifyPlaybackStart(base.copy(playerHasMedia = false, restoredFromDurableState = true)),
        )
    }

    @Test
    fun `local startup milestones are ordered and identifiers are safe`() {
        var elapsedMs = 0L
        val events = mutableListOf<String>()
        val timing =
            PlaybackStartTiming(
                requestId = 7L,
                nowElapsedMs = { elapsedMs },
                sink = events::add,
            )

        timing.request(source = "LOCAL", trackId = "plex:chapter/with spaces")
        elapsedMs = 10L
        timing.sourceResolved()
        elapsedMs = 20L
        timing.positionReady()
        elapsedMs = 30L
        timing.mediaItemReady()
        elapsedMs = 40L
        timing.playerPrepare()
        elapsedMs = 50L
        timing.firstReady()
        elapsedMs = 60L
        timing.playing()

        assertEquals(7, events.size)
        assertTrue(events[0].contains("REQUEST source=LOCAL track=chapter_with_spaces"))
        assertEquals("[PlaybackStart] LOCAL_RESOLVED source=LOCAL track=chapter_with_spaces requestId=7 elapsedMs=10", events[1])
        assertEquals("[PlaybackStart] POSITION_READY source=LOCAL track=chapter_with_spaces requestId=7 elapsedMs=20", events[2])
        assertEquals("[PlaybackStart] MEDIA_ITEM_READY source=LOCAL track=chapter_with_spaces requestId=7 elapsedMs=30", events[3])
        assertEquals("[PlaybackStart] PLAYER_PREPARE source=LOCAL track=chapter_with_spaces requestId=7 elapsedMs=40", events[4])
        assertEquals("[PlaybackStart] FIRST_READY source=LOCAL track=chapter_with_spaces requestId=7 elapsedMs=50", events[5])
        assertEquals("[PlaybackStart] PLAYING source=LOCAL track=chapter_with_spaces requestId=7 elapsedMs=60", events[6])
        assertFalse(events.joinToString().contains("/"))
    }

    @Test
    fun `repeated milestones emit only once`() {
        val events = mutableListOf<String>()
        val timing = PlaybackStartTiming(8L, nowElapsedMs = { 1L }, sink = events::add)

        timing.request("LOCAL", "track")
        timing.request("LOCAL", "track")
        timing.sourceResolved()
        timing.sourceResolved()
        timing.firstReady()
        timing.firstReady()

        assertEquals(3, events.size)
    }

    @Test
    fun `position milestones expose applied coordinates without exposing titles`() {
        val events = mutableListOf<String>()
        val timing = PlaybackStartTiming(9L, nowElapsedMs = { 0L }, sink = events::add)

        timing.request("REMOTE", "plex:track/42")
        timing.positionAuthoritySelected(
            persistedAbsoluteBookPositionMs = 540_000L,
            selectedTrackId = "plex:track/42",
            selectedTrackIndex = 3,
            calculatedTrackRelativePositionMs = 4_500L,
            canonicalChapterId = 101L,
            canonicalChapterIndex = 4L,
            calculatedChapterRelativePositionMs = 1_200L,
            authority = "DURABLE_RESTORED_POSITION",
        )
        timing.positionApplyRequest(
            persistedAbsoluteBookPositionMs = 540_000L,
            selectedTrackId = "plex:track/42",
            selectedTrackIndex = 3,
            calculatedTrackRelativePositionMs = 4_500L,
            canonicalChapterId = 101L,
            canonicalChapterIndex = 4L,
            calculatedChapterRelativePositionMs = 1_200L,
            authority = "DURABLE_RESTORED_POSITION",
        )
        timing.positionApplied(
            persistedAbsoluteBookPositionMs = 540_000L,
            selectedTrackId = "plex:track/42",
            selectedTrackIndex = 3,
            calculatedTrackRelativePositionMs = 4_500L,
            canonicalChapterId = 101L,
            canonicalChapterIndex = 4L,
            calculatedChapterRelativePositionMs = 1_200L,
            authority = "DURABLE_RESTORED_POSITION",
        )

        assertEquals(4, events.size)
        assertTrue(events[1].contains("POSITION_AUTHORITY_SELECTED"))
        assertTrue(events[1].contains("persistedAbsoluteBookPositionMs=540000"))
        assertTrue(events[1].contains("selectedTrack=track_42"))
        assertTrue(events[1].contains("calculatedTrackRelativePositionMs=4500"))
        assertTrue(events[1].contains("canonicalChapterIndex=4"))
        assertTrue(events[1].contains("calculatedChapterRelativePositionMs=1200"))
        assertTrue(events[2].contains("POSITION_APPLY_REQUEST"))
        assertTrue(events[3].contains("POSITION_APPLIED"))
        assertFalse(events.joinToString().contains("Chapter title"))
        assertFalse(events.joinToString().contains("/"))
    }
}
