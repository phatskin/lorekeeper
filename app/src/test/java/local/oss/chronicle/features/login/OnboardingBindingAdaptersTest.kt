package local.oss.chronicle.features.login

import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import local.oss.chronicle.data.model.LoadingStatus
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class OnboardingBindingAdaptersTest {
    @Test
    fun `content projection exposes server list and hides loading views`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val servers = RecyclerView(context)
        val emptyMessage = TextView(context)
        val progress = ProgressBar(context)

        bindLoadingStatus(servers, LoadingStatus.DONE)
        bindLoadingStatus(emptyMessage, LoadingStatus.DONE)
        bindLoadingStatus(progress, LoadingStatus.DONE)

        assertEquals(View.VISIBLE, servers.visibility)
        assertEquals(View.GONE, emptyMessage.visibility)
        assertEquals(View.GONE, progress.visibility)
    }

    @Test
    fun `empty projection is terminal and does not leave spinner visible`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val servers = RecyclerView(context)
        val emptyMessage = TextView(context)
        val progress = ProgressBar(context)

        bindLoadingStatus(servers, LoadingStatus.EMPTY)
        bindLoadingStatus(emptyMessage, LoadingStatus.EMPTY)
        bindLoadingStatus(progress, LoadingStatus.EMPTY)

        assertEquals(View.GONE, servers.visibility)
        assertEquals(View.VISIBLE, emptyMessage.visibility)
        assertEquals(View.GONE, progress.visibility)
    }
}
