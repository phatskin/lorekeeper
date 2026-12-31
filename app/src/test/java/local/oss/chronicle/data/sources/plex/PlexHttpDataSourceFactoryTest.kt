package local.oss.chronicle.data.sources.plex

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import local.oss.chronicle.architecture.PlexConnectionRoute
import local.oss.chronicle.architecture.PlexCredential
import local.oss.chronicle.architecture.PlexRequestContext
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.junit.MockitoJUnitRunner

@RunWith(MockitoJUnitRunner::class)
class PlexHttpDataSourceFactoryTest {
    private lateinit var mockContext: Context
    private lateinit var mockPlexPrefs: PlexPrefsRepo
    private lateinit var factory: PlexHttpDataSourceFactory

    @Before
    fun setup() {
        mockContext = mockk(relaxed = true)
        mockPlexPrefs = mockk(relaxed = true)
        every { mockPlexPrefs.uuid } returns "test-uuid-12345"
        factory = PlexHttpDataSourceFactory(mockContext, mockPlexPrefs)
    }

    @Test
    fun `createDataSource requires an explicit playback context`() {
        assertThrows(IllegalStateException::class.java) { factory.createDataSource() }
    }

    @Test
    fun `repeated data sources consume one supplied playback context`() {
        factory.setPlaybackRequestContext("plex:library:1", context("context-token"))

        repeat(16) { assertNotNull(factory.createDataSource()) }

        verify(atLeast = 16) { mockPlexPrefs.uuid }
    }

    @Test
    fun `clear removes the supplied playback context`() {
        factory.setPlaybackRequestContext("plex:library:1", context("context-token"))
        assertNotNull(factory.createDataSource())

        factory.clearPlaybackRequestContext()

        assertThrows(IllegalStateException::class.java) { factory.createDataSource() }
    }

    private fun context(token: String): PlexRequestContext =
        PlexRequestContext(
            accountId = "plex:account:test",
            serverId = "server-test",
            route = PlexConnectionRoute("server-test", "https://server.example:32400", "wan", "https", 1L),
            credential = PlexCredential.from(token)!!,
        )
}
