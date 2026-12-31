package local.oss.chronicle.features.library

import android.view.View
import androidx.test.core.app.ApplicationProvider
import local.oss.chronicle.data.model.Audiobook
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AudiobookLongPressTest {
    @Test
    fun `long press consumes the gesture and does not invoke normal tap`() {
        val view = View(ApplicationProvider.getApplicationContext())
        var taps = 0
        var longPresses = 0
        val audiobook = Audiobook(id = "plex:book-1", libraryId = "plex:library-1", source = 1L)

        AudiobookLongPress.install(view, audiobook) { _, _ -> longPresses++ }
        view.setOnClickListener { taps++ }

        assertTrue(view.performLongClick())
        assertEquals(0, taps)
        assertEquals(1, longPresses)
    }
}
