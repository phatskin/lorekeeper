package local.oss.chronicle.data.model

import org.junit.Assert.assertEquals
import org.junit.Test

class MediaItemTrackProgressIntegrityTest {
    @Test
    fun `forced metadata refresh cannot replace local progress`() {
        val local = MediaItemTrack(
            id = "plex:track-1",
            parentKey = "plex:book-1",
            progress = 8 * 60 * 60 * 1_000L,
            lastViewedAt = 20_000L,
            cached = true,
        )
        val staleRemote = local.copy(
            progress = 0L,
            lastViewedAt = 10_000L,
            cached = false,
            media = "/library/parts/1/file.m4b",
        )

        val merged = MediaItemTrack.merge(staleRemote, local, forceUseNetwork = true)

        assertEquals(local.progress, merged.progress)
        assertEquals(local.lastViewedAt, merged.lastViewedAt)
        assertEquals(local.cached, merged.cached)
    }

    @Test
    fun `Plex seconds timestamp is normalized to local milliseconds`() {
        val fromPlex = MediaItemTrack.fromPlexModel(
            networkTrack = local.oss.chronicle.data.sources.plex.model.PlexDirectory(
                ratingKey = "1",
                parentRatingKey = 2,
                title = "Track",
                lastViewedAt = 1_700_000_000L,
                media = listOf(
                    local.oss.chronicle.data.sources.plex.model.Media(
                        part = listOf(
                            local.oss.chronicle.data.sources.plex.model.Part(
                                key = "/library/parts/1/file.m4b",
                            ),
                        ),
                    ),
                ),
            ),
            libraryId = "plex:library-1",
        )

        assertEquals(1_700_000_000_000L, fromPlex.lastViewedAt)
    }

    @Test
    fun `fresh local track imports meaningful Plex progress`() {
        val local = MediaItemTrack(
            id = "plex:track-1",
            parentKey = "plex:book-1",
        )
        val remote = local.copy(
            progress = 28_999_482L,
            lastViewedAt = 1_700_000_000_000L,
        )

        val merged = MediaItemTrack.merge(remote, local)

        assertEquals(remote.progress, merged.progress)
        assertEquals(remote.lastViewedAt, merged.lastViewedAt)
    }
}
