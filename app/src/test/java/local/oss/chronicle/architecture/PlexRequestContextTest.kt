package local.oss.chronicle.architecture

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import local.oss.chronicle.data.sources.plex.model.Connection
import local.oss.chronicle.data.sources.plex.model.PlexUser
import org.junit.Test

class PlexRequestContextTest {
    private val account = FakeAccountSession()
    private val server = PlexServerIdentity(
        serverId = "server-a",
        name = "A",
        accessToken = "server-secret",
        candidatesLoaded = true,
        candidates = listOf(
            PlexConnectionCandidate("https://server-a.example", "https", false, false, "server-a.example", 443, false),
        ),
    )
    private val servers = FakeServerRepository(server)
    private val manager = FakeConnectionManager()

    @Test
    fun `context uses intended account server and manager route`() = runTest {
        val provider = local.oss.chronicle.data.sources.plex.PlexRequestContextProviderImpl(
            account,
            servers,
            manager,
        )

        val result = provider.getContext("server-a", "plex:library:1", PlexConnectionRequestReason.LIBRARY_SYNC)

        val context = (result as PlexRequestContextResult.Success).context
        assertThat(context.accountId).isEqualTo("plex:account:a")
        assertThat(context.serverId).isEqualTo("server-a")
        assertThat(context.route.uri).isEqualTo("https://proven-route.example")
        assertThat(manager.lastLibraryId).isEqualTo("plex:library:1")
        assertThat(manager.lastReason).isEqualTo(PlexConnectionRequestReason.LIBRARY_SYNC)
    }

    @Test
    fun `download context delegates route acquisition to the authoritative manager`() = runTest {
        val provider = local.oss.chronicle.data.sources.plex.PlexRequestContextProviderImpl(
            account,
            servers,
            manager,
        )

        val result = provider.getContext(
            serverId = "server-a",
            libraryId = "plex:library:1",
            reason = PlexConnectionRequestReason.DOWNLOAD_ACQUISITION,
        )

        assertThat(result).isInstanceOf(PlexRequestContextResult.Success::class.java)
        assertThat(manager.lastReason).isEqualTo(PlexConnectionRequestReason.DOWNLOAD_ACQUISITION)
        assertThat((result as PlexRequestContextResult.Success).context.route.uri)
            .isEqualTo("https://proven-route.example")
    }

    @Test
    fun `context cannot silently switch server or credential after creation`() = runTest {
        val provider = local.oss.chronicle.data.sources.plex.PlexRequestContextProviderImpl(account, servers, manager)
        val context = (provider.getContext("server-a") as PlexRequestContextResult.Success).context

        account.token = "new-account-secret"
        servers.selected = PlexServerIdentity("server-b", "B", accessToken = "other-secret")

        assertThat(context.serverId).isEqualTo("server-a")
        assertThat(context.route.serverId).isEqualTo("server-a")
        assertThat(context.credential.toString()).isEqualTo("<redacted>")
        assertThat(context.toString()).doesNotContain("server-secret")
        assertThat(context.toString()).doesNotContain("new-account-secret")
    }

    @Test
    fun `context fails with typed result when manager cannot provide a route`() = runTest {
        manager.result = Result.failure(IllegalStateException("unavailable"))
        val provider = local.oss.chronicle.data.sources.plex.PlexRequestContextProviderImpl(account, servers, manager)

        val result = provider.getContext("server-a")

        assertThat(result).isInstanceOf(PlexRequestContextResult.Failure::class.java)
        assertThat((result as PlexRequestContextResult.Failure).reason)
            .isEqualTo(PlexRequestFailureReason.CONNECTION_FAILED)
    }

    private class FakeAccountSession : PlexAccountSession {
        var token = "account-secret"
        override val state = MutableStateFlow(
            PlexAccountSessionState("plex:account:a", "user-a", "A", true),
        )
        override val credential: String get() = token
        override fun setCredential(token: String) { this.token = token }
        override fun setUser(user: PlexUser) = Unit
        override suspend fun signOut() = Unit
    }

    private class FakeServerRepository(initial: PlexServerIdentity) : PlexServerRepository {
        var selected = initial
        override val servers = MutableStateFlow(listOf(initial))
        override val selectedServer = MutableStateFlow<PlexServerIdentity?>(initial)
        override fun find(serverId: String): PlexServerIdentity? =
            servers.value.firstOrNull { it.serverId == serverId }
        override suspend fun refreshServers(): Result<List<PlexServerIdentity>> = Result.success(servers.value)
        override fun select(server: PlexServerIdentity): Result<Unit> = Result.success(Unit)
        override fun select(serverId: String): Result<Unit> = Result.success(Unit)
        override fun upsert(server: PlexServerIdentity): Result<Unit> = Result.success(Unit)
    }

    private class FakeConnectionManager : PlexConnectionManager {
        var result: Result<PlexConnectionSnapshot> = Result.success(
            PlexConnectionSnapshot(
                serverId = "server-a",
                libraryId = "plex:library:1",
                serverUrl = "https://proven-route.example",
                candidateType = "direct-wan",
                checkedAtMs = 123L,
                protocol = "https",
                authToken = "server-secret",
            ),
        )
        var lastLibraryId: String? = null
        var lastReason: PlexConnectionRequestReason? = null
        override val state = MutableStateFlow<PlexConnectionState>(PlexConnectionState.Connecting)
        override suspend fun connect(reason: PlexConnectionRequestReason) = result
        override suspend fun connectForCandidates(
            serverId: String?,
            candidates: List<Connection>,
            accessToken: String,
            reason: PlexConnectionRequestReason,
        ) = result
        override suspend fun resolve(libraryId: String, reason: PlexConnectionRequestReason): Result<PlexConnectionSnapshot> {
            lastLibraryId = libraryId
            lastReason = reason
            return result
        }
        override suspend fun hasUsableRoute(libraryId: String) = true
        override fun invalidate(libraryId: String?, reason: String) = Unit
    }
}
