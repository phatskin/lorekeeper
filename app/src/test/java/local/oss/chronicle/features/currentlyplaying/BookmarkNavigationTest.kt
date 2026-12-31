package local.oss.chronicle.features.currentlyplaying

import local.oss.chronicle.data.model.Bookmark
import local.oss.chronicle.data.model.Chapter
import local.oss.chronicle.data.model.MediaItemTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BookmarkNavigationTest {
    private val trackOne = MediaItemTrack(id = "plex:t1", parentKey = "plex:book", title = "Track one")
    private val trackTwo = MediaItemTrack(id = "plex:t2", parentKey = "plex:book", title = "Track two")
    private val bookmark = Bookmark(bookId = "plex:book", trackId = trackTwo.id, positionMs = 2_000L)

    @Test
    fun `bookmark navigation uses track identity and preserves track relative position`() {
        assertTrue(BookmarkNavigation.canNavigate(bookmark, "plex:book", listOf(trackOne, trackTwo)))
        assertEquals(2_000L, bookmark.positionMs)
    }

    @Test
    fun `missing track is handled as unavailable`() {
        assertFalse(BookmarkNavigation.canNavigate(bookmark, "plex:book", listOf(trackOne)))
    }

    @Test
    fun `bookmark from another audiobook is never navigable`() {
        assertFalse(BookmarkNavigation.canNavigate(bookmark, "plex:other-book", listOf(trackOne, trackTwo)))
    }

    @Test
    fun `chapter context is resolved within the bookmarked track`() {
        val chapter = Chapter(
            title = "Chapter two",
            trackId = trackTwo.id,
            startTimeOffset = 1_000L,
            endTimeOffset = 3_000L,
            bookId = bookmark.bookId,
        )
        assertEquals("Chapter two", BookmarkNavigation.chapterTitle(bookmark, listOf(chapter), listOf(trackTwo)))
    }
}
