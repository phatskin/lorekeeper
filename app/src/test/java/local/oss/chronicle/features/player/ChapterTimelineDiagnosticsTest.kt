package local.oss.chronicle.features.player

import local.oss.chronicle.data.model.Chapter
import local.oss.chronicle.data.model.MediaItemTrack
import org.junit.Assert.assertEquals
import org.junit.Test

class ChapterTimelineDiagnosticsTest {
    private val tracks =
        listOf(
            MediaItemTrack(id = "plex:track-1", index = 1, duration = 60_000L),
            MediaItemTrack(id = "plex:track-2", index = 2, duration = 60_000L),
        )

    private val chapters =
        listOf(
            chapter("Chapter 2", "plex:track-1", 2L, 30_000L, 60_000L),
            chapter("Chapter 1", "plex:track-1", 1L, 0L, 30_000L),
            chapter("Chapter 1", "plex:track-2", 1L, 0L, 30_000L),
        )

    @Test
    fun `diagnostic snapshots do not mutate chapter or track collections`() {
        val chaptersBefore = chapters.toList()
        val tracksBefore = tracks.toList()

        ChapterTimelineDiagnostics.trackOrder("plex:book-1", tracks)
        ChapterTimelineDiagnostics.raw(
            bookId = "plex:book-1",
            track = tracks.first(),
            trackListPosition = 0,
            chapters = emptyList(),
        )
        ChapterTimelineDiagnostics.fallback("plex:book-1", tracks, chapters)
        ChapterTimelineDiagnostics.canonical("plex:book-1", chapters, tracks)
        ChapterTimelineDiagnostics.room("plex:book-1", chapters, tracks)
        ChapterTimelineDiagnostics.display(chapters)

        assertEquals(chaptersBefore, chapters)
        assertEquals(tracksBefore, tracks)
    }

    @Test
    fun `canonical diagnostic does not alter canonical ordering`() {
        val before = CanonicalChapterNavigator.canonicalSequence(chapters)

        ChapterTimelineDiagnostics.canonical("plex:book-1", chapters, tracks)

        assertEquals(before, CanonicalChapterNavigator.canonicalSequence(chapters))
    }

    @Test
    fun `navigation diagnostic does not alter navigation result`() {
        val before = CanonicalChapterNavigator.decide(
            chapters = chapters,
            tracks = tracks,
            currentTrackId = "plex:track-1",
            currentTrackPositionMs = 35_000L,
            direction = ChapterNavigationDirection.NEXT,
        )

        before?.let {
            ChapterTimelineDiagnostics.navigationDecision(
                bookId = "plex:book-1",
                action = "NEXT",
                currentPositionMs = 35_000L,
                decision = it,
            )
        }

        val after = CanonicalChapterNavigator.decide(
            chapters = chapters,
            tracks = tracks,
            currentTrackId = "plex:track-1",
            currentTrackPositionMs = 35_000L,
            direction = ChapterNavigationDirection.NEXT,
        )

        assertEquals(before, after)
    }

    private fun chapter(
        title: String,
        trackId: String,
        index: Long,
        startMs: Long,
        endMs: Long,
    ) = Chapter(
        title = title,
        id = index,
        index = index,
        startTimeOffset = startMs,
        endTimeOffset = endMs,
        trackId = trackId,
        bookId = "plex:book-1",
    )
}
