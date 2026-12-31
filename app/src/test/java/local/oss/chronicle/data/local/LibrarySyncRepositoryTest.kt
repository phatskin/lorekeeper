package local.oss.chronicle.data.local

import local.oss.chronicle.architecture.PlexRequestContextProvider
import local.oss.chronicle.architecture.PlexServerRepository
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.mockito.kotlin.mock

class LibrarySyncRepositoryTest {
    @Test
    fun `library sync repository requires explicit context and server ownership`() {
        val repository = LibrarySyncRepository(
            bookRepository = mock(),
            trackRepository = mock(),
            collectionsRepository = mock(),
            libraryRepository = mock(),
            requestContextProvider = mock<PlexRequestContextProvider>(),
            plexServerRepository = mock<PlexServerRepository>(),
        )
        assertNotNull(repository)
    }
}
