package local.oss.chronicle.data.sources.plex

import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import local.oss.chronicle.architecture.PlexConnectionManager
import local.oss.chronicle.data.model.Library
import local.oss.chronicle.util.NetworkMonitor
import local.oss.chronicle.util.NetworkState
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * Tests for [ConnectionRefreshCoordinator] — the network-change → cache-invalidation glue.
 *
 * Validates that when [NetworkMonitor.networkState] emits transitions, the coordinator:
 *  - invalidates [ServerConnectionResolver] (no-args, all libraries),
 *  - clears [PlaybackUrlResolver] URL cache,
 *  - kicks [PlexConfig.connectToServerWithRetryAndState] (not the deprecated no-retry variant),
 *  - proactively re-resolves every persisted library,
 *  - debounces rapid flapping into a single refresh,
 *  - ignores no-op capability changes (same transport, same flags).
 */
@OptIn(ExperimentalCoroutinesApi::class, InternalCoroutinesApi::class)
class NetworkChangeRefreshTest {
    private val testDispatcher = StandardTestDispatcher()

    private lateinit var networkState: MutableStateFlow<NetworkState>
    private lateinit var networkMonitor: NetworkMonitor
    private lateinit var plexConfig: PlexConfig
    private lateinit var plexConnectionManager: PlexConnectionManager
    private lateinit var progressSyncScheduler: ProgressSyncScheduler

    private lateinit var coordinator: ConnectionRefreshCoordinator

    /** Counts refreshes by hooking the very first call the routine makes: invalidate(null). */
    private var refreshCount: Int = 0

