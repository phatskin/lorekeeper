package local.oss.chronicle.data.sources.plex

import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import local.oss.chronicle.architecture.PlexConnectionRoute
import local.oss.chronicle.architecture.PlexCredential
import local.oss.chronicle.architecture.PlexRequestContext
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.mock

/** Verifies that the only service-construction API is explicit request context. */
class ScopedPlexServiceFactoryTest {
    private lateinit var factory: ScopedPlexServiceFactory

    @Before
    fun setup() {
        factory = ScopedPlexServiceFactory(
            Moshi.Builder().add(KotlinJsonAdapterFactory()).build(),
            mock(),
        )
    }

    private fun context(
        serverId: String = "machine-1",
        uri: String = "https://server.test:32400",
        token: String = "token",
    ) = PlexRequestContext(
        accountId = "account-1",
        serverId = serverId,
        route = PlexConnectionRoute(serverId, uri, "WAN", "https", System.currentTimeMillis()),
        credential = PlexCredential.from(token)!!,
    )

    @Test
    fun `create returns a PlexMediaService instance`() {
        assert(factory.create(context()) is PlexMediaService)
    }

    @Test
    fun `create caches identical request scopes`() {
        val scope = context()
        assertSame(factory.create(scope), factory.create(scope))
    }

    @Test
    fun `create separates route and credential scopes`() {
        assertNotSame(
            factory.create(context(uri = "https://one.test:32400")),
            factory.create(context(uri = "https://two.test:32400")),
        )
        assertNotSame(factory.create(context(token = "one")), factory.create(context(token = "two")))
    }

    @Test
    fun `clearCache drops scoped services`() {
        val scope = context()
        val before = factory.create(scope)
        factory.clearCache()
        assertNotSame(before, factory.create(scope))
    }
}
