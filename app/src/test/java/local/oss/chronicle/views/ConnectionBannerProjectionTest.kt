package local.oss.chronicle.views

import local.oss.chronicle.data.sources.plex.PlexConfig
import org.junit.Assert.assertEquals
import org.junit.Test

class ConnectionBannerProjectionTest {
    @Test
    fun `healthy connection is quiet`() {
        assertEquals(
            ConnectionBannerState.HIDDEN,
            ConnectionBannerProjection.from(PlexConfig.ConnectionStatus.CONNECTED),
        )
    }

    @Test
    fun `offline exposes saved downloads copy state`() {
        assertEquals(
            ConnectionBannerState.OFFLINE,
            ConnectionBannerProjection.from(PlexConfig.ConnectionStatus.OFFLINE),
        )
    }

    @Test
    fun `network available and failure are user facing waiting states`() {
        assertEquals(
            ConnectionBannerState.CONNECTING,
            ConnectionBannerProjection.from(PlexConfig.ConnectionStatus.NETWORK_AVAILABLE),
        )
        assertEquals(
            ConnectionBannerState.WAITING,
            ConnectionBannerProjection.from(PlexConfig.ConnectionStatus.CONNECTION_FAILED),
        )
    }
}
