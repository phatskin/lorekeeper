package local.oss.chronicle.data.local

import android.widget.Toast
import android.widget.Toast.LENGTH_LONG
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import local.oss.chronicle.application.Injector
import local.oss.chronicle.data.model.Library
import local.oss.chronicle.data.model.getProgress
import local.oss.chronicle.data.sources.plex.model.getDuration
import local.oss.chronicle.data.sources.plex.model.Connection
import local.oss.chronicle.architecture.PlexConnectionRequestReason
import local.oss.chronicle.architecture.PlexRequestContextProvider
import local.oss.chronicle.architecture.PlexRequestContextResult
import local.oss.chronicle.architecture.PlexServerRepository
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class LibrarySyncRepository
    @Inject
    constructor(
        private val bookRepository: BookRepository,
        private val trackRepository: TrackRepository,
        private val collectionsRepository: CollectionsRepository,
        private val libraryRepository: LibraryRepository,
        private val requestContextProvider: PlexRequestContextProvider,
        private val plexServerRepository: PlexServerRepository,
    ) {
        private var repoJob = Job()
        private val repoScope = CoroutineScope(repoJob + Dispatchers.IO)
        private val collectionSyncMutex = Mutex()
        private var standaloneCollectionRefreshJob: Job? = null

        private var _isRefreshing = MutableLiveData<Boolean>(false)
        val isRefreshing: LiveData<Boolean>
            get() = _isRefreshing

        /**
         * Refreshes data from all libraries across all accounts.
         * Each library is synced sequentially with a small delay to avoid rate limiting.
         * Individual library failures are logged but don't prevent syncing other libraries.
         */
        fun refreshLibrary() {
            Timber.i("refreshLibrary() called")
            repoScope.launch {
                try {
                    withContext(Dispatchers.Main) {
                        _isRefreshing.value = true
                    }
                    // Route each library through its explicit request context. The legacy
                    // repository methods remain only as compatibility bridges for older callers.
                    syncAllLibraries()

                    // TODO: Loading all data into memory :O
                    val audiobooks = bookRepository.getAllBooksAsync()
                    val tracks = trackRepository.getAllTracksAsync()

                    // Group tracks by parent book ID for O(n) lookup instead of O(n²) filtering
                    val tracksByBook = tracks.groupBy { it.parentKey }

                    audiobooks.forEach { book ->
                        // Not necessarily in the right order, but it doesn't matter for updateTrackData
                        val tracksInAudiobook = tracksByBook[book.id] ?: emptyList()
                        bookRepository.updateTrackData(
                            bookId = book.id,
                            bookProgress = tracksInAudiobook.getProgress(),
                            bookDuration = tracksInAudiobook.getDuration(),
                            trackCount = tracksInAudiobook.size,
                        )
                    }

                    // Update library item counts after syncing books
                    Timber.d("Updating library item counts")
                    val allLibraries = libraryRepository.getAllLibraries().first()
                    allLibraries.forEach { library ->
                        val bookCount = bookRepository.getBookCountForLibrary(library.id)
                        libraryRepository.updateItemCount(library.id, bookCount)
                        Timber.d("Updated item count to $bookCount for library ${library.name}")
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    val msg = "Failed to refresh data: ${e.message}"
                    Timber.e(e, "Library sync failed")
                    withContext(Dispatchers.Main) {
                        Toast.makeText(Injector.get().applicationContext(), msg, LENGTH_LONG).show()
                    }
                } finally {
                    withContext(Dispatchers.Main) {
                        _isRefreshing.value = false
                    }
                    Timber.i("refreshLibrary: Sync process complete")
                }
            }
        }

        /**
         * Syncs all libraries from all accounts.
         * NOTE: Phase 1 implementation limitation - This currently still relies on the global
         * PlexConfig URL. Future phases will include server-switching logic to handle
         * libraries from different servers.
         */
        private suspend fun syncAllLibraries() {
            Timber.d("syncAllLibraries: Fetching all libraries from database")
            val allLibraries = libraryRepository.getAllLibraries().first()
            val activeAccountId = requestContextProvider.activeAccountId
            if (activeAccountId.isNullOrBlank()) {
                Timber.w("Skipping library sync because no active account identity is available")
                return
            }
            val authorizedLibraries = allLibraries.filter { it.accountId == activeAccountId }

            Timber.i("syncAllLibraries: Retrieved ${authorizedLibraries.size} authorized libraries")
            authorizedLibraries.forEachIndexed { index, library ->
                Timber.d(
                    "  Library $index: ${library.name} (ID: ${library.id}, Account: ${library.accountId}, Server: ${library.serverId})",
                )
            }

            if (authorizedLibraries.isEmpty()) {
                Timber.w("No libraries found to sync")
                return
            }

            Timber.i("Starting sync for ${authorizedLibraries.size} libraries")
            var successCount = 0
            var failureCount = 0

            for ((index, library) in authorizedLibraries.withIndex()) {
                try {
                    Timber.i(
                        "Syncing library ${index + 1}/${authorizedLibraries.size}: ${library.name} (ID: ${library.id}, Account: ${library.accountId})",
                    )
                    syncLibrary(library)
                    successCount++
                    Timber.d("Successfully synced library: ${library.name}")
                    // Small delay between libraries to avoid rate limiting
                    delay(500)
                } catch (e: Throwable) {
                    // Catch Throwable (not just Exception) so an OutOfMemoryError from parsing a
                    // very large Plex response for one library does not abort syncing the rest.
                    failureCount++
                    Timber.e(e, "Failed to sync library: ${library.name} (ID: ${library.id}, Account: ${library.accountId})")
                    // Continue with next library despite failure
                }
            }

            Timber.i("Library sync complete: $successCount succeeded, $failureCount failed")

            // Update track data after all libraries synced
            updateTrackDataForAllBooks()
        }

        /**
         * Syncs a single library with its own server and account credentials.
         * Configures PlexConfig to use the library's server URL and account's auth token
         * before syncing to ensure correct data is retrieved.
         *
         * Visible for testing - this is the unit under test for the off-network playback fix
         * (persisting the full Connection list on the library row).
         */
        internal suspend fun syncLibrary(library: Library) {
            syncLibraryWithExplicitContext(library, requestContextProvider, plexServerRepository)
        }

        /** Stage 2 path: one explicit context is passed through every library API consumer. */
        private suspend fun syncLibraryWithExplicitContext(
            library: Library,
            contextProvider: PlexRequestContextProvider,
            serverRepository: PlexServerRepository,
        ) {
            val context = when (
                val result = contextProvider.getContext(
                    serverId = library.serverId,
                    libraryId = library.id,
                    reason = PlexConnectionRequestReason.LIBRARY_SYNC,
                )
            ) {
                is PlexRequestContextResult.Success -> result.context
                is PlexRequestContextResult.Failure -> {
                    Timber.e("Library sync context unavailable: ${result.reason}")
                    return
                }
            }
            val server = serverRepository.find(library.serverId)
            if (server == null) {
                Timber.e("Library sync server identity disappeared: ${library.serverId}")
                return
            }

            val discoveredConnections = server.candidates.map { candidate ->
                Connection(
                    uri = candidate.uri,
                    local = candidate.local,
                    relay = candidate.relay,
                    protocol = candidate.protocol,
                    address = candidate.address,
                    port = candidate.port,
                    iPv6 = candidate.iPv6,
                )
            }.ifEmpty { library.connections.orEmpty() }
            libraryRepository.updateLibrary(
                library.copy(
                    // These columns remain a compatibility projection; request code uses context.
                    serverUrl = context.route.uri,
                    connections = discoveredConnections.takeIf { it.isNotEmpty() },
                    chosenConnectionUri = context.route.uri,
                    lastConnectionCheckAt = System.currentTimeMillis(),
                ),
            )

            val numericLibraryId = library.id.removePrefix("plex:library:")
            val bookSyncStatus = bookRepository.refreshDataPaginated(context, library.id, numericLibraryId)
            if (bookSyncStatus == LibraryBookSyncStatus.SUCCESS_WITH_DATA ||
                bookSyncStatus == LibraryBookSyncStatus.SUCCESS_VALID_EMPTY_LIBRARY
            ) {
                trackRepository.refreshDataPaginated(context, library.id, numericLibraryId)
                libraryRepository.updateSyncTimestamp(library.id, System.currentTimeMillis())
                val bookCount = bookRepository.getBookCountForLibrary(library.id)
                libraryRepository.updateItemCount(library.id, bookCount)
            } else {
                Timber.w("Book sync did not complete; continuing independent collection sync status=$bookSyncStatus library=${library.id}")
            }
            collectionSyncMutex.withLock {
                collectionsRepository.refreshCollectionsPaginated(context, library.id, numericLibraryId)
            }
            Timber.i("Successfully synced library with explicit request context: ${library.name}")
        }

        /** Starts a collection-only refresh after library selection without duplicating the full sync. */
        fun refreshCollectionsForLibrary(library: Library) {
            synchronized(this) {
                if (standaloneCollectionRefreshJob?.isActive == true) return
                standaloneCollectionRefreshJob = repoScope.launch {
                    try {
                        val activeAccountId = requestContextProvider.activeAccountId
                        if (activeAccountId != library.accountId) {
                            Timber.w("Skipping collection refresh for non-active account library=${library.id}")
                            return@launch
                        }
                        when (
                            val result = requestContextProvider.getContext(
                                serverId = library.serverId,
                                libraryId = library.id,
                                reason = PlexConnectionRequestReason.LIBRARY_SYNC,
                            )
                        ) {
                            is PlexRequestContextResult.Success -> {
                                collectionSyncMutex.withLock {
                                    collectionsRepository.refreshCollectionsPaginated(
                                        result.context,
                                        library.id,
                                        library.id.removePrefix("plex:library:"),
                                    )
                                }
                            }
                            is PlexRequestContextResult.Failure -> Timber.w("Collection-only context unavailable: ${result.reason}")
                        }
                    } finally {
                        standaloneCollectionRefreshJob = null
                    }
                }
            }
        }

        /**
         * Updates track data (progress, duration, count) for all books.
         * This aggregates track information into the book records.
         */
        private suspend fun updateTrackDataForAllBooks() {
            Timber.d("Updating track data for all books")
            // TODO: Loading all data into memory :O
            val audiobooks = bookRepository.getAllBooksAsync()
            val tracks = trackRepository.getAllTracksAsync()

            // Group tracks by parent book ID for O(n) lookup instead of O(n²) filtering
            val tracksByBook = tracks.groupBy { it.parentKey }

            audiobooks.forEach { book ->
                // Not necessarily in the right order, but it doesn't matter for updateTrackData
                val tracksInAudiobook = tracksByBook[book.id] ?: emptyList()
                bookRepository.updateTrackData(
                    bookId = book.id,
                    bookProgress = tracksInAudiobook.getProgress(),
                    bookDuration = tracksInAudiobook.getDuration(),
                    trackCount = tracksInAudiobook.size,
                )
            }
            Timber.d("Track data update complete")
        }
    }
