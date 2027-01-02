package local.oss.chronicle.data.local

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.map
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import local.oss.chronicle.architecture.PlexRequestContext
import local.oss.chronicle.data.model.Collection
import local.oss.chronicle.data.sources.plex.PlexMediaService
import local.oss.chronicle.data.sources.plex.ScopedPlexServiceFactory
import local.oss.chronicle.data.sources.plex.model.PlexMediaContainer
import local.oss.chronicle.data.sources.plex.model.asCollections
import local.oss.chronicle.features.feedback.FeedbackDiagnosticsRegistry
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

enum class CollectionSyncStatus {
    NOT_YET_SYNCHRONIZED,
    LOADING,
    SUCCESS_WITH_COLLECTIONS,
    SUCCESS_AUTHORITATIVE_EMPTY,
    PARTIAL_CHILD_RESOLUTION,
    AUTHENTICATION_FAILURE,
    HTTP_FAILURE,
    CONNECTIVITY_FAILURE,
    PARSING_FAILURE,
}

data class CollectionSyncOutcome(
    val status: CollectionSyncStatus,
    val parentCount: Int = 0,
    val parentPageCount: Int = 0,
    val childRequestCount: Int = 0,
    val resolvedChildCount: Int = 0,
    val unresolvedChildCount: Int = 0,
    val httpStatus: Int? = null,
    val durationMs: Long = 0L,
    val detail: String? = null,
) {
    companion object {
        val NOT_YET_SYNCHRONIZED = CollectionSyncOutcome(CollectionSyncStatus.NOT_YET_SYNCHRONIZED)
    }
}

