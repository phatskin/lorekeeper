package local.oss.chronicle.features.player

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import local.oss.chronicle.data.local.BookRepository
import local.oss.chronicle.data.local.ITrackRepository
import local.oss.chronicle.data.local.PrefsRepo
import local.oss.chronicle.data.model.Audiobook
import local.oss.chronicle.data.model.Chapter
import local.oss.chronicle.data.model.MediaItemTrack
import local.oss.chronicle.data.model.asChapterList
import local.oss.chronicle.data.sources.plex.DownloadedMediaLocator
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class NowPlayingPersistenceTest {
    private val dispatcher = StandardTestDispatcher()
    private lateinit var bookRepository: BookRepository
    private lateinit var trackRepository: ITrackRepository
    private lateinit var prefsRepo: PrefsRepo

    private val book =
        Audiobook(
            id = "plex:book",
            libraryId = "plex:library",
            source = 1L,
            title = "Offline Book",
            author = "Author",
            duration = 20_000L,
            lastViewedAt = 200L,
        )

    private val tracks =
        listOf(
            MediaItemTrack(id = "plex:first", parentKey = book.id, duration = 10_000L, lastViewedAt = 100L),
            MediaItemTrack(
                id = "plex:second",
                parentKey = book.id,
                title = "Second track",
                duration = 10_000L,
                progress = 2_500L,
                lastViewedAt = 200L,
            ),
        )

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        bookRepository = mockk(relaxed = true)
        trackRepository = mockk(relaxed = true)
        prefsRepo = mockk(relaxed = true)
        every { prefsRepo.cachedMediaDir } returns File(System.getProperty("java.io.tmpdir") ?: ".")
        coEvery { bookRepository.getMostRecentlyPlayed() } returns book
        coEvery { trackRepository.getTracksForAudiobookAsync(book.id) } returns tracks
        coEvery { trackRepository.getPersistedTracksForAudiobookAsync(book.id) } returns tracks
        coEvery {
            bookRepository.getPersistedChaptersForBook(
                book.id,
                setOf("plex:first", "plex:second"),
            )
        } returns emptyList()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `restore rehydrates active track and stays paused until explicit play`() =
        runTest {
            val controller = PlaybackStateController(bookRepository, prefsRepo, trackRepository)

            val restored = controller.restorePersistedState()

            assertEquals(true, restored)
            assertEquals(book.id, controller.currentState.audiobook?.id)
            assertEquals("plex:second", controller.currentState.currentTrack?.id)
            assertEquals(2_500L, controller.currentState.currentTrackPositionMs)
            assertFalse(controller.currentState.isPlaying)
            assertEquals("Offline Book", controller.nowPlaying.value?.title)
            assertEquals("Author", controller.nowPlaying.value?.author)
            assertEquals(2_500L, controller.nowPlaying.value?.positionMs)
        }

    @Test
    fun `now playing publication does not rediscover local file on every position update`() =
        runTest {
            val locator = mockk<DownloadedMediaLocator>()
            io.mockk.every { locator.locate(any()) } throws AssertionError("filesystem lookup is not a progress tick operation")
            val controller = PlaybackStateController(bookRepository, prefsRepo, downloadedMediaLocator = locator)
            val localTracks = tracks.map { it.copy(cached = true) }

            controller.loadAudiobook(book, localTracks, localTracks.asChapterList(book.id))
            controller.updatePosition(1, 3_500L)

            assertEquals(true, controller.nowPlaying.value?.isLocallyAvailable)
            io.mockk.verify(exactly = 0) { locator.locate(any()) }
        }

    @Test
    fun `restored paused state hydrates chapter and percentages from persisted data`() =
        runTest {
            val restoredBook = book.copy(progress = 12_500L)
            val chapter = Chapter(
                bookId = restoredBook.id,
                trackId = "plex:second",
                index = 1,
                title = "Chapter 2",
                startTimeOffset = 0L,
                endTimeOffset = 10_000L,
            )
            coEvery { bookRepository.getMostRecentlyPlayed() } returns restoredBook
            coEvery {
                bookRepository.getPersistedChaptersForBook(
                    restoredBook.id,
                    setOf("plex:first", "plex:second"),
                )
            } returns listOf(chapter)
            coEvery { trackRepository.getPersistedTracksForAudiobookAsync(restoredBook.id) } returns tracks

            val controller = PlaybackStateController(bookRepository, prefsRepo, trackRepository)
            assertEquals(true, controller.restorePersistedState())

            val state = controller.currentState
            assertEquals(false, state.isPlaying)
            assertEquals("Chapter 2", state.currentChapter?.title)
            assertEquals(2_500L, state.currentChapterPositionMs)
            assertEquals(10_000L, state.currentChapterDurationMs)
            assertEquals(0.625f, state.bookProgress)
            assertEquals(0.25f, state.chapterProgress)
            coVerify(exactly = 0) { trackRepository.getTracksForAudiobookAsync(book.id) }
        }

    @Test
    fun `restored remote book uses persisted tracks without Plex access`() =
        runTest {
            val remoteBook = book.copy(isCached = false, progress = 12_500L)
            coEvery { bookRepository.getMostRecentlyPlayed() } returns remoteBook
            coEvery { trackRepository.getPersistedTracksForAudiobookAsync(remoteBook.id) } returns tracks

            val controller = PlaybackStateController(bookRepository, prefsRepo, trackRepository)
            assertEquals(true, controller.restorePersistedState())
            assertEquals(remoteBook.id, controller.currentState.audiobook?.id)
            assertEquals(false, controller.currentState.isPlaying)
            coVerify(exactly = 0) { trackRepository.getTracksForAudiobookAsync(remoteBook.id) }
        }
}
