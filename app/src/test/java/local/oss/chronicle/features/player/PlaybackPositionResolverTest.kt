package local.oss.chronicle.features.player

import local.oss.chronicle.data.model.Chapter
import local.oss.chronicle.data.model.MediaItemTrack
import local.oss.chronicle.data.model.getChapterAt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackPositionResolverTest {
    @Test
    fun `absolute track position wins over stale chapter conversion`() {
        val chapter = chapter(trackId = "plex:166553", start = 10_000L)

        assertEquals(
            34_163_695L,
            resolveCurrentTrackPosition(
                absoluteTrackPositionMs = 34_163_695L,
                chapterRelativePositionMs = 85_093L,
                chapter = chapter,
                currentTrackId = "plex:166553",
            ),
        )
    }

    @Test
    fun `chapter fallback requires the current track identity`() {
        val chapter = chapter(trackId = "plex:166552", start = 10_000L)

        assertNull(
            resolveCurrentTrackPosition(
                absoluteTrackPositionMs = null,
                chapterRelativePositionMs = 2_000L,
                chapter = chapter,
                currentTrackId = "plex:166553",
            ),
        )
    }

    @Test
    fun `chapter fallback preserves track relative offset`() {
        val chapter = chapter(trackId = "plex:166553", start = 10_000L)

        assertEquals(
            12_000L,
            resolveCurrentTrackPosition(
                absoluteTrackPositionMs = null,
                chapterRelativePositionMs = 2_000L,
                chapter = chapter,
                currentTrackId = "plex:166553",
            ),
        )
    }

    @Test
    fun `invalid chapter-relative position is unavailable instead of being written as zero`() {
        val chapter = chapter(trackId = "plex:166553", start = 10_000L)

        assertNull(
            resolvePlaybackPosition(
                absoluteTrackPositionMs = null,
                absolutePositionPresent = false,
                chapterRelativePositionMs = 60_001L,
                chapter = chapter,
                currentTrackId = "plex:166553",
            ),
        )
    }

    @Test
    fun `restoring second physical track does not select third track`() {
        val tracks =
            listOf(
                MediaItemTrack(id = "plex:166552", index = 1, duration = 100_000L),
                MediaItemTrack(id = "plex:166553", index = 2, duration = 100_000L),
                MediaItemTrack(id = "plex:166554", index = 3, duration = 100_000L),
            )

        val restored = restoreTrackPositionFromBookPosition(125_000L, tracks)

        assertEquals(1, restored.first)
        assertEquals(25_000L, restored.second)
    }

    @Test
    fun `repeated chapter labels remain scoped to their physical track`() {
        val firstPart = chapter(trackId = "plex:166552", start = 0L)
        val secondPart = chapter(trackId = "plex:166553", start = 0L)
        val chapters = listOf(firstPart, secondPart)

        assertEquals(firstPart, chapters.getChapterAt("plex:166552", 10_000L))
        assertEquals(secondPart, chapters.getChapterAt("plex:166553", 10_000L))
    }

    private fun chapter(trackId: String, start: Long) =
        Chapter(
            id = start,
            title = "Chapter 1",
            index = 1,
            startTimeOffset = start,
            endTimeOffset = start + 60_000L,
            trackId = trackId,
            bookId = "plex:book",
        )
}
