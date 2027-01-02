package local.oss.chronicle.features.update

import android.app.Activity
import android.app.Application
import android.view.LayoutInflater
import android.widget.FrameLayout
import android.view.View
import android.view.ViewGroup
import com.google.common.truth.Truth.assertThat
import local.oss.chronicle.R
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = UpdateInflationTestApplication::class, sdk = [30])
class UpdateNotificationBarInflationTest {
    private lateinit var activity: Activity

    @Before
    fun setUp() {
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.setTheme(R.style.AppTheme)
    }

    @Test
    fun `activity main inflates update notification bar through XML`() {
        val parent = FrameLayout(activity)

        val root = LayoutInflater.from(activity).inflate(R.layout.activity_main, parent, false)
        val bar = root.findViewById<UpdateNotificationBar>(R.id.update_notification_bar)

        assertThat(bar).isNotNull()
        assertThat(bar.visibility).isEqualTo(View.GONE)
    }

    @Test
    fun `notification presentation and dismissal remain functional after XML inflation`() {
        val root = LayoutInflater.from(activity).inflate(R.layout.activity_main, null, false)
        val bar = root.findViewById<UpdateNotificationBar>(R.id.update_notification_bar)
        val release = UpdateRelease(
            version = "0.2.0",
            versionCode = 68,
            releaseChannel = "BETA",
            packageId = "com.phatskin.lorekeeper",
            apkSizeBytes = 1_000L,
            releaseDate = "2027-01-02T00:00:00Z",
            releaseNotes = "Synthetic release",
            releaseUrl = "https://github.com/phatskin/lorekeeper/releases/tag/v0.2.0-beta",
            downloadUrl = "https://github.com/phatskin/lorekeeper/releases/download/v0.2.0-beta/Lorekeeper-0.2.0-beta.apk",
        )

        bar.show(release, {}, { bar.hide() }, { bar.hide() })
        assertThat(bar.visibility).isEqualTo(View.VISIBLE)

        bar.hide()
        assertThat(bar.visibility).isEqualTo(View.GONE)
    }

    @Test
    fun `activity recreation creates one fresh hidden notification bar`() {
        val firstRoot = LayoutInflater.from(activity).inflate(R.layout.activity_main, null, false)
        val recreatedActivity = Robolectric.buildActivity(Activity::class.java).setup().get()
        recreatedActivity.setTheme(R.style.AppTheme)
        val recreatedRoot = LayoutInflater.from(recreatedActivity)
            .inflate(R.layout.activity_main, null, false)

        assertThat(findNotificationBars(firstRoot)).hasSize(1)
        assertThat(findNotificationBars(recreatedRoot)).hasSize(1)
        assertThat(findNotificationBars(recreatedRoot).single().visibility).isEqualTo(View.GONE)
    }

    private fun findNotificationBars(root: View): List<UpdateNotificationBar> {
        if (root !is ViewGroup) return emptyList()
        val bars = mutableListOf<UpdateNotificationBar>()
        for (index in 0 until root.childCount) {
            val child = root.getChildAt(index)
            if (child is UpdateNotificationBar) bars += child
            bars += findNotificationBars(child)
        }
        return bars
    }
}

class UpdateInflationTestApplication : Application()
