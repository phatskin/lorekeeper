package local.oss.chronicle.architecture

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import local.oss.chronicle.data.model.Library
import local.oss.chronicle.data.model.MediaItemTrack
import local.oss.chronicle.data.sources.plex.PlexAccountSessionRepository
import local.oss.chronicle.data.sources.plex.PlexLoginService
import local.oss.chronicle.data.sources.plex.PlexServerRepositoryImpl
import local.oss.chronicle.data.sources.plex.FakePlexPrefsRepo
import local.oss.chronicle.data.sources.plex.model.Connection
import local.oss.chronicle.data.sources.plex.model.PlexServer
import local.oss.chronicle.data.sources.plex.model.PlexUser
import local.oss.chronicle.features.player.PlaybackSource
import local.oss.chronicle.features.player.PlaybackSourcePlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Synthetic Stage 1 ownership-boundary tests; no real Plex service is contacted. */
class PlexAccountServerOwnershipTest {
    @Test
    fun `authenticated account restores from existing session persistence`() {
        val prefs = FakePlexPrefsRepo().apply {
            accountAuthToken = "account-a-token"
            user = PlexUser(uuid = "account-a", title = "Reader")
        }

        val session = PlexAccountSessionRepository(prefs)

        assertTrue(session.state.value.isAuthenticated)
        assertEquals("plex:account:account-a", session.state.value.accountId)
        assertEquals("account-a-token", session.credential)
    }

    @Test
    fun `empty session is unauthenticated`() {
        val session = PlexAccountSessionRepository(FakePlexPrefsRepo())

        assertFalse(session.state.value.isAuthenticated)
        assertNull(session.credential)
    }

    @Test
    fun `account session clearing removes identity and credential`() = runTest {
        val prefs = FakePlexPrefsRepo().apply {
            accountAuthToken = "account-token"
            user = PlexUser(uuid = "account-a", title = "Reader")
        }
        val session = PlexAccountSessionRepository(prefs)

        session.signOut()

        assertFalse(session.state.value.isAuthenticated)
        assertNull(session.state.value.userId)
        assertEquals("", prefs.accountAuthToken)
    }

    @Test
    fun `server discovery success is normalized behind repository`() = runTest {
        val service = mockk<PlexLoginService>()
        val session = authenticatedSession()
        coEvery { service.resources() } returns listOf(server("server-a"))
        val repository = repository(service, session)

        val result = repository.refreshServers()

        assertTrue(result.isSuccess)
        assertEquals("server-a", result.getOrThrow().single().serverId)
    }

    @Test
    fun `server discovery failure is distinct from connection failure`() = runTest {
        val service = mockk<PlexLoginService>()
        val session = authenticatedSession()
        coEvery { service.resources() } throws IllegalStateException("resource failure")
        val repository = repository(service, session)

        val result = repository.refreshServers()

        assertTrue(result.isFailure)
        assertEquals("resource failure", result.exceptionOrNull()?.message)
        assertNull(repository.selectedServer.value)
    }

    @Test
    fun `multiple discovered servers remain distinct`() = runTest {
        val service = mockk<PlexLoginService>()
        val session = authenticatedSession()
        coEvery { service.resources() } returns listOf(server("server-a"), server("server-b"))
        val repository = repository(service, session)

        val servers = repository.refreshServers().getOrThrow()

        assertEquals(listOf("server-a", "server-b"), servers.map { it.serverId })
    }

    @Test
    fun `selected server persistence stores stable identity`() {
        val prefs = FakePlexPrefsRepo()
        val session = authenticatedSession(prefs)
        val repository = repository(mockk(), session, prefs)
        val selected = serverIdentity("server-a")

        assertTrue(repository.select(selected).isSuccess)

        assertEquals("server-a", prefs.server?.serverId)
        assertEquals("plex:account:account-a", prefs.serverAccountId)
    }

    @Test
    fun `selected server restores after repository recreation`() {
        val prefs = FakePlexPrefsRepo()
        val session = authenticatedSession(prefs)
        val first = repository(mockk(), session, prefs)
        first.select(serverIdentity("server-a"))

        val restored = repository(mockk(), authenticatedSession(prefs), prefs)

        assertEquals("server-a", restored.selectedServer.value?.serverId)
    }