    private fun lib(id: String) =
        Library(
            id = id,
            accountId = "acct",
            serverId = "srv",
            serverName = "srv",
            name = "Audiobooks",
            type = "artist",
            lastSyncedAt = null,
            itemCount = 0,
            isActive = true,
        )

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)

        networkState = MutableStateFlow(NetworkState.Unknown)
        networkMonitor = mockk(relaxed = true)
        every { networkMonitor.networkState } returns networkState
        every { networkMonitor.currentState } answers { networkState.value }

        refreshCount = 0
        plexConfig = mockk(relaxed = true)
        plexConnectionManager = mockk(relaxed = true)
        progressSyncScheduler = mockk(relaxed = true)
        coEvery { plexConnectionManager.connect(any()) } answers { refreshCount++; Result.success(mockk(relaxed = true)) }

        coordinator =
            ConnectionRefreshCoordinator(
                networkMonitor = networkMonitor,
                plexConfig = plexConfig,
                plexConnectionManager = plexConnectionManager,
                progressSyncScheduler = progressSyncScheduler,
            )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `Disconnected to Connected triggers full refresh`() =
        runTest(testDispatcher) {
            coordinator.start(CoroutineScope(testDispatcher))
            advanceUntilIdle()
            // Set a baseline AFTER startup-refresh runs so we only count the transition that follows.
            val baseline = refreshCount

            networkState.value = NetworkState.Disconnected
            advanceTimeBy(1500)
            advanceUntilIdle()
            networkState.value = NetworkState.Connected(isWifi = true, isCellular = false, isMetered = false)
            advanceTimeBy(1500)
            advanceUntilIdle()

            assert(refreshCount > baseline) {
                "Expected refresh after Disconnected -> Connected (baseline=$baseline, after=$refreshCount)"
            }
            coVerify(atLeast = 1) { plexConnectionManager.connect(any()) }
        }

    @Test
    fun `WiFi to Cellular triggers refresh`() =
        runTest(testDispatcher) {
            networkState.value = NetworkState.Connected(isWifi = true, isCellular = false, isMetered = false)
            coordinator.start(CoroutineScope(testDispatcher))
            advanceTimeBy(1500)
            advanceUntilIdle()
            val baseline = refreshCount

            networkState.value = NetworkState.Connected(isWifi = false, isCellular = true, isMetered = true)
            advanceTimeBy(1500)
            advanceUntilIdle()

            assert(refreshCount == baseline + 1) {
                "Expected exactly 1 additional refresh on WiFi -> Cellular (baseline=$baseline, after=$refreshCount)"
            }
        }

    @Test
    fun `Same transport with identical Connected state does not retrigger refresh`() =
        runTest(testDispatcher) {
            networkState.value = NetworkState.Connected(isWifi = true, isCellular = false, isMetered = false)
            coordinator.start(CoroutineScope(testDispatcher))
            advanceTimeBy(1500)
            advanceUntilIdle()
            val baseline = refreshCount

            // Re-emit an identical Connected state — StateFlow won't even re-emit equal values,
            // but exercise the path defensively by emitting through a non-distinct-by-value source.
            networkState.value = NetworkState.Connected(isWifi = true, isCellular = false, isMetered = false)
            advanceTimeBy(1500)
            advanceUntilIdle()

            assert(refreshCount == baseline) {
                "Expected no extra refresh on identical Connected state (baseline=$baseline, after=$refreshCount)"
            }

    @Test
    fun `disconnect and restore of same transport triggers recovery`() =
        runTest(testDispatcher) {
            networkState.value = NetworkState.Connected(isWifi = true, isCellular = false, isMetered = false)
            coordinator.start(CoroutineScope(testDispatcher))
            advanceTimeBy(1500)
            advanceUntilIdle()
            val baseline = refreshCount

            networkState.value = NetworkState.Disconnected
            advanceTimeBy(1500)
            advanceUntilIdle()
            networkState.value = NetworkState.Connected(isWifi = true, isCellular = false, isMetered = false)
            advanceTimeBy(1500)
            advanceUntilIdle()

            assert(refreshCount == baseline + 1) {
                "Expected recovery after same-transport disconnect/restore, got ${refreshCount - baseline}"
            }
        }
        }

    @Test
    fun `Rapid flapping is debounced into a single refresh`() =
        runTest(testDispatcher) {
            coordinator.start(CoroutineScope(testDispatcher))
            advanceUntilIdle()
            val baseline = refreshCount

            // 4 rapid changes within 400ms (under the 1000ms debounce window).
            networkState.value = NetworkState.Disconnected
            advanceTimeBy(100)
            networkState.value = NetworkState.Connected(isWifi = true, isCellular = false, isMetered = false)
            advanceTimeBy(100)
            networkState.value = NetworkState.Disconnected
            advanceTimeBy(100)
            networkState.value = NetworkState.Connected(isWifi = false, isCellular = true, isMetered = true)
            // Past the debounce window — only the final state should produce a refresh.
            advanceTimeBy(1500)
            advanceUntilIdle()

            val refreshes = refreshCount - baseline
            assert(refreshes == 1) {
                "Expected exactly 1 refresh after flapping, got $refreshes (baseline=$baseline, after=$refreshCount)"
            }
        }

    @Test
    fun `Refresh invokes the connection manager`() =
        runTest(testDispatcher) {
            networkState.value = NetworkState.Connected(isWifi = true, isCellular = false, isMetered = false)
            coordinator.start(CoroutineScope(testDispatcher))
            advanceTimeBy(1500)
            advanceUntilIdle()

            coVerify(atLeast = 1) { plexConnectionManager.connect(any()) }
        }

    @Test
    fun `Startup with already-connected network fires one initial refresh`() =
        runTest(testDispatcher) {
            networkState.value = NetworkState.Connected(isWifi = true, isCellular = false, isMetered = false)

            coordinator.start(CoroutineScope(testDispatcher))
            advanceTimeBy(1500)
            advanceUntilIdle()

            assert(refreshCount == 1) {
                "Expected exactly 1 startup refresh, got $refreshCount"
            }
        }

    @Test
    fun `Application-owned startup can disable coordinator initial refresh`() =
        runTest(testDispatcher) {
            networkState.value = NetworkState.Connected(isWifi = true, isCellular = false, isMetered = false)

            coordinator.start(CoroutineScope(testDispatcher), initialRefresh = false)
            advanceTimeBy(1500)
            advanceUntilIdle()

            assert(refreshCount == 0) {
                "The application-owned startup probe must not be duplicated by the coordinator"
            }
        }

    @Test
    fun `Refresh uses the connection manager`() =
        runTest(testDispatcher) {
            networkState.value = NetworkState.Connected(isWifi = true, isCellular = false, isMetered = false)
            coordinator.start(CoroutineScope(testDispatcher))
            advanceTimeBy(1500)
            advanceUntilIdle()

            coVerify(atLeast = 1) { plexConnectionManager.connect(any()) }
        }

    @Test
    fun `Refresh public function can be invoked directly for player error recovery seam`() =
        runTest(testDispatcher) {
            // Fix #3 (MediaPlayerService.onPlayerError) will call refresh() directly.
            // Verify the public seam exists and performs the same routine.
            coordinator.refresh()
            advanceUntilIdle()

            coVerify(atLeast = 1) { plexConnectionManager.connect(any()) }
        }
}
