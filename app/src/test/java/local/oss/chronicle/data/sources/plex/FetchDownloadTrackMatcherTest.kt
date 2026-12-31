package local.oss.chronicle.data.sources.plex

import android.net.Uri
import com.tonyodev.fetch2.Download
import io.mockk.every
import io.mockk.mockk
import local.oss.chronicle.data.model.MediaItemTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class FetchDownloadTrackMatcherTest {
    @Test
    fun `staging destination maps to its track before completion promotion`() {
        val cache = Files.createTempDirectory("chronicle-fetch-match").toFile()
        val track = track("plex:170181", "library/parts/1/track.m4b")
        val canonical = File(cache, track.getCachedFileName())
        val staging = File(cache, ".${canonical.name}.chronicle-part-request")
        val download = download(file = "file://${staging.absolutePath}", fileUriPath = staging.absolutePath)

        assertEquals(
            FetchDownloadTrackMatcher.MatchReason.STAGING_DESTINATION,
            FetchDownloadTrackMatcher.matchReason(download, track, canonical),
        )
        assertTrue(FetchDownloadTrackMatcher.matches(download, track, canonical))
        cache.deleteRecursively()
    }

    @Test
    fun `existing file uri wins over a stale request string`() {
        val cache = Files.createTempDirectory("chronicle-fetch-file").toFile()
        val track = track("plex:118373", "library/parts/2/track.mp3")
        val actual = File(cache, ".${track.getCachedFileName()}.chronicle-part-live").apply { writeText("audio") }
        val stale = File(cache, "missing-part")
        val download = download(file = "file://${stale.absolutePath}", fileUriPath = actual.absolutePath)

        assertEquals(actual.absolutePath, FetchDownloadTrackMatcher.destinationFile(download)?.absolutePath)
        cache.deleteRecursively()
    }

    @Test
    fun `media path remains a safe fallback when destination metadata is unavailable`() {
        val track = track("plex:3", "library/parts/3/track.m4b")
        val download = download(
            file = "",
            fileUriPath = null,
            url = "https://plex.example:32400/library/parts/3/track.m4b?download=1",
        )

        assertEquals(
            FetchDownloadTrackMatcher.MatchReason.MEDIA_PATH,
            FetchDownloadTrackMatcher.matchReason(download, track, File("/cache/${track.getCachedFileName()}")),
        )
    }

    private fun track(id: String, media: String) = MediaItemTrack(
        id = id,
        media = "/$media",
        parentKey = "plex:book",
        size = 128L,
    )

    private fun download(
        file: String,
        fileUriPath: String?,
        url: String = "https://plex.example:32400/unused",
    ): Download {
        val download = mockk<Download>(relaxed = true)
        every { download.file } returns file
        if (fileUriPath != null) {
            val fileUri = mockk<android.net.Uri>()
            every { fileUri.scheme } returns "file"
            every { fileUri.path } returns fileUriPath
            every { download.fileUri } returns fileUri
        }
        every { download.url } returns url
        return download
    }
}
