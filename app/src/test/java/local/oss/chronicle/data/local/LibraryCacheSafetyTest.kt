package local.oss.chronicle.data.local

import kotlinx.coroutines.test.runTest
import local.oss.chronicle.architecture.PlexConnectionRoute
import local.oss.chronicle.architecture.PlexCredential
import local.oss.chronicle.architecture.PlexRequestContext
import local.oss.chronicle.data.model.Audiobook
import local.oss.chronicle.data.model.Library
import local.oss.chronicle.data.sources.plex.PlexMediaService
import local.oss.chronicle.data.sources.plex.ScopedPlexServiceFactory
import local.oss.chronicle.data.sources.plex.model.PlexMediaContainer
import local.oss.chronicle.data.sources.plex.model.PlexMediaContainerWrapper
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class LibraryCacheSafetyTest {
    private lateinit var bookDao: BookDao
    private lateinit var libraryRepository: LibraryRepository
    private lateinit var service: PlexMediaService
    private lateinit var repository: BookRepository

    private val libraryId = "plex:library:1"
    private val context = PlexRequestContext(
        accountId = "plex:account:1",
        serverId = "server-1",
        route = PlexConnectionRoute("server-1", "https://server.test:32400", "WAN", "https", 1L),
        credential = PlexCredential.from("token")!!,
    )

    @Before
    fun setUp() {
        bookDao = mock()
        libraryRepository = mock()
        service = mock()
        val prefs = mock<PrefsRepo> {
            on { offlineMode } doReturn false
        }
        val factory = mock<ScopedPlexServiceFactory> {
            on { create(context) } doReturn service
        }
        repository = BookRepository(
            bookDao = bookDao,
            prefsRepo = prefs,
            chapterRepository = mock(),
            chapterDao = mock(),
            scopedPlexServiceFactory = factory,
            plexRequestContextProvider = mock(),
            libraryRepository = libraryRepository,
        )
    }

    @Test
    fun `empty response does not erase a library with last known books`() = runTest {
        val localBook = Audiobook(id = "plex:10", libraryId = libraryId, source = 0L, title = "Cached")
        whenever(bookDao.getAudiobooks()).thenReturn(listOf(localBook))
        whenever(libraryRepository.getLibraryById(libraryId)).thenReturn(library(itemCount = 1))
        whenever(service.retrieveAlbumPage("1", 0)).thenReturn(emptyPage())

        assertEquals(
            LibraryBookSyncStatus.INVALID_EMPTY_RESPONSE,
            repository.refreshDataPaginated(context, libraryId, "1"),
        )

        verify(bookDao, never()).removeAll(any())
        verify(bookDao, never()).insertAll(any())
        assertEquals(localBook, bookDao.getAudiobooks().single())
    }

    @Test
    fun `confirmed successful empty library may replace an empty cache`() = runTest {
        whenever(bookDao.getAudiobooks()).thenReturn(emptyList())
        whenever(libraryRepository.getLibraryById(libraryId)).thenReturn(library(itemCount = 0))
        whenever(service.retrieveAlbumPage("1", 0)).thenReturn(emptyPage())

        assertEquals(
            LibraryBookSyncStatus.SUCCESS_VALID_EMPTY_LIBRARY,
            repository.refreshDataPaginated(context, libraryId, "1"),
        )

        verify(bookDao, never()).removeAll(any())
        verify(bookDao, never()).insertAll(any())
    }

    @Test
    fun `empty response with a nonzero known count is not reported as success`() = runTest {
        whenever(bookDao.getAudiobooks()).thenReturn(emptyList())
        whenever(libraryRepository.getLibraryById(libraryId)).thenReturn(library(itemCount = 1))
        whenever(service.retrieveAlbumPage("1", 0)).thenReturn(emptyPage())

        assertEquals(
            LibraryBookSyncStatus.INVALID_EMPTY_RESPONSE,
            repository.refreshDataPaginated(context, libraryId, "1"),
        )
    }

    private fun emptyPage() = PlexMediaContainerWrapper(
        PlexMediaContainer(totalSize = 0, size = 0, offset = 0),
    )

    private fun library(itemCount: Int) = Library(
        id = libraryId,
        accountId = "plex:account:1",
        serverId = "server-1",
        serverName = "Test",
        name = "Audiobooks",
        type = "artist",
        lastSyncedAt = 1L,
        itemCount = itemCount,
        isActive = true,
    )
}
