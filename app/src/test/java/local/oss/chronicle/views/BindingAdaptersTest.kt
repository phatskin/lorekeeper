package local.oss.chronicle.views

import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Test
import timber.log.Timber

class BindingAdaptersTest {
    private val recordingTree = RecordingTree()

    @After
    fun tearDown() {
        Timber.uproot(recordingTree)
    }

    @Test
    fun `UrlQueryCacheKey preserves equality while never logging a Plex token`() {
        val token = "TEST_PLEX_TOKEN_MUST_NOT_APPEAR"
        Timber.plant(recordingTree)

        val leftUri = mockk<android.net.Uri>()
        every { leftUri.host } returns "plex.example"
        every { leftUri.path } returns "/library/thumb"
        every { leftUri.query } returns "X-Plex-Token=$token&width=10"
        val rightUri = mockk<android.net.Uri>()
        every { rightUri.host } returns "other.example"
        every { rightUri.path } returns "/library/thumb"
        every { rightUri.query } returns "X-Plex-Token=$token&width=10"

        val left = UrlQueryCacheKey(leftUri)
        val right = UrlQueryCacheKey(rightUri)

        assertThat(left).isEqualTo(right)
        assertThat(left.hashCode()).isEqualTo(right.hashCode())
        assertThat(left.getUriString()).contains(token)
        assertThat(left.toString()).doesNotContain(token)
        assertThat(recordingTree.messages.joinToString("\n")).doesNotContain(token)
    }

    private class RecordingTree : Timber.Tree() {
        val messages = mutableListOf<String>()

        override fun log(
            priority: Int,
            tag: String?,
            message: String,
            t: Throwable?,
        ) {
            messages += message
        }
    }
}
