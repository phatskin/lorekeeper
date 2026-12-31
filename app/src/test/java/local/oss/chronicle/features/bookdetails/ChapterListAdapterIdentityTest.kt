package local.oss.chronicle.features.bookdetails

import local.oss.chronicle.data.model.Chapter
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterListAdapterIdentityTest {
    private val callback = ChapterListAdapter.ChapterItemDiffCallback()

    @Test
    fun `reused Plex id across tracks is not the same RecyclerView item`() {
        val first = item(trackId = "plex:track-1", index = 1L, start = 0L, end = 1_000L)
        val second = item(trackId = "plex:track-2", index = 1L, start = 0L, end = 1_000L)

        assertFalse(callback.areItemsTheSame(first, second))
    }

    @Test
    fun `repeated title and index with different interval remains a distinct item`() {
        val first = item(trackId = "plex:track-1", index = 1L, start = 0L, end = 1_000L)
        val second = item(trackId = "plex:track-1", index = 1L, start = 1_000L, end = 2_000L)

        assertFalse(callback.areItemsTheSame(first, second))
    }

    @Test
    fun `same canonical chapter is the same item even when title changes`() {
        val first = item(trackId = "plex:track-1", index = 1L, start = 0L, end = 1_000L, title = "Old")
        val second = item(trackId = "plex:track-1", index = 1L, start = 0L, end = 1_000L, title = "New")

        assertTrue(callback.areItemsTheSame(first, second))
    }

    private fun item(
        trackId: String,
        index: Long,
        start: Long,
        end: Long,
        title: String = "Chapter 1",
    ) = ChapterListAdapter.ChapterListModel.ChapterItemModel(
        chapter = Chapter(
            title = title,
            id = 532L,
            index = index,
            startTimeOffset = start,
            endTimeOffset = end,
            trackId = trackId,
            bookId = "plex:book",
        ),
        isActive = false,
    )
}
