package local.oss.chronicle.features.download

import com.tonyodev.fetch2.Download
import com.tonyodev.fetch2.FetchGroup
import com.tonyodev.fetch2.Status
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Test

class FetchGroupStartFinishListenerTest {
    @Test
    fun `shrinking terminal callbacks are processed once per request generation`() {
        val first = terminalDownload(1)
        val second = terminalDownload(2)
        val allRows = mockk<FetchGroup> {
            every { downloads } returns listOf(first, second)
        }
        val shrinkingRows = mockk<FetchGroup> {
            every { downloads } returns listOf(second)
        }
        val listener = RecordingListener()

        listener.onCompleted(42, first, allRows)
        listener.onCompleted(42, second, allRows)
        listener.onCompleted(42, second, shrinkingRows)

        assertEquals(1, listener.finishedCount)
    }

    @Test
    fun `adding a request starts a new completion generation`() {
        val first = terminalDownload(1)
        val second = terminalDownload(2)
        val firstGeneration = mockk<FetchGroup> {
            every { downloads } returns listOf(first)
        }
        val secondGeneration = mockk<FetchGroup> {
            every { downloads } returns listOf(second)
        }
        val listener = RecordingListener()

        listener.onCompleted(42, first, firstGeneration)
        listener.onAdded(42, second, secondGeneration)
        listener.onCompleted(42, second, secondGeneration)

        assertEquals(2, listener.finishedCount)
    }

    private fun terminalDownload(id: Int): Download {
        val download = mockk<Download>()
        every { download.id } returns id
        every { download.status } returns Status.COMPLETED
        return download
    }

    private class RecordingListener : FetchGroupStartFinishListener() {
        var finishedCount = 0

        override fun onStarted(groupId: Int, fetchGroup: FetchGroup) = Unit

        override fun onFinished(groupId: Int, fetchGroup: FetchGroup) {
            finishedCount++
        }
    }
}
