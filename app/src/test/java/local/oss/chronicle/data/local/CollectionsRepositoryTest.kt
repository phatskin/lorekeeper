package local.oss.chronicle.data.local

import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import kotlinx.coroutines.test.runTest
import local.oss.chronicle.architecture.PlexConnectionRoute
import local.oss.chronicle.architecture.PlexCredential
import local.oss.chronicle.architecture.PlexRequestContext
import local.oss.chronicle.data.model.Collection
import local.oss.chronicle.data.sources.plex.PlexMediaService
import local.oss.chronicle.data.sources.plex.ScopedPlexServiceFactory
import local.oss.chronicle.data.sources.plex.model.PlexDirectory
import local.oss.chronicle.data.sources.plex.model.PlexMediaContainer
import local.oss.chronicle.data.sources.plex.model.PlexMediaContainerWrapper
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import retrofit2.Response

class CollectionsRepositoryTest {
    @get:org.junit.Rule
    val instantTaskExecutorRule = InstantTaskExecutorRule()

    private lateinit var dao: CollectionsDao
    private lateinit var service: PlexMediaService
    private lateinit var repository: CollectionsRepository

    private val context = PlexRequestContext(
        accountId = "plex:account:test",
        serverId = "server:test",
        route = PlexConnectionRoute("server:test", "https://server.test:32400", "LAN", "https", 1L),
        credential = PlexCredential.from("token")!!,
        libraryId = "plex:library:1",
    )

    @Before
    fun setUp() {
        dao = mock()
        service = mock()
        val factory = mock<ScopedPlexServiceFactory> {
            on { create(context) } doReturn service
        }
        repository = CollectionsRepository(dao, factory)
    }

    @Test
    fun `one unresolved child preserves parent and verified membership`() = runTest {
        val scope = Collection.scopeKeyFor(context.accountId, context.serverId, context.libraryId!!)
        val previous = Collection(
            id = 10,
            scopeKey = scope,
            accountId = context.accountId,
            serverId = context.serverId,
            libraryId = context.libraryId!!,
            source = 0L,
            title = "Previously verified",
            childCount = 1,
            childIds = listOf(42L),
            membershipState = Collection.MEMBERSHIP_RESOLVED,
            membershipUpdatedAt = 7L,
        )
        whenever(dao.getCollectionsForScope(scope)).thenReturn(listOf(previous))
        whenever(service.retrieveCollectionsPaginated("1", 0)).thenReturn(
            Response.success(parentPage(PlexDirectory(ratingKey = "10", title = "Previously verified", childCount = 1))),
        )
        var parentsPublished = false
        doAnswer {
            parentsPublished = true
            Unit
        }.whenever(dao).reconcileScope(eq(scope), any())
        whenever(service.fetchBooksInCollection(10)).thenAnswer {
            assertTrue(parentsPublished)
            Response.success(PlexMediaContainerWrapper(PlexMediaContainer(metadata = emptyList())))
        }

        val outcome = repository.refreshCollectionsPaginated(context, context.libraryId!!, "1")
        val rows = argumentCaptor<List<Collection>>()
        verify(dao).reconcileScope(eq(scope), rows.capture())
        verify(dao).update(any())

        assertEquals(CollectionSyncStatus.PARTIAL_CHILD_RESOLUTION, outcome.status)
        assertEquals(listOf(42L), rows.allValues.last().single().childIds)
        assertEquals(Collection.MEMBERSHIP_STALE, rows.allValues.last().single().membershipState)
        assertEquals(1, outcome.parentPageCount)
        assertEquals(1, outcome.childRequestCount)
        assertTrue(parentsPublished)
    }

    @Test
    fun `authoritative empty parent response clears only its scope`() = runTest {
        val scope = Collection.scopeKeyFor(context.accountId, context.serverId, context.libraryId!!)
        whenever(dao.getCollectionsForScope(scope)).thenReturn(emptyList())
        whenever(service.retrieveCollectionsPaginated("1", 0)).thenReturn(
            Response.success(PlexMediaContainerWrapper(PlexMediaContainer(size = 0, totalSize = 0))),
        )

        val outcome = repository.refreshCollectionsPaginated(context, context.libraryId!!, "1")

        assertEquals(CollectionSyncStatus.SUCCESS_AUTHORITATIVE_EMPTY, outcome.status)
        verify(dao).reconcileScope(scope, emptyList())
    }

    @Test
    fun `parent authorization failure is not presented as empty success`() = runTest {
        val scope = Collection.scopeKeyFor(context.accountId, context.serverId, context.libraryId!!)
        whenever(dao.getCollectionsForScope(scope)).thenReturn(emptyList())
        whenever(service.retrieveCollectionsPaginated("1", 0)).thenReturn(
            Response.error(403, "forbidden".toResponseBody("text/plain".toMediaType())),
        )

        val outcome = repository.refreshCollectionsPaginated(context, context.libraryId!!, "1")

        assertEquals(CollectionSyncStatus.AUTHENTICATION_FAILURE, outcome.status)
        assertEquals(403, outcome.httpStatus)
        verify(dao, never()).reconcileScope(any(), any())
    }

    @Test
    fun `scope key separates account server and library identities`() {
        val first = Collection.scopeKeyFor("account-a", "server-a", "plex:library:1")
        val second = Collection.scopeKeyFor("account-b", "server-a", "plex:library:1")
        val third = Collection.scopeKeyFor("account-a", "server-b", "plex:library:1")
        val fourth = Collection.scopeKeyFor("account-a", "server-a", "plex:library:2")

        assertTrue(setOf(first, second, third, fourth).size == 4)
    }

    private fun parentPage(vararg directories: PlexDirectory) =
        PlexMediaContainerWrapper(
            PlexMediaContainer(
                metadata = directories.toList(),
                size = directories.size.toLong(),
                totalSize = directories.size.toLong(),
            ),
        )
}
