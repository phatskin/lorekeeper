package local.oss.chronicle.data.sources.plex

import local.oss.chronicle.architecture.PlexRequestContextProvider
import local.oss.chronicle.data.local.LibraryRepository
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.mockito.kotlin.mock

class PlexProgressReporterTest {
    @Test
    fun `reporter can be constructed with explicit context dependencies`() {
        val reporter = PlexProgressReporter(
            libraryRepository = mock<LibraryRepository>(),
            scopedPlexServiceFactory = mock(),
            requestContextProvider = mock<PlexRequestContextProvider>(),
        )
        reporter.clearPlayQueueCache()
        assertNotNull(reporter)
    }
}
