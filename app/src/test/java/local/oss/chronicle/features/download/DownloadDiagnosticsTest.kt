package local.oss.chronicle.features.download

import com.tonyodev.fetch2.Download
import com.tonyodev.fetch2.Error
import com.tonyodev.fetch2.Status
import io.mockk.every
import io.mockk.mockk
import android.net.Uri
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadDiagnosticsTest {
    @Test
    fun `diagnostics do not include authenticated URL or credential`() {
        val download = mockk<Download>(relaxed = true)
        every { download.status } returns Status.QUEUED
        every { download.error } returns Error.NONE
        every { download.downloaded } returns 0L
        every { download.total } returns 0L
        val uri = mockk<Uri>()
        every { uri.path } returns "/does/not/exist"
        every { download.fileUri } returns uri

        val message = DownloadDiagnostics.lifecycle("QUEUED", "plex:42", download)

        assertTrue(message.contains("book=42"))
        assertFalse(message.contains("https://server.example"))
        assertFalse(message.contains("X-Plex-Token"))
        assertFalse(message.contains("download-secret"))
    }
}