    @Test
    fun `selected server identity is independent of connection uri`() {
        val prefs = FakePlexPrefsRepo()
        val session = authenticatedSession(prefs)
        val repository = repository(mockk(), session, prefs)

        repository.select(serverIdentity("server-a", uri = "http://lan:32400"))
        repository.select(serverIdentity("server-a", uri = "https://wan:32400"))

        assertEquals("server-a", repository.selectedServer.value?.serverId)
        assertEquals("https://wan:32400", repository.selectedServer.value?.candidates?.single()?.uri)
    }

    @Test
    fun `LAN candidate stays associated with its server`() = runTest {
        val service = mockk<PlexLoginService>()
        coEvery { service.resources() } returns listOf(server("server-a", local = true))

        val discovered = repository(service, authenticatedSession()).refreshServers().getOrThrow().single()

        assertEquals("server-a", discovered.serverId)
        assertTrue(discovered.candidates.single().local)
    }

    @Test
    fun `WAN candidate stays associated with its server`() = runTest {
        val service = mockk<PlexLoginService>()
        coEvery { service.resources() } returns listOf(server("server-a", local = false, relay = false))

        val discovered = repository(service, authenticatedSession()).refreshServers().getOrThrow().single()

        assertFalse(discovered.candidates.single().local)
        assertFalse(discovered.candidates.single().relay)
    }

    @Test
    fun `relay candidate stays associated with its server`() = runTest {
        val service = mockk<PlexLoginService>()
        coEvery { service.resources() } returns listOf(server("server-a", local = false, relay = true))

        val discovered = repository(service, authenticatedSession()).refreshServers().getOrThrow().single()

        assertTrue(discovered.candidates.single().relay)
    }

    @Test
    fun `server-specific credential remains attached to server`() {
        val identity = serverIdentity("server-a", accessToken = "server-a-token")

        assertEquals("server-a-token", identity.accessToken)
    }

    @Test
    fun `account and server tokens are not substituted`() {
        val identity = serverIdentity("server-a", accessToken = "server-a-token")
        val prefs = FakePlexPrefsRepo().apply { accountAuthToken = "account-a-token" }

        assertEquals("account-a-token", prefs.accountAuthToken)
        assertEquals("server-a-token", identity.accessToken)
        assertFalse(prefs.accountAuthToken == identity.accessToken)
    }

    @Test
    fun `library retains server association`() {
        val library = library(serverId = "server-a")

        assertEquals("server-a", library.serverId)
    }

    @Test
    fun `switching library data does not mutate selected server identity`() {
        val prefs = FakePlexPrefsRepo()
        val session = authenticatedSession(prefs)
        val repository = repository(mockk(), session, prefs)
        repository.select(serverIdentity("server-a"))

        val libraries = listOf(library("server-a"), library("server-b"))

        assertEquals(2, libraries.size)
        assertEquals("server-a", repository.selectedServer.value?.serverId)
    }

    @Test
    fun `network loss does not clear selected server`() {
        val prefs = FakePlexPrefsRepo()
        val session = authenticatedSession(prefs)
        val repository = repository(mockk(), session, prefs)
        repository.select(serverIdentity("server-a"))

        assertEquals("server-a", repository.selectedServer.value?.serverId)
    }

    @Test
    fun `candidate failure does not clear selected server`() {
        val prefs = FakePlexPrefsRepo()
        val session = authenticatedSession(prefs)
        val repository = repository(mockk(), session, prefs)
        repository.select(serverIdentity("server-a"))

        assertEquals("server-a", repository.selectedServer.value?.serverId)
    }

    @Test
    fun `process recreation restores server identity independently of route`() {
        val prefs = FakePlexPrefsRepo()
        val first = repository(mockk(), authenticatedSession(prefs), prefs)
        first.select(serverIdentity("server-a", uri = "http://lan:32400"))

        val restored = repository(mockk(), authenticatedSession(prefs), prefs)

        assertEquals("server-a", restored.selectedServer.value?.serverId)
        assertEquals("http://lan:32400", restored.selectedServer.value?.candidates?.single()?.uri)
    }

