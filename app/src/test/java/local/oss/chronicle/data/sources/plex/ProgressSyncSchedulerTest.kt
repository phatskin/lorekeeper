package local.oss.chronicle.data.sources.plex

import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.Operation
import androidx.work.WorkContinuation
import androidx.work.WorkManager
import kotlinx.coroutines.test.runTest
import local.oss.chronicle.data.local.LibraryRepository
import local.oss.chronicle.data.local.ProgressSyncStateEntity
import local.oss.chronicle.data.model.Library
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mock
import org.mockito.MockitoAnnotations
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class ProgressSyncSchedulerTest {
    @Mock
    private lateinit var workManager: WorkManager

    @Mock
    private lateinit var continuation: WorkContinuation

    @Mock
    private lateinit var operation: Operation

    @Mock
    private lateinit var libraryRepository: LibraryRepository

    @Mock
    private lateinit var stateStore: ProgressSyncStateStore

    private lateinit var scheduler: ProgressSyncScheduler

    @Before
    fun setUp() = runTest {
        MockitoAnnotations.openMocks(this@ProgressSyncSchedulerTest)
        whenever(workManager.beginUniqueWork(any<String>(), eq(ExistingWorkPolicy.REPLACE), any<OneTimeWorkRequest>()))
            .thenReturn(continuation)
        whenever(continuation.enqueue()).thenReturn(operation)
        whenever(libraryRepository.getLibraryById(any())).thenReturn(
            Library(
                id = "plex:library:ordering",
                accountId = "plex:account:test",
                serverId = "server:test",
                serverName = "Test",
                name = "Test",
                type = "artist",
                lastSyncedAt = null,
                itemCount = 0,
                isActive = true,
            ),
        )
        whenever(stateStore.persistIntent(
            serverId = any(),
            accountId = any(),
            libraryId = any(),
            bookId = any(),
            trackId = any(),
            localPositionMs = any(),
            localBookPositionMs = any(),
            localActivityAtMs = any(),
            playbackState = any(),
            writeSource = any(),
            verifyAfterWrite = any(),
        )).thenAnswer { invocation ->
            ProgressSyncStateEntity(
                syncKey = "plex|server:test|plex:account:test|plex:library:ordering|${invocation.getArgument<String>(4)}",
                serverId = "server:test",
                accountId = "plex:account:test",
                libraryId = invocation.getArgument(2),
                bookId = invocation.getArgument(3),
                trackId = invocation.getArgument(4),
                localPositionMs = invocation.getArgument(5),
                localBookPositionMs = invocation.getArgument(6),
                localActivityAtMs = invocation.getArgument(7),
                intentRevision = 1L,
                pendingIntentRevision = 1L,
                pendingPositionMs = invocation.getArgument(5),
                pendingBookPositionMs = invocation.getArgument(6),
                pendingPlaybackState = invocation.getArgument(8),
                pendingWriteSource = invocation.getArgument(9),
                verifyAfterWrite = invocation.getArgument(10),
            )
        }
        scheduler = ProgressSyncScheduler(workManager, libraryRepository, stateStore)
    }

    @Test
    fun `local conflict reconciliation is queued as network constrained unique work`() = runTest {
        assertTrue(
            scheduler.enqueue(
                trackId = "plex:17",
                playbackState = "paused",
                trackProgressMs = 2_059_000L,
                bookProgressMs = 25_000_000L,
                libraryId = "plex:library:1",
                savedAtMs = 123_000L,
            ),
        )

        verify(workManager).beginUniqueWork(any<String>(), eq(ExistingWorkPolicy.REPLACE), any<OneTimeWorkRequest>())
        verify(continuation).enqueue()
    }

    @Test
    fun `ordering identity includes library and track`() = runTest {
        scheduler.enqueue(
            trackId = "plex:track-ordering",
            playbackState = "paused",
            trackProgressMs = 1_000L,
            bookProgressMs = 1_000L,
            libraryId = "plex:library:ordering",
            savedAtMs = 100L,
        )

        verify(workManager).beginUniqueWork(
            eq("plex|server:test|plex:account:test|plex:library:ordering|plex:track-ordering"),
            eq(ExistingWorkPolicy.REPLACE),
            any<OneTimeWorkRequest>(),
        )
    }
}
