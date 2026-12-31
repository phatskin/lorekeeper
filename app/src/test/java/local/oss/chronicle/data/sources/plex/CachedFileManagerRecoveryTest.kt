package local.oss.chronicle.data.sources.plex

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import com.tonyodev.fetch2.Download
import com.tonyodev.fetch2.Error
import com.tonyodev.fetch2.Fetch
import com.tonyodev.fetch2.FetchConfiguration
import com.tonyodev.fetch2.Request
import com.tonyodev.fetch2core.Func
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import local.oss.chronicle.architecture.PlexConnectionRequestReason
import local.oss.chronicle.architecture.PlexConnectionRoute
import local.oss.chronicle.architecture.PlexCredential
import local.oss.chronicle.architecture.PlexRequestContext
import local.oss.chronicle.architecture.PlexRequestContextProvider
import local.oss.chronicle.architecture.PlexRequestContextResult
import local.oss.chronicle.data.local.ChapterDao
import local.oss.chronicle.data.local.IBookRepository
import local.oss.chronicle.data.local.ITrackRepository
import local.oss.chronicle.data.local.LibraryRepository
import local.oss.chronicle.data.local.PrefsRepo
import local.oss.chronicle.data.model.Audiobook
import local.oss.chronicle.data.model.Library
import local.oss.chronicle.data.model.MediaItemTrack
import local.oss.chronicle.features.download.DownloadStatus
import local.oss.chronicle.util.NetworkMonitor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = "src/test/AndroidManifest.xml")
class CachedFileManagerRecoveryTest {
    private val dispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        unmockkObject(DownloadRequestFactory)
    }

    @Test
    fun `offline pending download is replayed by the production recovery observer`() = runTest {
        val bookId = "plex:42"
        val track = MediaItemTrack(
            id = "plex:4201",
            parentKey = bookId,
            libraryId = "plex:library:1",
            title = "Chapter 1",
            media = "/library/parts/4201/file.mp3",
            size = 100L,
        )
        val audiobook = Audiobook(
            id = bookId,
            libraryId = track.libraryId,
            source = 1L,
            title = "Offline book",
        )
        val library = Library(
            id = track.libraryId,
            accountId = "account",
            serverId = "server",
            serverName = "server",
            name = "Audiobooks",
            type = "artist",
            lastSyncedAt = null,
            itemCount = 1,
            isActive = true,
        )
        val context = ApplicationProvider.getApplicationContext<Context>()
        val applicationContext = object : ContextWrapper(context) {
            override fun registerReceiver(
                receiver: android.content.BroadcastReceiver?,
                filter: IntentFilter?,
                flags: Int,
            ): Intent? = null

            override fun checkSelfPermission(permission: String): Int = PackageManager.PERMISSION_GRANTED

            override fun checkPermission(permission: String, pid: Int, uid: Int): Int =
                PackageManager.PERMISSION_GRANTED
        }
        val sharedPreferences = context.getSharedPreferences("recovery-test", Context.MODE_PRIVATE)
        sharedPreferences.edit().clear().commit()

        val connected = MutableSharedFlow<local.oss.chronicle.util.NetworkState.Connected>(extraBufferCapacity = 1)
        val networkMonitor = mockk<NetworkMonitor>()
        every { networkMonitor.awaitNetworkAvailable() } returns connected
        every { networkMonitor.networkGeneration } returns 11L

        val fetch = mockk<Fetch>(relaxed = true)
        every { fetch.fetchConfiguration } returns mockk<FetchConfiguration>(relaxed = true)
        every { fetch.isClosed } returns false
        every { fetch.getDownloads(any()) } answers {
            firstArg<Func<List<Download>>>().call(emptyList())
            fetch
        }
        every { fetch.getDownloadsInGroup(any(), any()) } answers {
            secondArg<Func<List<Download>>>().call(emptyList())
            fetch
        }
        every { fetch.addListener(any()) } returns fetch

        val trackRepository = mockk<ITrackRepository>(relaxed = true)
        coEvery { trackRepository.getPersistedTracksForAudiobookAsync(bookId) } returns listOf(track)
        val bookRepository = mockk<IBookRepository>(relaxed = true)
        coEvery { bookRepository.getAudiobookAsync(bookId) } returns audiobook
        val libraryRepository = mockk<LibraryRepository>(relaxed = true)
        coEvery { libraryRepository.getLibraryById(track.libraryId) } returns library
        val prefsRepo = mockk<PrefsRepo>(relaxed = true)
        val chapterDao = mockk<ChapterDao>(relaxed = true)
        val locator = mockk<DownloadedMediaLocator>(relaxed = true)
        val missingFile = File(context.cacheDir, "missing-${System.nanoTime()}.mp3")
        val inspection = CachedFileLocator.Inspection(
            expectedFile = missingFile,
            observedFile = null,
            localFile = null,
        )
        every { locator.destinationFor(track) } returns missingFile
        every { locator.stagingFor(track) } returns File(context.cacheDir, ".partial.mp3")
        every { locator.locate(track) } returns inspection

        val requestContext = PlexRequestContext(
            accountId = "account",
            serverId = "server",
            route = PlexConnectionRoute(
                serverId = "server",
                uri = "https://example.invalid",
                candidateType = "WAN",
                protocol = "https",
                checkedAtMs = 1L,
            ),
            credential = PlexCredential.from("test-credential")!!,
        )
        val contextProvider = mockk<PlexRequestContextProvider>()
        coEvery {
            contextProvider.getContext(
                serverId = "server",
                libraryId = track.libraryId,
                reason = PlexConnectionRequestReason.DOWNLOAD_ACQUISITION,
            )
        } returnsMany listOf(
            PlexRequestContextResult.Failure(
                reason = local.oss.chronicle.architecture.PlexRequestFailureReason.OFFLINE,
                message = "offline",
            ),
            PlexRequestContextResult.Success(requestContext),
        )

        mockkObject(DownloadRequestFactory)
        every {
            DownloadRequestFactory.create(
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
            )
        } returns mockk<Request>(relaxed = true)
        every { fetch.enqueue(any<List<Request>>(), any()) } answers {
            secondArg<Func<List<Pair<Request, Error>>>>().call(emptyList())
            fetch
        }

        val manager = CachedFileManager(
            fetch = fetch,
            prefsRepo = prefsRepo,
            trackRepository = trackRepository,
            bookRepository = bookRepository,
            plexRequestContextProvider = contextProvider,
            libraryRepository = libraryRepository,
            downloadedMediaLocator = locator,
            applicationContext = applicationContext,
            chapterDao = chapterDao,
            sharedPreferences = sharedPreferences,
            networkMonitor = networkMonitor,
        )

        manager.downloadTracks(bookId, audiobook.title)
        runCurrent()
        assertEquals(DownloadStatus.WAITING_NETWORK, manager.downloadStates.value[bookId]?.status)

        connected.emit(local.oss.chronicle.util.NetworkState.Connected(isWifi = true, isMetered = false))
        runCurrent()

        verify(timeout = 2_000) { fetch.enqueue(any<List<Request>>(), any()) }
        assertEquals(DownloadStatus.QUEUED, manager.downloadStates.value[bookId]?.status)
        assertTrue(sharedPreferences.getStringSet("chronicle.pending_download_recovery", emptySet()).orEmpty().contains(bookId))
    }
}