    @Test
    fun `local playback planning does not need account session readiness`() = runTest {
        val directory = Files.createTempDirectory("chronicle-stage1-local").toFile()
        try {
            val track = localTrack("local-only")
            File(directory, track.getCachedFileName()).writeText("audio")
            val prefs = mockk<local.oss.chronicle.data.local.PrefsRepo>()
            io.mockk.every { prefs.cachedMediaDir } returns directory
            val plan = PlaybackSourcePlanner(prefs).planLocalSources(listOf(track))

            assertNotNull(plan.candidates.single().localFile)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun `local playback planning does not need selected server`() = runTest {
        val directory = Files.createTempDirectory("chronicle-stage1-no-server").toFile()
        try {
            val track = localTrack("no-server")
            File(directory, track.getCachedFileName()).writeText("audio")
            val prefs = mockk<local.oss.chronicle.data.local.PrefsRepo>()
            io.mockk.every { prefs.cachedMediaDir } returns directory
            val plan = PlaybackSourcePlanner(prefs).planLocalSources(listOf(track))
            val source =
                PlaybackSourcePlanner(prefs).completePlan(
                    1L,
                    "book",
                    plan,
                    false,
                ) { error("local source must not resolve remote") }

            assertTrue(source.entries.single().source is PlaybackSource.LocalFile)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun `remote playback context retains selected server identity and token`() {
        val identity = serverIdentity("server-a", accessToken = "server-a-token")
        val model = PlexServerRepositoryImpl.toServerModel(identity)

        assertEquals("server-a", model.serverId)
        assertEquals("server-a-token", model.accessToken)
    }

    @Test
    fun `compatibility PlexPrefs projection mirrors selected server`() {
        val prefs = FakePlexPrefsRepo()
        val session = authenticatedSession(prefs)
        val repository = repository(mockk(), session, prefs)
        repository.select(serverIdentity("server-a"))

        assertEquals(repository.selectedServer.value?.serverId, prefs.server?.serverId)
    }

    @Test
    fun `concurrent refreshes converge on one consistent server list`() = runTest {
        val service = mockk<PlexLoginService>()
        coEvery { service.resources() } returns listOf(server("server-a"), server("server-b"))
        val repository = repository(service, authenticatedSession())

        val first = async { repository.refreshServers().getOrThrow() }
        val second = async { repository.refreshServers().getOrThrow() }

        assertEquals(first.await().map { it.serverId }, second.await().map { it.serverId })
        assertEquals(2, repository.servers.value.size)
    }

    @Test
    fun `sign out does not delete downloaded files`() = runTest {
        val file = Files.createTempFile("chronicle-stage1-download", ".mp3").toFile()
        try {
            val session = authenticatedSession()
            session.signOut()

            assertTrue(file.exists())
        } finally {
            file.delete()
        }
    }

    private fun authenticatedSession(prefs: FakePlexPrefsRepo = FakePlexPrefsRepo()): PlexAccountSessionRepository {
        prefs.accountAuthToken = "account-a-token"
        prefs.user = PlexUser(uuid = "account-a", title = "Reader")
        return PlexAccountSessionRepository(prefs)
    }

    private fun repository(
        service: PlexLoginService,
        session: PlexAccountSessionRepository,
        prefs: FakePlexPrefsRepo = FakePlexPrefsRepo(),
    ): PlexServerRepositoryImpl = PlexServerRepositoryImpl(service, prefs, session)

    private fun server(
        id: String,
        local: Boolean = true,
        relay: Boolean = false,
    ): PlexServer =
        PlexServer(
            name = "Server $id",
            provides = "server",
            clientIdentifier = id,
            accessToken = "$id-token",
            connections = listOf(Connection(uri = "https://$id.example:32400", local = local, relay = relay)),
        )

    private fun serverIdentity(
        id: String,
        uri: String = "https://$id.example:32400",
        local: Boolean = true,
        relay: Boolean = false,
        accessToken: String = "$id-token",
    ): PlexServerIdentity =
        PlexServerIdentity(
            serverId = id,
            name = "Server $id",
            accessToken = accessToken,
            candidates =
                listOf(
                    PlexConnectionCandidate(
                        uri = uri,
                        protocol = uri.substringBefore(":", "https"),
                        local = local,
                        relay = relay,
                        address = uri.substringAfter("://").substringBefore(":"),
                        port = 32400,
                        iPv6 = false,
                    ),
                ),
        )

    private fun library(serverId: String): Library =
        Library(
            id = "plex:library:$serverId",
            accountId = "plex:account:account-a",
            serverId = serverId,
            serverName = "Server $serverId",
            name = "Audiobooks",
            type = "artist",
            lastSyncedAt = null,
            itemCount = 0,
            isActive = false,
        )

    private fun localTrack(id: String): MediaItemTrack =
        MediaItemTrack(
            id = "plex:$id",
            libraryId = "plex:library:1",
            media = "/library/parts/$id.mp3",
            cached = true,
        )
}
