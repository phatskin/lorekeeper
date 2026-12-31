package local.oss.chronicle.data.sources.plex

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import local.oss.chronicle.architecture.PlexConnectionManager
import local.oss.chronicle.architecture.PlexConnectionRequestReason
import local.oss.chronicle.architecture.PlexConnectionRoute
import local.oss.chronicle.architecture.PlexCredential
import local.oss.chronicle.architecture.PlexRequestContext
import local.oss.chronicle.architecture.PlexRequestContextProvider
import local.oss.chronicle.architecture.PlexRequestContextResult
import local.oss.chronicle.data.local.LibraryRepository
import local.oss.chronicle.data.model.MediaItemTrack
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class PlaybackUrlResolverTest {
    private lateinit var provider: PlexRequestContextProvider
    private lateinit var libraryRepository: LibraryRepository
    private lateinit var resolver: PlaybackUrlResolver
    private val libraryId = "plex:library:1"
    private val serverId = "machine-1"
    private val context = PlexRequestContext(
        accountId = "account-1",
        serverId = serverId,
        route = PlexConnectionRoute(serverId, "https://server.test:32400", "WAN", "https", 1L),
        credential = PlexCredential.from("token")!!,
    )

    @Before
    fun setup() {
        provider = mockk()
        libraryRepository = mockk()
        val manager = mockk<PlexConnectionManager>(relaxed = true)
        coEvery { manager.hasUsableRoute(libraryId) } returns true
        val library = mockk<local.oss.chronicle.data.model.Library>(relaxed = true)
        every { library.serverId } returns serverId
        coEvery { libraryRepository.getLibraryById(libraryId) } returns library
        coEvery { provider.getContext(serverId, libraryId, PlexConnectionRequestReason.REMOTE_PLAYBACK) } returns
            PlexRequestContextResult.Success(context)
        resolver = PlaybackUrlResolver(mockk(relaxed = true), provider, libraryRepository, manager)
    }

    @Test
    fun `playback context is resolved for the track library`() = runTest {
        val resolved = resolver.resolvePlaybackRequestContext(libraryId)
        assertEquals(context, resolved)
    }

    @Test
    fun `direct URL uses the explicitly resolved route`() = runTest {
        val track = MediaItemTrack(
            id = "plex:123",
            title = "Track",
            media = "/library/parts/456/file.mp3",
            duration = 180000L,
            libraryId = libraryId,
        )
        assertEquals(
            "https://server.test:32400/library/parts/456/file.mp3",
            resolver.resolveDirectUrl(track),
        )
    }
}
