package local.oss.chronicle.views

import android.app.Activity
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RainbowActivityBarTest {
    @Test
    fun `bar is hidden while idle`() {
        val bar = RainbowActivityBar(ApplicationProvider.getApplicationContext())

        assertFalse(bar.isActivityActiveForTest())
        assertTrue(bar.visibility == View.GONE)
    }

    @Test
    fun `bar is visible while foreground activity is active`() {
        val bar = RainbowActivityBar(ApplicationProvider.getApplicationContext())

        bar.setActivityActive(true)

        assertTrue(bar.isActivityActiveForTest())
        assertTrue(bar.visibility == View.VISIBLE)
    }

    @Test
    fun `bar hides after success or failure`() {
        val bar = RainbowActivityBar(ApplicationProvider.getApplicationContext())

        bar.setActivityActive(true)
        bar.setActivityActive(false)

        assertFalse(bar.isActivityActiveForTest())
        assertTrue(bar.visibility == View.GONE)
    }

    @Test
    fun `repeated activation does not duplicate animation across lifecycle`() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val root = FrameLayout(controller.get())
        val bar = RainbowActivityBar(controller.get())
        root.addView(bar, FrameLayout.LayoutParams(320, 4))
        controller.get().setContentView(root)
        bar.measure(
            View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(4, View.MeasureSpec.EXACTLY),
        )
        bar.layout(0, 0, 320, 4)

        bar.setActivityActive(true)
        bar.setActivityActive(true)
        assertTrue(bar.isAnimationRunningForTest())

        root.removeView(bar)
        assertFalse(bar.isAnimationRunningForTest())
        root.addView(bar, FrameLayout.LayoutParams(320, 4))
        bar.measure(
            View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(4, View.MeasureSpec.EXACTLY),
        )
        bar.layout(0, 0, 320, 4)
        assertTrue(bar.isAnimationRunningForTest())

        controller.destroy()
        assertFalse(bar.isAnimationRunningForTest())
    }
}
