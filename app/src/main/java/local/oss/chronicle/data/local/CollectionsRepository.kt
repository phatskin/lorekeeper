package local.oss.chronicle.data.local

import androidx.lifecycle.LiveData
import androidx.lifecycle.map
import kotlinx.coroutines.*
import local.oss.chronicle.data.model.Collection
import local.oss.chronicle.data.sources.plex.ScopedPlexServiceFactory
import local.oss.chronicle.architecture.PlexRequestContext
import local.oss.chronicle.data.sources.plex.model.asAudiobooks
import local.oss.chronicle.data.sources.plex.model.asCollections
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CollectionsRepository
    @Inject
    constructor(
        private val collectionsDao: CollectionsDao,
        private val scopedPlexServiceFactory: ScopedPlexServiceFactory,
    ) {
        // TODO: handle collections sorting!
        suspend fun getChildIds(collectionId: Int): List<Long> {
            return collectionsDao.getCollectionAsync(collectionId).childIds
        }

        fun getCollection(id: Int): LiveData<Collection?> = collectionsDao.getCollection(id)

        fun getAllCollections(): LiveData<List<Collection>> = collectionsDao.getAllRows()

        fun hasCollections(): LiveData<Boolean> =
            collectionsDao
                .countCollections()
                .map { it > 0 }

        /** Explicit library-sync boundary; the caller supplies the already-proven request scope. */
        suspend fun refreshCollectionsPaginated(
            context: PlexRequestContext,
            libraryId: String,
            numericLibraryId: String,
        ) {
            val service = scopedPlexServiceFactory.create(context)
            val networkCollections = mutableListOf<Collection>()
            withContext(Dispatchers.IO) {
                var remaining = 1L
                var page = 0
                while (remaining > 0 && page < 5000) {
                    val response = service.retrieveCollectionsPaginated(numericLibraryId, page * 100).plexMediaContainer
                    remaining = response.totalSize - (response.offset + response.size)
                    networkCollections += response.asCollections()
                    page++
                }
                val resolved = networkCollections.map { collection ->
                    val books = service.fetchBooksInCollection(collection.id)
                        .plexMediaContainer
                        .asAudiobooks(libraryId)
                    if (collection.childCount > 0L && books.isEmpty()) {
                        throw IllegalStateException("Invalid empty collection response for ${collection.id}")
                    }
                    collection.copy(childIds = books.mapNotNull { it.id.removePrefix("plex:").toLongOrNull() })
                }
                if (resolved.isNotEmpty()) collectionsDao.insertAll(resolved)
            }
        }

        suspend fun clear() {
            collectionsDao.clear()
        }
    }
