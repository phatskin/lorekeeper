package local.oss.chronicle.features.library

import local.oss.chronicle.features.download.DownloadState
import local.oss.chronicle.features.download.DownloadStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class AudiobookDownloadStateDiffTest {
    @Test
    fun `only changed books receive progress updates`() {
        val old = mapOf(
            "plex:1" to DownloadState("plex:1", DownloadStatus.DOWNLOADING, progressPercent = 0),
            "plex:2" to DownloadState("plex:2", DownloadStatus.DOWNLOADING, progressPercent = 25),
        )
        val updated = old + (
            "plex:1" to DownloadState("plex:1", DownloadStatus.DOWNLOADING, progressPercent = 5)
        )

        assertEquals(setOf("plex:1"), AudiobookDownloadStateDiff.changedBookIds(old, updated))
    }

    @Test
    fun `unchanged progress does not request a rebind`() {
        val state = DownloadState("plex:1", DownloadStatus.DOWNLOADING, progressPercent = 0)

        assertEquals(emptySet<String>(), AudiobookDownloadStateDiff.changedBookIds(mapOf("plex:1" to state), mapOf("plex:1" to state)))
    }
}
