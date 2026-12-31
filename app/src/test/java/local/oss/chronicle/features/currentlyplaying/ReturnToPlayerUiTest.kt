package local.oss.chronicle.features.currentlyplaying

import android.view.View
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.AppBarLayout
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Test

class ReturnToPlayerUiTest {
    @Test
    fun `return control is hidden while primary controls are visible`() {
        assertEquals(View.GONE, ReturnToPlayerUi.visibility(controlsVisible = true))
    }

    @Test
    fun `return control is shown after primary controls leave the viewport`() {
        assertEquals(View.VISIBLE, ReturnToPlayerUi.visibility(controlsVisible = false))
    }

    @Test
    fun `return control expands the player and scrolls to the controls`() {
        val appBarLayout = mockk<AppBarLayout>(relaxed = true)
        val tracks = mockk<RecyclerView>(relaxed = true)

        ReturnToPlayerUi.scrollToPlayer(appBarLayout, tracks)

        verify { appBarLayout.setExpanded(true, true) }
        verify { tracks.smoothScrollToPosition(0) }
    }
}
