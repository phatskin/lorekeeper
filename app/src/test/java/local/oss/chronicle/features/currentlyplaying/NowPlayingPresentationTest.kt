package local.oss.chronicle.features.currentlyplaying

import local.oss.chronicle.data.model.Audiobook
import local.oss.chronicle.data.model.Chapter
import local.oss.chronicle.data.model.MediaItemTrack
import local.oss.chronicle.features.player.PlaybackAvailability
import local.oss.chronicle.features.player.PlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NowPlayingPresentationTest {
    private val book =
        Audiobook(
            id = "book:1",
            libraryId = "library:1",
            source = 1L,
            title = "The Long Book",
            author = "Author",
            thumb = "/library/metadata/1/thumb",
        )

    @Test
    fun `empty durable state produces a hidden presentation`() {
        val presentation = PlaybackState.EMPTY.toNowPlayingPresentation()

        assertFalse(presentation.hasMedia)
        assertEquals(NowPlayingSource.UNKNOWN, presentation.source)
        assertTrue(presentation.bookTimeline is Timeline.NotReady)
    }

    @Test
    fun `restored paused state keeps identity and does not autoplay`() {
        val presentation = state(positionMs = 2_500L).toNowPlayingPresentation()

        assertTrue(presentation.hasMedia)
        assertEquals(book.id, presentation.bookId)
        assertEquals("track:1", presentation.trackId)
        assertEquals(PlaybackStatus.PAUSED, presentation.playbackStatus)
        assertFalse(presentation.isPlaying)
        assertEquals("The Long Book", presentation.bookTitle)
    }

    @Test
    fun `valid duration produces ready timeline and fraction`() {
        val presentation = state(positionMs = 2_500L).toNowPlayingPresentation()
        val timeline = presentation.trackTimeline as Timeline.Ready

        assertEquals(2_500L, timeline.positionMs)
        assertEquals(10_000L, timeline.durationMs)
        assertEquals(0.25f, timeline.fraction, 0.0001f)
    }

    @Test
    fun `unknown duration retains position without fabricating a maximum`() {
        val presentation = state(durationMs = 0L, positionMs = 2_500L).toNowPlayingPresentation()
        val timeline = presentation.trackTimeline as Timeline.NotReady

        assertEquals(2_500L, timeline.positionMs)
        assertNull(presentation.compactProgressFraction)
    }

    @Test
    fun `duration becoming known exposes restored position immediately`() {
        val before = state(durationMs = 0L, positionMs = 2_500L).toNowPlayingPresentation()
        val after = state(durationMs = 10_000L, positionMs = 2_500L).toNowPlayingPresentation()

        assertTrue(before.trackTimeline is Timeline.NotReady)
        assertEquals(0.25f, (after.trackTimeline as Timeline.Ready).fraction, 0.0001f)
        assertEquals(2_500L, (after.trackTimeline as Timeline.Ready).positionMs)
    }

    @Test
    fun `canonical chapter transition updates identity title and relative progress together`() {
        val secondTrack = MediaItemTrack(id = "track:2", parentKey = book.id, duration = 8_000L)
        val secondChapter =
            Chapter(
                bookId = book.id,
                trackId = secondTrack.id,
                id = 22L,
                index = 2L,
                title = "Second chapter",
                startTimeOffset = 2_000L,
                endTimeOffset = 5_000L,
            )
        val presentation =
            PlaybackState(
                audiobook = book,
                tracks = listOf(track(), secondTrack),
                chapters = listOf(secondChapter),
                currentTrackIndex = 1,
                currentTrackPositionMs = 2_500L,
            ).toNowPlayingPresentation()

        assertEquals("Second chapter", presentation.chapterTitle)
        assertEquals("track:2", presentation.chapter?.trackId)
        assertEquals(500L, (presentation.chapterTimeline as Timeline.Ready).positionMs)
        assertEquals(1f / 6f, (presentation.chapterTimeline as Timeline.Ready).fraction, 0.0001f)
    }

    @Test
    fun `downloaded track is represented as local and offline playable`() {
        val presentation = state(cached = true).toNowPlayingPresentation()

        assertEquals(NowPlayingSource.LOCAL, presentation.source)
        assertEquals(LocalAvailability.AVAILABLE_OFFLINE, presentation.localAvailability)
        assertTrue(presentation.canPlay)
    }

    @Test
    fun `known remote offline state stays visible and retains progress`() {
        val presentation =
            state(positionMs = 3_000L, availability = PlaybackAvailability.UNAVAILABLE_OFFLINE)
                .toNowPlayingPresentation()

        assertTrue(presentation.hasMedia)
        assertEquals(NowPlayingSource.UNAVAILABLE_OFFLINE, presentation.source)
        assertEquals(PlaybackStatus.UNAVAILABLE, presentation.playbackStatus)
        assertFalse(presentation.canPlay)
        assertEquals(3_000L, (presentation.trackTimeline as Timeline.Ready).positionMs)
    }

    @Test
    fun `playing and paused changes are projected from controller state`() {
        val paused = state(isPlaying = false).toNowPlayingPresentation()
        val playing = state(isPlaying = true).toNowPlayingPresentation()

        assertEquals(PlaybackStatus.PAUSED, paused.playbackStatus)
        assertEquals(PlaybackStatus.PLAYING, playing.playbackStatus)
        assertTrue(playing.canPause)
    }

    private fun state(
        durationMs: Long = 10_000L,
        positionMs: Long = 0L,
        cached: Boolean = false,
        isPlaying: Boolean = false,
        availability: PlaybackAvailability = PlaybackAvailability.UNKNOWN,
    ): PlaybackState =
        PlaybackState(
            audiobook = book,
            tracks = listOf(track(durationMs, cached)),
            currentTrackPositionMs = positionMs,
            isPlaying = isPlaying,
            playbackAvailability = availability,
        )

    private fun track(
        durationMs: Long = 10_000L,
        cached: Boolean = false,
    ) =
        MediaItemTrack(
            id = "track:1",
            parentKey = book.id,
            title = "Track 1",
            duration = durationMs,
            cached = cached,
        )
}
