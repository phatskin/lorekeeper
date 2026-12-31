package local.oss.chronicle.data.sources.plex

import local.oss.chronicle.architecture.PlexConnectionRoute
import local.oss.chronicle.architecture.PlexCredential
import local.oss.chronicle.architecture.PlexRequestContext
import local.oss.chronicle.data.model.MediaItemTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadRequestFactoryTest {
    @Test
    fun `authenticated request has expected route path query destination and group`() {
        val request = DownloadRequestFactory.create(
            context = context("download-secret"),
            track = MediaItemTrack(
                id = "plex:track-1",
                media = "/library/parts/1/file.m4b",
            ),
            bookId = 42,
            bookTitle = "Book",
            destination = "file:///data/user/0/example/files/track.m4b",
        )

        assertEquals("https://server.example:32400/library/parts/1/file.m4b?download=1", request.url)
        assertEquals("file:///data/user/0/example/files/track.m4b", request.file)
        assertEquals(42, request.groupId)
        assertTrue(request.downloadOnEnqueue)
        assertEquals("download-secret", request.headers["X-Plex-Token"])
    }

    @Test
    fun `existing media query receives download flag without malformed double query`() {
        val request = DownloadRequestFactory.create(
            context = context("download-secret"),
            track = MediaItemTrack(id = "plex:track-1", media = "/library/parts/1/file.m4b?foo=bar"),
            bookId = 42,
            bookTitle = "Book",
            destination = "file:///data/user/0/example/files/track.m4b",
        )

        assertEquals("https://server.example:32400/library/parts/1/file.m4b?foo=bar&download=1", request.url)
        assertTrue(request.headers.containsKey("X-Plex-Token"))
    }

    private fun context(token: String) =
        PlexRequestContext(
            accountId = "plex:account:1",
            serverId = "server-1",
            route = PlexConnectionRoute("server-1", "https://server.example:32400", "wan", "https", 1L),
            credential = PlexCredential.from(token)!!,
        )
}
