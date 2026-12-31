package local.oss.chronicle.features.bookdetails

import android.view.MenuInflater
import androidx.appcompat.view.menu.MenuBuilder
import androidx.fragment.app.FragmentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import local.oss.chronicle.R
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StoryCompletionMenuInstrumentationTest {
    @Test
    fun currentlyPlayingMenuInflatesStoryCompletionAlongsideVariantActions() {
        val scenario = ActivityScenario.launch(FragmentActivity::class.java)
        var storyCompletionItem: android.view.MenuItem? = null
        scenario.onActivity { activity ->
            val menu = MenuBuilder(activity)
            MenuInflater(activity).inflate(R.menu.currently_playing_menu, menu)
            storyCompletionItem = menu.findItem(R.id.set_story_completion_point)
        }
        assertNotNull(storyCompletionItem)
        scenario.close()
    }
}
