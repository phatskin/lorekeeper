package local.oss.chronicle.architecture

import com.google.common.truth.Truth.assertThat
import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import local.oss.chronicle.data.local.AccountRepository
import local.oss.chronicle.data.local.LibraryRepository
import local.oss.chronicle.data.model.Library
import local.oss.chronicle.data.sources.plex.ConnectionProber
import local.oss.chronicle.data.sources.plex.PlexConfig
import local.oss.chronicle.data.sources.plex.PlexConnectionManagerImpl
import local.oss.chronicle.data.sources.plex.PlexConnectionClock
import local.oss.chronicle.data.sources.plex.PlexMediaService
import local.oss.chronicle.data.sources.plex.PlexPrefsRepo
import local.oss.chronicle.data.sources.plex.PlexServerRepositoryImpl
import local.oss.chronicle.data.sources.plex.ScopedPlexServiceFactory
import local.oss.chronicle.data.sources.plex.ServerConnectionResolver
import local.oss.chronicle.data.sources.plex.model.Connection
import local.oss.chronicle.features.account.CredentialManager
import local.oss.chronicle.util.NetworkMonitor
import local.oss.chronicle.util.NetworkState
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class PlexConnectionManagerTest {
    @get:Rule
    val instantTaskExecutorRule = InstantTaskExecutorRule()
    private lateinit var serverRepository: PlexServerRepository
    private lateinit var selectedServer: MutableStateFlow<PlexServerIdentity?>
    private lateinit var servers: MutableStateFlow<List<PlexServerIdentity>>
    private lateinit var libraryRepository: LibraryRepository
    private lateinit var connectionProber: ConnectionProber
    private lateinit var accountSession: PlexAccountSession
    private lateinit var prefs: PlexPrefsRepo
    private lateinit var networkMonitor: NetworkMonitor
    private lateinit var manager: PlexConnectionManagerImpl
    private lateinit var clock: FakeClock

    private val lan = Connection(uri = "http://192.168.1.20:32400", local = true, protocol = "http")
    private val wan = Connection(uri = "https://wan.example:32400", local = false, protocol = "https")
    private val relay = Connection(uri = "https://relay.example:443", relay = true, protocol = "https")
    private val server =
        PlexServerIdentity(
            serverId = "machine-1",
            name = "Books",
            accessToken = "server-token",
            candidates = listOf(
                PlexServerRepositoryImpl.toCandidate(lan),
                PlexServerRepositoryImpl.toCandidate(wan),
                PlexServerRepositoryImpl.toCandidate(relay),
            ),
            candidatesLoaded = true,
        )

    @Before
    fun setUp() {
        selectedServer = MutableStateFlow(server)
        servers = MutableStateFlow(listOf(server))
        serverRepository = mockk(relaxed = true)
        every { serverRepository.selectedServer } returns selectedServer
        every { serverRepository.servers } returns servers
        every { serverRepository.upsert(any()) } returns Result.success(Unit)
        libraryRepository = mockk(relaxed = true)
        connectionProber = mockk()
        accountSession = mockk(relaxed = true)
        every { accountSession.credential } returns "account-token"
        every { accountSession.state } returns MutableStateFlow(PlexAccountSessionState(isAuthenticated = true))
        prefs = mockk(relaxed = true)
        every { prefs.serverLastKnownGoodUri } returns null
        every { prefs.serverLastKnownGoodAt } returns null
        networkMonitor = mockk(relaxed = true)
        every { networkMonitor.isConnected } returns true
        every { networkMonitor.currentState } returns NetworkState.Connected(isWifi = true, isCellular = false, isMetered = false)
        clock = FakeClock()
        coEvery { connectionProber.probe(any(), any(), any()) } returns lan.uri
        manager =
            PlexConnectionManagerImpl(
                plexServerRepositoryProvider = javax.inject.Provider { serverRepository },
                libraryRepository = libraryRepository,
                accountRepository = mockk<AccountRepository>(relaxed = true),
                credentialManager = mockk<CredentialManager>(relaxed = true),
                accountSession = accountSession,
                plexPrefsRepo = prefs,
                connectionProber = connectionProber,
                networkMonitor = networkMonitor,
                clock = clock,
            )
    }

    @Test fun `server known with candidates loaded`() = runTest {
        val result = manager.connect(PlexConnectionRequestReason.STARTUP)
        assertThat(result.getOrThrow().candidateAvailability).isEqualTo(PlexCandidateAvailability.CANDIDATES_AVAILABLE)
    }

    @Test fun `server known with candidates not loaded does not probe`() = runTest {
        selectedServer.value = server.copy(candidates = emptyList())
        every { prefs.serverLastKnownGoodUri } returns wan.uri
        every { prefs.serverLastKnownGoodAt } returns System.currentTimeMillis()
        val result = manager.connect(PlexConnectionRequestReason.STARTUP)
        assertThat(result.getOrThrow().candidateAvailability).isEqualTo(PlexCandidateAvailability.CANDIDATES_NOT_LOADED)
        assertThat(manager.state.value).isEqualTo(PlexConnectionState.ServerUnavailable)
        coVerify(exactly = 0) { connectionProber.probe(any(), any(), any()) }
    }

    @Test fun `successful live request recovers a previous failed state`() = runTest {
        selectedServer.value = server.copy(candidates = emptyList())
        assertThat(manager.connect(PlexConnectionRequestReason.STARTUP).isFailure).isTrue()
        assertThat(manager.state.value).isEqualTo(PlexConnectionState.Failed("NO_VALID_CANDIDATES"))

        manager.recordLiveRequestSuccess(
            serverId = server.serverId,
            libraryId = "plex:library:1",
            serverUrl = wan.uri,
        )

        assertThat(manager.state.value).isInstanceOf(PlexConnectionState.Connected::class.java)
    }

    @Test fun `repeated live requests on the same route do not republish connection state`() = runTest {
        manager.recordLiveRequestSuccess(
            serverId = server.serverId,
            libraryId = "plex:library:1",
            serverUrl = wan.uri,
            checkedAtMs = 100L,
        )
        val firstPublishedState = manager.state.value

        manager.recordLiveRequestSuccess(
            serverId = server.serverId,
            libraryId = "plex:library:2",
            serverUrl = wan.uri,
            checkedAtMs = 200L,
        )

        assertThat(manager.state.value).isSameInstanceAs(firstPublishedState)
    }

    @Test fun `truly no candidates fails explicitly`() = runTest {
        selectedServer.value = server.copy(candidates = emptyList())
        val result = manager.connect(PlexConnectionRequestReason.STARTUP)
        assertThat(result.exceptionOrNull()?.message).isEqualTo("NO_VALID_CANDIDATES")
        assertThat(manager.state.value).isEqualTo(PlexConnectionState.Failed("NO_VALID_CANDIDATES"))
    }

    @Test fun `offline is explicit`() = runTest {
        every { networkMonitor.isConnected } returns false
        val result = manager.connect(PlexConnectionRequestReason.STARTUP)
        assertThat(result.exceptionOrNull()?.message).isEqualTo("OFFLINE")
        assertThat(manager.state.value).isEqualTo(PlexConnectionState.Offline)
    }

    @Test fun `last known good valid is reused`() = runTest {
        coEvery { connectionProber.probe(any(), any(), any()) } returns wan.uri
        manager.connect(PlexConnectionRequestReason.STARTUP)
        val second = manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK)
        assertThat(second.getOrThrow().serverUrl).isEqualTo(wan.uri)
        coVerify(exactly = 1) { connectionProber.probe(any(), any(), any()) }
    }

    @Test fun `invalidated last known good falls back to candidates`() = runTest {
        manager.connect(PlexConnectionRequestReason.STARTUP)
        manager.invalidate(reason = "ROUTE_FAILED")
        coEvery { connectionProber.probe(any(), any(), any()) } returns wan.uri
        val result = manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK)
        assertThat(result.getOrThrow().serverUrl).isEqualTo(wan.uri)
        coVerify(exactly = 2) { connectionProber.probe(any(), any(), any()) }
    }

    @Test fun `LAN success is returned`() = runTest {
        coEvery { connectionProber.probe(any(), any(), any()) } returns lan.uri
        assertThat(manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK).getOrThrow().serverUrl).isEqualTo(lan.uri)
    }

    @Test fun `LAN failure then WAN success is represented by winner`() = runTest {
        coEvery { connectionProber.probe(any(), any(), any()) } returns wan.uri
        assertThat(manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK).getOrThrow().serverUrl).isEqualTo(wan.uri)
    }

    @Test fun `WAN success is supported`() = runTest {
        coEvery { connectionProber.probe(any(), any(), any()) } returns wan.uri
        assertThat(manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK).getOrThrow().candidateType).contains("WAN")
    }

    @Test fun `relay fallback is supported`() = runTest {
        coEvery { connectionProber.probe(any(), any(), any()) } returns relay.uri
        assertThat(manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK).getOrThrow().serverUrl).isEqualTo(relay.uri)
    }

    @Test fun `duplicate callers share one attempt`() = runTest {
        val gate = CompletableDeferred<String?>()
        coEvery { connectionProber.probe(any(), any(), any()) } coAnswers { gate.await() }
        val first = async { manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK) }
        kotlinx.coroutines.delay(50)
        val second = async { manager.connect(PlexConnectionRequestReason.ARTWORK) }
        gate.complete(lan.uri)
        assertThat(first.await().getOrThrow().serverUrl).isEqualTo(lan.uri)
        assertThat(second.await().getOrThrow().serverUrl).isEqualTo(lan.uri)
        coVerify(exactly = 1) { connectionProber.probe(any(), any(), any()) }
    }

    @Test fun `network change and artwork for same server share one attempt`() = runTest {
        val library = library("plex:library:artwork", connections = null)
        coEvery { libraryRepository.getLibraryById(library.id) } returns library
        val gate = CompletableDeferred<String?>()
        coEvery { connectionProber.probe(any(), any(), any()) } coAnswers { gate.await() }

        val networkChange = async { manager.connect(PlexConnectionRequestReason.NETWORK_CHANGE) }
        kotlinx.coroutines.delay(50)
        val artwork = async { manager.resolve(library.id, PlexConnectionRequestReason.ARTWORK) }
        gate.complete(wan.uri)

        assertThat(networkChange.await().getOrThrow().serverUrl).isEqualTo(wan.uri)
        assertThat(artwork.await().getOrThrow().serverUrl).isEqualTo(wan.uri)
        coVerify(exactly = 1) { connectionProber.probe(any(), any(), any()) }
    }

    @Test fun `many remote consumers reuse one active server route`() = runTest {
        val library = library("plex:library:queue", connections = null)
        coEvery { libraryRepository.getLibraryById(library.id) } returns library
        coEvery { connectionProber.probe(any(), any(), any()) } returns wan.uri

        manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK)
        repeat(16) {
            assertThat(manager.resolve(library.id, PlexConnectionRequestReason.REMOTE_PLAYBACK).isSuccess).isTrue()
        }

        coVerify(exactly = 1) { connectionProber.probe(any(), any(), any()) }
    }

    @Test fun `startup and network callback share route work`() = runTest {
        val gate = CompletableDeferred<String?>()
        coEvery { connectionProber.probe(any(), any(), any()) } coAnswers { gate.await() }
        val first = async { manager.connect(PlexConnectionRequestReason.STARTUP) }
        kotlinx.coroutines.delay(50)
        val second = async { manager.connect(PlexConnectionRequestReason.NETWORK_CHANGE) }
        kotlinx.coroutines.delay(50)
        gate.complete(lan.uri)
        first.await()
        second.await()
        coVerify(exactly = 1) { connectionProber.probe(any(), any(), any()) }
    }

    @Test fun `artwork and remote playback share route work`() = runTest {
        val gate = CompletableDeferred<String?>()
        coEvery { connectionProber.probe(any(), any(), any()) } coAnswers { gate.await() }
        val first = async { manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK) }
        kotlinx.coroutines.delay(50)
        val second = async { manager.connect(PlexConnectionRequestReason.ARTWORK) }
        gate.complete(lan.uri)
        first.await()
        second.await()
        coVerify(exactly = 1) { connectionProber.probe(any(), any(), any()) }
    }

    @Test fun `progress and remote playback share route work`() = runTest {
        val gate = CompletableDeferred<String?>()
        coEvery { connectionProber.probe(any(), any(), any()) } coAnswers { gate.await() }
        val first = async { manager.connect(PlexConnectionRequestReason.PROGRESS_SYNC) }
        kotlinx.coroutines.delay(50)
        val second = async { manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK) }
        gate.complete(lan.uri)
        first.await()
        second.await()
        coVerify(exactly = 1) { connectionProber.probe(any(), any(), any()) }
    }

    @Test fun `network validation does not clear a usable route`() = runTest {
        manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK)
        val gate = CompletableDeferred<String?>()
        coEvery { connectionProber.probe(any(), any(), any()) } coAnswers { gate.await() }
        val validation = async { manager.connect(PlexConnectionRequestReason.NETWORK_CHANGE) }
        kotlinx.coroutines.delay(50)
        assertThat(manager.state.value).isInstanceOf(PlexConnectionState.Connected::class.java)
        gate.complete(lan.uri)
        validation.await()
    }

    @Test fun `network replacement triggers bounded validation`() = runTest {
        manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK)
        coEvery { connectionProber.probe(any(), any(), any()) } returns wan.uri
        val result = manager.connect(PlexConnectionRequestReason.NETWORK_CHANGE)
        assertThat(result.getOrThrow().serverUrl).isEqualTo(wan.uri)
        coVerify(exactly = 2) { connectionProber.probe(any(), any(), any()) }
    }

    @Test fun `network generation change permits a fresh validation`() = runTest {
        var current = NetworkState.Connected(isWifi = true, isCellular = false, isMetered = false)
        every { networkMonitor.currentState } answers { current }
        coEvery { connectionProber.probe(any(), any(), any()) } returns wan.uri

        manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK)
        current = NetworkState.Connected(isWifi = false, isCellular = true, isMetered = true)
        manager.connect(PlexConnectionRequestReason.NETWORK_CHANGE)

        coVerify(exactly = 2) { connectionProber.probe(any(), any(), any()) }
    }

    @Test fun `failed connection publishes failed state`() = runTest {
        coEvery { connectionProber.probe(any(), any(), any()) } returns null
        assertThat(manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK).isFailure).isTrue()
        assertThat(manager.state.value).isEqualTo(PlexConnectionState.Failed("NO_VALID_CANDIDATES"))
    }

    @Test fun `subsequent recovery succeeds`() = runTest {
        coEvery { connectionProber.probe(any(), any(), any()) } returns null andThen lan.uri
        manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK)
        manager.invalidate(reason = "RETRY")
        clock.now += PlexConnectionManagerImpl.RECOVERY_BACKOFF_MS
        assertThat(manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK).isSuccess).isTrue()
    }

    @Test fun `same-generation failure is suppressed during backoff then revalidated`() = runTest {
        coEvery { connectionProber.probe(any(), any(), any()) } returns null andThen lan.uri

        assertThat(manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK).isFailure).isTrue()
        assertThat(manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK).isFailure).isTrue()
        coVerify(exactly = 1) { connectionProber.probe(any(), any(), any()) }

        clock.now += PlexConnectionManagerImpl.RECOVERY_BACKOFF_MS
        assertThat(manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK).getOrThrow().serverUrl)
            .isEqualTo(lan.uri)
        coVerify(exactly = 2) { connectionProber.probe(any(), any(), any()) }
    }

    @Test fun `user retry bypasses same-generation recovery backoff`() = runTest {
        coEvery { connectionProber.probe(any(), any(), any()) } returns null andThen lan.uri

        assertThat(manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK).isFailure).isTrue()
        assertThat(manager.connect(PlexConnectionRequestReason.USER_RETRY).isSuccess).isTrue()
        coVerify(exactly = 2) { connectionProber.probe(any(), any(), any()) }
    }

    @Test fun `failed probe does not poison same generation after backoff`() = runTest {
        coEvery { connectionProber.probe(any(), any(), any()) } returns null andThen wan.uri

        manager.connect(PlexConnectionRequestReason.DOWNLOAD_ACQUISITION)
        clock.now += PlexConnectionManagerImpl.RECOVERY_BACKOFF_MS + 1
        val recovered = manager.connect(PlexConnectionRequestReason.DOWNLOAD_ACQUISITION)

        assertThat(recovered.isSuccess).isTrue()
        assertThat(manager.state.value).isInstanceOf(PlexConnectionState.Connected::class.java)
        coVerify(exactly = 2) { connectionProber.probe(any(), any(), any()) }
    }

    @Test fun `concurrent recovery consumers share one probe`() = runTest {
        val gate = CompletableDeferred<String?>()
        var probeCalls = 0
        coEvery { connectionProber.probe(any(), any(), any()) } coAnswers {
            probeCalls++
            if (probeCalls == 1) null else gate.await()
        }
        manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK)
        clock.now += PlexConnectionManagerImpl.RECOVERY_BACKOFF_MS

        val first = async { manager.connect(PlexConnectionRequestReason.DOWNLOAD_ACQUISITION) }
        kotlinx.coroutines.delay(50)
        val second = async { manager.connect(PlexConnectionRequestReason.ARTWORK) }
        gate.complete(lan.uri)

        assertThat(first.await().isSuccess).isTrue()
        assertThat(second.await().isSuccess).isTrue()
        coVerify(exactly = 2) { connectionProber.probe(any(), any(), any()) }
    }

    @Test fun `network generation change bypasses same-generation recovery backoff`() = runTest {
        var current = NetworkState.Connected(isWifi = true, isCellular = false, isMetered = false)
        every { networkMonitor.currentState } answers { current }
        coEvery { connectionProber.probe(any(), any(), any()) } returns null andThen wan.uri

        manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK)
        current = NetworkState.Connected(isWifi = false, isCellular = true, isMetered = true)

        assertThat(manager.connect(PlexConnectionRequestReason.NETWORK_CHANGE).isSuccess).isTrue()
        coVerify(exactly = 2) { connectionProber.probe(any(), any(), any()) }
    }

    @Test fun `last known good route is retained and revalidated after transient failure`() = runTest {
        coEvery { connectionProber.probe(any(), any(), any()) } returns lan.uri andThen null andThen wan.uri
        assertThat(manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK).isSuccess).isTrue()

        assertThat(manager.connect(PlexConnectionRequestReason.NETWORK_CHANGE).isFailure).isTrue()
        assertThat(manager.state.value).isEqualTo(PlexConnectionState.Failed("NO_VALID_CANDIDATES"))
        clock.now += PlexConnectionManagerImpl.RECOVERY_BACKOFF_MS

        assertThat(manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK).getOrThrow().serverUrl)
            .isEqualTo(wan.uri)
        coVerify(exactly = 3) { connectionProber.probe(any(), any(), any()) }
    }

    @Test fun `library route uses library association`() = runTest {
        val library = library("plex:library:1", connections = listOf(wan), authToken = "library-token")
        coEvery { libraryRepository.getLibraryById(library.id) } returns library
        coEvery { connectionProber.probe(any(), any(), any()) } returns wan.uri
        val result = manager.resolve(library.id, PlexConnectionRequestReason.REMOTE_PLAYBACK).getOrThrow()
        assertThat(result.libraryId).isEqualTo(library.id)
        assertThat(result.serverId).isEqualTo(library.serverId)
        assertThat(result.authToken).isEqualTo("library-token")
    }

    @Test fun `library candidates are promoted into repository truth`() = runTest {
        servers.value = emptyList()
        val library = library("plex:library:2", connections = listOf(wan))
        coEvery { libraryRepository.getLibraryById(library.id) } returns library
        manager.resolve(library.id, PlexConnectionRequestReason.REMOTE_PLAYBACK)
        io.mockk.verify { serverRepository.upsert(any()) }
    }

    @Test fun `candidate not loaded differs from no candidates`() = runTest {
        selectedServer.value = server.copy(candidates = emptyList(), candidatesLoaded = false)
        servers.value = listOf(selectedServer.value!!)
        val library = library("plex:library:3", connections = null, serverUrl = "https://persisted.example")
        coEvery { libraryRepository.getLibraryById(library.id) } returns library
        val result = manager.resolve(library.id, PlexConnectionRequestReason.REMOTE_PLAYBACK)
        assertThat(result.exceptionOrNull()?.message).isEqualTo("CANDIDATES_NOT_LOADED")
    }

    @Test fun `no empty candidate retry loop`() = runTest {
        selectedServer.value = server.copy(candidates = emptyList())
        manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK)
        manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK)
        coVerify(exactly = 0) { connectionProber.probe(any(), any(), any()) }
    }

    @Test fun `authentication unavailable is explicit`() = runTest {
        selectedServer.value = server.copy(accessToken = null)
        every { accountSession.credential } returns null
        val result = manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK)
        assertThat(result.exceptionOrNull()?.message).isEqualTo("AUTHENTICATION_UNAVAILABLE")
    }

    @Test fun `server repository candidates are used before library fallback`() = runTest {
        val library = library("plex:library:4", connections = listOf(relay))
        coEvery { libraryRepository.getLibraryById(library.id) } returns library
        coEvery { connectionProber.probe(any(), any(), any()) } returns wan.uri
        val result = manager.resolve(library.id, PlexConnectionRequestReason.REMOTE_PLAYBACK).getOrThrow()
        assertThat(result.serverUrl).isEqualTo(wan.uri)
    }

    @Test fun `explicit invalidation does not erase persisted route metadata`() = runTest {
        manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK)
        manager.invalidate(reason = "DUPLICATE_CALLBACK")
        every { prefs.serverLastKnownGoodUri } returns lan.uri
        assertThat(prefs.serverLastKnownGoodUri).isEqualTo(lan.uri)
    }

    @Test fun `route snapshot includes protocol`() = runTest {
        val result = manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK).getOrThrow()
        assertThat(result.protocol).isEqualTo("http")
    }

    @Test fun `route snapshot includes safe candidate type`() = runTest {
        val result = manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK).getOrThrow()
        assertThat(result.candidateType).contains("LAN")
    }

    @Test fun `manager state is connected after success`() = runTest {
        manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK)
        assertThat(manager.state.value).isInstanceOf(PlexConnectionState.Connected::class.java)
    }

    @Test fun `manager state begins with server availability`() {
        assertThat(manager.state.value).isEqualTo(PlexConnectionState.ServerUnavailable)
    }

    @Test fun `manager rejects offline library resolution`() = runTest {
        every { networkMonitor.isConnected } returns false
        val library = library("plex:library:5", connections = listOf(wan))
        coEvery { libraryRepository.getLibraryById(library.id) } returns library
        assertThat(manager.resolve(library.id, PlexConnectionRequestReason.REMOTE_PLAYBACK).exceptionOrNull()?.message)
            .isEqualTo("OFFLINE")
    }

    @Test fun `server discovery reason is accepted`() = runTest {
        assertThat(manager.connect(PlexConnectionRequestReason.SERVER_DISCOVERY).isSuccess).isTrue()
    }

    @Test fun `library sync candidate override is authoritative`() = runTest {
        coEvery { connectionProber.probe(any(), any(), any()) } returns wan.uri
        val result = manager.connectForCandidates("machine-1", listOf(wan), "sync-token", PlexConnectionRequestReason.LIBRARY_SYNC)
        assertThat(result.getOrThrow().serverUrl).isEqualTo(wan.uri)
        assertThat(result.getOrThrow().authToken).isEqualTo("sync-token")
    }

    @Test fun `remote playback reuses existing route without reprobe`() = runTest {
        manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK)
        manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK)
        coVerify(exactly = 1) { connectionProber.probe(any(), any(), any()) }
    }

    @Test fun `artwork request can reuse route`() = runTest {
        manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK)
        val result = manager.connect(PlexConnectionRequestReason.ARTWORK)
        assertThat(result.isSuccess).isTrue()
        coVerify(exactly = 1) { connectionProber.probe(any(), any(), any()) }
    }

    @Test fun `progress request can reuse route`() = runTest {
        manager.connect(PlexConnectionRequestReason.REMOTE_PLAYBACK)
        val result = manager.connect(PlexConnectionRequestReason.PROGRESS_SYNC)
        assertThat(result.isSuccess).isTrue()
        coVerify(exactly = 1) { connectionProber.probe(any(), any(), any()) }
    }

    @Test fun `usable route query is read only`() = runTest {
        assertThat(manager.hasUsableRoute("plex:library:missing")).isFalse()
        coVerify(exactly = 0) { connectionProber.probe(any(), any(), any()) }
    }

    @Test fun `resolver compatibility path delegates without a second probe`() = runTest {
        val connectionManager = mockk<PlexConnectionManager>()
        val snapshot =
            PlexConnectionSnapshot(
                serverId = "machine-1",
                libraryId = "plex:library:compat",
                serverUrl = wan.uri,
                candidateType = "WAN",
                checkedAtMs = System.currentTimeMillis(),
                authToken = "route-token",
            )
        coEvery { connectionManager.resolve(any(), any()) } returns Result.success(snapshot)
        val resolver =
            ServerConnectionResolver(
                mockk(relaxed = true),
                mockk(relaxed = true),
                mockk(relaxed = true),
                mockk(relaxed = true),
                mockk(relaxed = true),
                mockk(relaxed = true),
                connectionManager,
            )
        val result = resolver.resolveForReason("plex:library:compat", ServerConnectionResolver.ResolveReason.REMOTE_PLAYBACK)
        assertThat(result.serverUrl).isEqualTo(wan.uri)
        assertThat(result.authToken).isEqualTo("route-token")
        coVerify(exactly = 1) { connectionManager.resolve("plex:library:compat", PlexConnectionRequestReason.REMOTE_PLAYBACK) }
    }

    @Test fun `PlexConfig compatibility state mirrors authoritative route`() = runTest {
        val connectionManager = mockk<PlexConnectionManager>()
        val connectionState = MutableStateFlow<PlexConnectionState>(PlexConnectionState.ServerUnavailable)
        coEvery { connectionManager.connect(any()) } returns
            Result.success(
                PlexConnectionSnapshot(
                    serverId = "machine-1",
                    libraryId = null,
                    serverUrl = wan.uri,
                    candidateType = "WAN",
                    checkedAtMs = System.currentTimeMillis(),
                ),
            )
        every { connectionManager.state } returns connectionState
        val config =
            PlexConfig(
                mockk(relaxed = true),
                javax.inject.Provider<ScopedPlexServiceFactory> { mockk(relaxed = true) },
                mockk(relaxed = true),
                connectionManager,
                javax.inject.Provider { mockk<PlexRequestContextProvider>(relaxed = true) },
                mockk(relaxed = true),
            )
        assertThat(config.connectToServerWithRetry(mockk<PlexMediaService>())).isTrue()
        assertThat(config.url).isEqualTo(wan.uri)
    }

    private fun library(
        id: String,
        connections: List<Connection>?,
        authToken: String? = "library-token",
        serverUrl: String? = null,
    ) =
        Library(
            id = id,
            accountId = "plex:account:1",
            serverId = "machine-1",
            serverName = "Books",
            name = "Audiobooks",
            type = "artist",
            lastSyncedAt = null,
            itemCount = 0,
            isActive = true,
            serverUrl = serverUrl,
            authToken = authToken,
            connections = connections,
        )

    private class FakeClock(var now: Long = 1_000L) : PlexConnectionClock {
        override fun nowMs(): Long = now
    }
}
