package local.oss.chronicle.data.sources.plex

import org.junit.Assert.assertEquals
import org.junit.Test

class CachedFileManagerReconciliationTest {
    @Test
    fun `background reconciliation caps candidate tracks instead of scanning entire library`() {
        val allTracks = (1..10_000).map { "plex:$it" }

        val candidates = CachedFileManager.boundedReconciliationTrackIds(allTracks, emptySet())

        assertEquals(256, candidates.size)
        assertEquals(allTracks.take(256), candidates)
    }

    @Test
    fun `background reconciliation includes referenced tracks without duplicates`() {
        val candidates =
            CachedFileManager.boundedReconciliationTrackIds(
                cachedTrackIds = listOf("plex:1", "plex:2"),
                referencedTrackIds = setOf("plex:2", "plex:999"),
            )

        assertEquals(listOf("plex:1", "plex:2", "plex:999"), candidates)
    }
}
