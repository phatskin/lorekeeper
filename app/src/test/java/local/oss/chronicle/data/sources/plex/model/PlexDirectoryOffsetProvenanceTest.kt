package local.oss.chronicle.data.sources.plex.model

import org.junit.Assert.assertEquals
import org.junit.Test

class PlexDirectoryOffsetProvenanceTest {
    @Test
    fun `missing offset remains missing`() {
        assertEquals(
            PlexOffsetProvenance.MISSING,
            PlexDirectory(ratingKey = "track-1").viewOffsetProvenance,
        )
    }

    @Test
    fun `zero offset is explicit`() {
        assertEquals(
            PlexOffsetProvenance.EXPLICIT_ZERO,
            PlexDirectory(ratingKey = "track-1", viewOffset = 0L).viewOffsetProvenance,
        )
    }

    @Test
    fun `negative offset is invalid`() {
        assertEquals(
            PlexOffsetProvenance.INVALID,
            PlexDirectory(ratingKey = "track-1", viewOffset = -1L).viewOffsetProvenance,
        )
    }
}
