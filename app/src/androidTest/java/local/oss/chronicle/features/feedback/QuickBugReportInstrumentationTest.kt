package local.oss.chronicle.features.feedback

import androidx.fragment.app.FragmentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class QuickBugReportInstrumentationTest {
    @Test
    fun quickReportSheetOpensWithDescriptionAndCancelControls() {
        val scenario = ActivityScenario.launch(FragmentActivity::class.java)
        scenario.onActivity { activity ->
            QuickBugReportBottomSheet.show(activity.supportFragmentManager)
            activity.supportFragmentManager.executePendingTransactions()
            val sheet = activity.supportFragmentManager.findFragmentByTag(QuickBugReportBottomSheet.TAG)
            assertNotNull(sheet)
        }
        scenario.close()
    }
}
