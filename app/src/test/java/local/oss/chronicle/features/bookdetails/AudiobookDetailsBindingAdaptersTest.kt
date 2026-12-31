package local.oss.chronicle.features.bookdetails

import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import local.oss.chronicle.data.model.Bookmark
import local.oss.chronicle.data.model.Chapter
import local.oss.chronicle.features.currentlyplaying.BookmarkAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
class AudiobookDetailsBindingAdaptersTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val clickListener = object : TrackClickListener {
        override fun onClick(chapter: Chapter) = Unit
    }

    @Test
    fun `chapter binding targets a direct ChapterListAdapter`() {
        val chapterAdapter = ChapterListAdapter(clickListener)
        val recyclerView = RecyclerView(context).apply { adapter = chapterAdapter }

        bindChapterList(recyclerView, listOf(chapter()))
        drainMainLooper()

        assertSame(chapterAdapter, findChapterListAdapter(recyclerView.adapter))
        assertEquals(1, chapterAdapter.currentList.size)
    }

    @Test
    fun `chapter binding targets ChapterListAdapter inside ConcatAdapter`() {
        val chapterAdapter = ChapterListAdapter(clickListener)
        val bookmarkAdapter = BookmarkAdapter(
            chapterTitle = { "Chapter" },
            onClick = {},
            onLongClick = { _, _ -> },
        )
        val recyclerView = RecyclerView(context).apply {
            adapter = ConcatAdapter(bookmarkAdapter, chapterAdapter)
        }
        bookmarkAdapter.submitList(
            listOf(
                Bookmark(
                    bookId = "book",
                    trackId = "track",
                    positionMs = 1_000L,
                    title = "Bookmark",
                ),
            ),
        )

        bindChapterList(recyclerView, listOf(chapter()))
        drainMainLooper()

        assertSame(chapterAdapter, findChapterListAdapter(recyclerView.adapter))
        assertEquals(1, chapterAdapter.currentList.size)
    }

    @Test
    fun `chapter binding fails loudly when no chapter adapter is present`() {
        val recyclerView = RecyclerView(context).apply {
            adapter = BookmarkAdapter(
                chapterTitle = { "Chapter" },
                onClick = {},
                onLongClick = { _, _ -> },
            )
        }

        val failure = runCatching { bindChapterList(recyclerView, emptyList()) }.exceptionOrNull()

        assertEquals(IllegalStateException::class.java, failure?.javaClass)
    }

    private fun chapter() = Chapter(
        id = 1L,
        title = "Chapter 1",
        index = 1L,
        startTimeOffset = 0L,
        endTimeOffset = 10_000L,
        trackId = "track",
        bookId = "book",
    )

    private fun drainMainLooper() {
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
    }
}
