package local.oss.chronicle.data.model

import local.oss.chronicle.data.sources.plex.model.PlexDirectory
import org.junit.Assert.assertEquals
import org.junit.Test

class AudiobookProgressIntegrityTest {
    @Test
    fun `fresh Plex audiobook imports view offset for Home and resume state`() {
        val network = Audiobook.from(
            PlexDirectory(
                ratingKey = "book-1",
                title = "Imported audiobook",
                viewOffset = 28_999_482L,
                lastViewedAt = 1_700_000_000L,
            ),
            libraryId = "plex:library-1",
        )

        assertEquals(28_999_482L, network.progress)
        assertEquals(1_700_000_000_000L, network.lastViewedAt)
    }

    @Test
    fun `blank local audiobook accepts meaningful remote progress during merge`() {
        val local = Audiobook(
            id = "plex:book-1",
            libraryId = "plex:library-1",
            source = 1L,
        )
        val network = local.copy(
            progress = 28_999_482L,
            lastViewedAt = 1_700_000_000_000L,
        )

        val merged = Audiobook.merge(network, local)

        assertEquals(network.progress, merged.progress)
        assertEquals(network.lastViewedAt, merged.lastViewedAt)
    }
}
