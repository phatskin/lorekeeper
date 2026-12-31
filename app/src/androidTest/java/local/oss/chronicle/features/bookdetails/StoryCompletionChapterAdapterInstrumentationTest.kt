package local.oss.chronicle.features.bookdetails

import android.app.Activity
import android.widget.FrameLayout
import android.widget.RadioButton
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import local.oss.chronicle.R
import local.oss.chronicle.data.model.Chapter
import local.oss.chronicle.features.storycompletion.LogicalStoryChapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StoryCompletionChapterAdapterInstrumentationTest {
    @Test
    fun radioAndRowClicksSelectOnceAndRecycledRowsKeepTheRightSelection() {
        val scenario = ActivityScenario.launch(Activity::class.java)
        scenario.onActivity { activity ->
            val selected = mutableListOf<String>()
            val adapter = StoryCompletionChapterAdapter { selected += it.identity }
            val parent = FrameLayout(activity)
            val first = logicalChapter(1L, "Chapter 1")
            val second = logicalChapter(2L, "Chapter 2")
            val holder = adapter.onCreateViewHolder(parent, 0)

            adapter.submitList(listOf(first, second))
            adapter.onBindViewHolder(holder, 0)
            holder.itemView.findViewById<RadioButton>(R.id.chapter_radio_button).performClick()

            assertEquals(listOf(first.identity), selected)
            assertTrue((holder.itemView as RadioButton).isChecked)

            adapter.onBindViewHolder(holder, 1)
            assertFalse((holder.itemView as RadioButton).isChecked)
            holder.itemView.performClick()
            assertEquals(listOf(first.identity, second.identity), selected)

            adapter.onBindViewHolder(holder, 0)
            assertTrue((holder.itemView as RadioButton).isChecked)

            adapter.submitList(listOf(second))
            holder.itemView.performClick()
            assertEquals(listOf(first.identity, second.identity), selected)
        }
        scenario.close()
    }

    private fun logicalChapter(index: Long, title: String) = LogicalStoryChapter(
        identity = "book|1|$index|$title",
        title = title,
        discNumber = 1,
        index = index,
        representative = Chapter(
            id = index,
            title = title,
            index = index,
            trackId = "track-1",
            bookId = "book",
            startTimeOffset = 0L,
            endTimeOffset = 10_000L,
        ),
        endpointMs = 10_000L,
    )
}