@Singleton
class CollectionsRepository
    @Inject
    constructor(
        private val collectionsDao: CollectionsDao,
        private val scopedPlexServiceFactory: ScopedPlexServiceFactory,
    ) {
        private val _syncOutcome = MutableLiveData(CollectionSyncOutcome.NOT_YET_SYNCHRONIZED)
        val syncOutcome: LiveData<CollectionSyncOutcome>
            get() = _syncOutcome

        suspend fun getChildIds(scopeKey: String, collectionId: Int): List<Long> =
            collectionsDao.getCollectionAsync(scopeKey, collectionId)?.childIds.orEmpty()

        fun getCollection(scopeKey: String, id: Int): LiveData<Collection?> =
            collectionsDao.getCollection(scopeKey, id)

        fun getAllCollections(scopeKeys: List<String>): LiveData<List<Collection>> =
            if (scopeKeys.isEmpty()) MutableLiveData(emptyList()) else collectionsDao.getAllRows(scopeKeys)

        fun hasCollections(scopeKeys: List<String>): LiveData<Boolean> =
            if (scopeKeys.isEmpty()) MutableLiveData(false)
            else collectionsDao.countCollections(scopeKeys).map { it > 0 }

        /** Fetches parents first, then resolves each collection independently. */
        suspend fun refreshCollectionsPaginated(
            context: PlexRequestContext,
            libraryId: String,
            numericLibraryId: String,
        ): CollectionSyncOutcome {
            val startedAt = System.currentTimeMillis()
            val scopeKey = Collection.scopeKeyFor(context.accountId, context.serverId, libraryId)
            _syncOutcome.postValue(CollectionSyncOutcome(CollectionSyncStatus.LOADING))
            record("START", mapOf("stage" to "parent", "trigger" to "library_sync"), scopeKey)

            return try {
                val service = scopedPlexServiceFactory.create(context)
                val existing = collectionsDao.getCollectionsForScope(scopeKey).associateBy { it.id }
                val parentResult = fetchParentCollections(service, context, numericLibraryId)
                val parents = parentResult.collections
                record(
                    "PARENTS_RECEIVED",
                    mapOf(
                        "stage" to "parent",
                        "page_count" to parentResult.pageCount.toString(),
                        "parent_count" to parents.size.toString(),
                    ),
                    scopeKey,
                )

                if (parents.isEmpty()) {
                    collectionsDao.reconcileScope(scopeKey, emptyList())
                    return success(
                        CollectionSyncOutcome(
                            status = CollectionSyncStatus.SUCCESS_AUTHORITATIVE_EMPTY,
                            parentPageCount = parentResult.pageCount,
                            durationMs = System.currentTimeMillis() - startedAt,
                        ),
                        scopeKey,
                    )
                }

                // Publish the parent rows immediately. Existing verified membership is retained
                // as stale while child membership is refreshed, so the Collections screen can
                // render promptly without waiting for every child request.
                val parentRows = parents.map { parent ->
                    val previous = existing[parent.id]
                    parent.copy(
                        childIds = previous?.childIds.orEmpty(),
                        membershipState = previous?.membershipState?.let {
                            if (it == Collection.MEMBERSHIP_RESOLVED) Collection.MEMBERSHIP_STALE else it
                        } ?: Collection.MEMBERSHIP_UNRESOLVED,
                        membershipUpdatedAt = previous?.membershipUpdatedAt ?: 0L,
                        isCached = previous?.isCached ?: parent.isCached,
                    )
                }
                collectionsDao.reconcileScope(scopeKey, parentRows)

                val childDispatcher = Dispatchers.IO.limitedParallelism(MAX_CHILD_REQUESTS)
                val resolved = coroutineScope {
                    parents.map { parent ->
                        async(childDispatcher) {
                            resolveChildren(service, parent, existing[parent.id]).also {
                                // Persist each result as it completes. A slow or failed child
                                // request must not block the rest of the collection list.
                                collectionsDao.update(it.collection)
                            }
                        }
                    }.awaitAll()
                }
                val rows = resolved.map { it.collection }
                val unresolved = resolved.count { it.unresolved }
                record(
                    "CHILD_RESOLUTION",
                    mapOf(
                        "request_count" to rows.size.toString(),
                        "resolved_count" to (rows.size - unresolved).toString(),
                        "unresolved_count" to unresolved.toString(),
                    ),
                    scopeKey,
                )
                success(
                    CollectionSyncOutcome(
                        status = if (unresolved == 0) CollectionSyncStatus.SUCCESS_WITH_COLLECTIONS
                        else CollectionSyncStatus.PARTIAL_CHILD_RESOLUTION,
                        parentCount = rows.size,
                        parentPageCount = parentResult.pageCount,
                        childRequestCount = rows.size,
                        resolvedChildCount = rows.sumOf { it.childIds.size },
                        unresolvedChildCount = unresolved,
                        durationMs = System.currentTimeMillis() - startedAt,
                    ),
                    scopeKey,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: CollectionHttpFailure) {
                failure(error.status, startedAt, error.httpStatus, error::class.simpleName, scopeKey)
            } catch (error: IOException) {
                failure(CollectionSyncStatus.CONNECTIVITY_FAILURE, startedAt, null, error::class.simpleName, scopeKey)
            } catch (error: Throwable) {
                failure(CollectionSyncStatus.PARSING_FAILURE, startedAt, null, error::class.simpleName, scopeKey)
            }
        }

        suspend fun clear() = collectionsDao.clearAll()

        private suspend fun fetchParentCollections(
            service: PlexMediaService,
            context: PlexRequestContext,
            numericLibraryId: String,
        ): ParentFetchResult {
            val result = mutableListOf<Collection>()
            var remaining = 1L
            var page = 0
            while (remaining > 0 && page < MAX_PARENT_PAGES) {
                val response = service.retrieveCollectionsPaginated(numericLibraryId, page * PAGE_SIZE)
                if (!response.isSuccessful) {
                    val status = if (response.code() == 401 || response.code() == 403) {
                        CollectionSyncStatus.AUTHENTICATION_FAILURE
                    } else CollectionSyncStatus.HTTP_FAILURE
                    throw CollectionHttpFailure(status, response.code())
                }
                val container = response.body()?.plexMediaContainer
                    ?: throw IllegalStateException("collection_parent_body_missing")
                val pageRows = container.asCollections(
                    accountId = context.accountId,
                    serverId = context.serverId,
                    libraryId = context.libraryId ?: numericLibraryId,
                )
                if (container.totalSize > 0 && pageRows.isEmpty()) {
                    throw IllegalStateException("collection_parent_shape_unrecognized")
                }
                result += pageRows
                remaining = container.totalSize - (container.offset + container.size)
                page++
            }
            if (page >= MAX_PARENT_PAGES && remaining > 0) {
                throw IllegalStateException("collection_parent_pagination_limit")
            }
            return ParentFetchResult(result, page)
        }

        private suspend fun resolveChildren(
            service: PlexMediaService,
            parent: Collection,
            previous: Collection?,
        ): ResolvedCollection {
            return try {
                val response = service.fetchBooksInCollection(parent.id)
                if (!response.isSuccessful) return unresolved(parent, previous)
                val container = response.body()?.plexMediaContainer
                    ?: return unresolved(parent, previous)
                val childIds = childIds(container)
                if (parent.childCount > 0L && childIds.isEmpty()) return unresolved(parent, previous)
                ResolvedCollection(
                    parent.copy(
                        childIds = childIds,
                        membershipState = if (childIds.isEmpty()) Collection.MEMBERSHIP_EMPTY else Collection.MEMBERSHIP_RESOLVED,
                        membershipUpdatedAt = System.currentTimeMillis(),
                        isCached = previous?.isCached ?: parent.isCached,
                    ),
                    unresolved = false,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                unresolved(parent, previous)
            }
        }

        private fun childIds(container: PlexMediaContainer): List<Long> {
            val entries = container.metadata.ifEmpty { container.plexDirectories }
            return entries.mapNotNull { it.ratingKey.toLongOrNull() }
        }

        private fun unresolved(parent: Collection, previous: Collection?): ResolvedCollection =
            ResolvedCollection(
                parent.copy(
                    childIds = previous?.childIds.orEmpty(),
                    membershipState = if (previous == null || previous.membershipState == Collection.MEMBERSHIP_UNRESOLVED) {
                        Collection.MEMBERSHIP_UNRESOLVED
                    } else Collection.MEMBERSHIP_STALE,
                    membershipUpdatedAt = previous?.membershipUpdatedAt ?: 0L,
                    isCached = previous?.isCached ?: parent.isCached,
                ),
                unresolved = true,
            )

        private fun success(outcome: CollectionSyncOutcome, scopeKey: String): CollectionSyncOutcome {
            _syncOutcome.postValue(outcome)
            record(
                "COMPLETED",
                mapOf(
                    "stage" to "reconcile",
                    "status" to outcome.status.name,
                    "parent_count" to outcome.parentCount.toString(),
                    "parent_page_count" to outcome.parentPageCount.toString(),
                    "child_request_count" to outcome.childRequestCount.toString(),
                    "resolved_child_count" to outcome.resolvedChildCount.toString(),
                    "unresolved_child_count" to outcome.unresolvedChildCount.toString(),
                    "duration_ms" to outcome.durationMs.toString(),
                ),
                scopeKey,
            )
            return outcome
        }

        private fun failure(
            status: CollectionSyncStatus,
            startedAt: Long,
            httpStatus: Int?,
            detail: String?,
            scopeKey: String,
        ): CollectionSyncOutcome {
            val outcome = CollectionSyncOutcome(
                status = status,
                httpStatus = httpStatus,
                durationMs = System.currentTimeMillis() - startedAt,
                detail = detail?.take(48),
            )
            _syncOutcome.postValue(outcome)
            record(
                "FAILED",
                mapOf(
                    "stage" to "collection_sync",
                    "status" to status.name,
                    "http_status" to (httpStatus?.toString() ?: "none"),
                    "duration_ms" to outcome.durationMs.toString(),
                ),
                scopeKey,
            )
            return outcome
        }

        private fun record(action: String, details: Map<String, String>, scopeKey: String) {
            FeedbackDiagnosticsRegistry.record(
                "PLEX_COLLECTIONS",
                action,
                details,
                correlationRef = scopeKey.hashCode().toString(16),
            )
        }

        private data class ResolvedCollection(
            val collection: Collection,
            val unresolved: Boolean,
        )

        private data class ParentFetchResult(
            val collections: List<Collection>,
            val pageCount: Int,
        )

        private class CollectionHttpFailure(
            val status: CollectionSyncStatus,
            val httpStatus: Int,
        ) : IOException("collection_http_failure")

        private companion object {
            const val PAGE_SIZE = 100
            const val MAX_PARENT_PAGES = 5000
            const val MAX_CHILD_REQUESTS = 4
        }
    }
