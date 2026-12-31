package local.oss.chronicle.data.local

import androidx.lifecycle.LiveData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import local.oss.chronicle.data.model.*
import local.oss.chronicle.features.player.ChapterTimelineDiagnostics
import androidx.lifecycle.map
import local.oss.chronicle.data.sources.MediaSource
import local.oss.chronicle.data.sources.plex.ScopedPlexServiceFactory
import local.oss.chronicle.data.sources.plex.ProgressWriteCoordinator
import local.oss.chronicle.architecture.PlexRequestContextProvider
import local.oss.chronicle.architecture.PlexRequestContext
import local.oss.chronicle.architecture.PlexConnectionRequestReason
import local.oss.chronicle.architecture.PlexRequestContextResult
import local.oss.chronicle.data.sources.plex.model.asAudiobooks
import local.oss.chronicle.data.sources.plex.model.getDuration
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

enum class LibraryBookSyncStatus {
    SUCCESS_WITH_DATA,
    SUCCESS_VALID_EMPTY_LIBRARY,
    SKIPPED_OFFLINE,
    INVALID_RESPONSE,
    INVALID_EMPTY_RESPONSE,
    CONTEXT_FAILURE,
}

/** A repository abstracting all [Audiobook]s from all [MediaSource]s */
interface IBookRepository {
    /** Return all [Audiobook]s in the DB, sorted by [Audiobook.titleSort] */
    fun getAllBooks(): LiveData<List<Audiobook>>

    /** Return all [AudiobookListItem]s in the DB - lightweight projection for list views */
    fun getAllBooksLightweight(): LiveData<List<AudiobookListItem>>

    suspend fun getAllBooksAsync(): List<Audiobook>

    /** Return all [AudiobookListItem]s async - lightweight projection for list views */
    suspend fun getAllBooksLightweightAsync(): List<AudiobookListItem>

    suspend fun getRandomBookAsync(): Audiobook

    /** Refreshes the data in the local database with elements from the network */
    /** Returns the number of books in the repository */
    suspend fun getBookCount(): Int

    /** Returns the number of books in a specific library */
    suspend fun getBookCountForLibrary(libraryId: String): Int

    /** Removes all books from the local database */
    suspend fun clear()

    /** Updates the book with information regarding the tracks contained within the book */
    suspend fun updateTrackData(
        bookId: String,
        bookProgress: Long,
        bookDuration: Long,
        trackCount: Int,
    )

    /**
     * Returns a [LiveData<Audiobook>] corresponding to an [Audiobook] with the [Audiobook.id]
     * equal to [id]
     */
    fun getAudiobook(id: String): LiveData<Audiobook?>

    suspend fun getAudiobookAsync(bookId: String): Audiobook?

    /**
     * Returns the [getBookCount] most recently added books in the local database, ordered by most
     * recently added to added the longest time ago
     */
    fun getRecentlyAdded(): LiveData<List<Audiobook>>

    suspend fun getRecentlyAddedAsync(): List<Audiobook>

    /**
     * Returns the [getBookCount] most recently added listened to books in the local database,
     * ordered from most recently listened to last listened book
     */
    fun getRecentlyListened(): LiveData<List<Audiobook>>

    /**
     * Returns the [getBookCount] most recently added listened to books in the local database,
     * ordered from most recently listened to last listened book
     */
    suspend fun getRecentlyListenedAsync(): List<Audiobook>

    /**
     * Update the [Audiobook.lastViewedAt] and [Audiobook.progress] fields to [currentTime] and
     * [progress], respectively for a book with id [bookId]
     */
    suspend fun updateProgress(
        bookId: String,
        currentTime: Long,
        progress: Long,
    )

    /**
     * Return a [LiveData<List<Audiobook>>] of all audiobooks containing [query] within their
     * [Audiobook.author] or [Audiobook.title] fields
     */
    fun search(query: String): LiveData<List<Audiobook>>

    /**
     * Return a [List<Audiobook>] of all audiobooks containing [query] within their
     * [Audiobook.author] or [Audiobook.title] fields
     */
    suspend fun searchAsync(query: String): List<Audiobook>

    /**
     * Return the [Audiobook] which has been listened to the most recently. Specifically, look for
     * the [Audiobook.lastViewedAt] field which is largest among all [Audiobook]s in the local DB
     */
    suspend fun getMostRecentlyPlayed(): Audiobook

    /**
     * Returns a [LiveData<List<Audiobook>>] with all [Audiobook]s in the local DB where
     * [Audiobook.isCached] == true.
     */
    fun getCachedAudiobooks(): LiveData<List<Audiobook>>

    /**
     * Returns a [List<Audiobook>] with all [Audiobook]s in the local DB where [Audiobook.isCached] == true.
     */
    suspend fun getCachedAudiobooksAsync(): List<Audiobook>

    /** Sets the [Audiobook.isCached] for all [Audiobook]s in the DB to false */
    suspend fun uncacheAll()

    /**
     * Loads m4b chapter data and any other audiobook details which are not loaded in by default
     * from the network and saves it to the DB if there are chapters found. Pass [forceNetwork]
     * to determine if network data (progress, metadata) ought to be preferred
     *
     * @return true if chapter data was found and added to db, otherwise false
     */
    suspend fun syncAudiobook(
        audiobook: Audiobook,
        tracks: List<MediaItemTrack>,
        forceNetwork: Boolean = false,
    ): Boolean

    /** Updates the column uniquely identified by [Audiobook.id] to the new [Audiobook] */
    suspend fun update(audiobook: Audiobook)

    /**
     * Updates the [Audiobook.isCached] column to be true for the [Audiobook] uniquely identified
     * by [Audiobook.id] == [bookId]
     */
    suspend fun updateCachedStatus(
        bookId: String,
        isCached: Boolean,
    )

    /** Sets the book's [Audiobook.progress] to 0 in the DB and the server */
    suspend fun setWatched(bookId: String)

    suspend fun setUnwatched(bookId: String)

    /** Loads an [Audiobook] in from the network */
    suspend fun fetchBookAsync(
        bookId: String,
        libraryId: String,
    ): Audiobook?

}

@Singleton
class BookRepository
    @Inject
    constructor(
        private val bookDao: BookDao,
        private val prefsRepo: PrefsRepo,
        private val chapterRepository: IChapterRepository,
        private val chapterDao: ChapterDao,
        private val scopedPlexServiceFactory: ScopedPlexServiceFactory,
        private val plexRequestContextProvider: PlexRequestContextProvider,
        private val libraryRepository: LibraryRepository,
    ) : IBookRepository {
        // TODO: observe prefsRepo.offlineMode?

        /** Removes only exact logical duplicates left by older persistence paths. */
        private fun repairDuplicatePersistedChapters(
            persisted: List<Chapter>,
            normalization: ChapterNormalizationResult,
        ): Int {
            if (normalization.duplicatesRemoved == 0) return 0

            val seen = HashSet<CanonicalChapterIdentity>()
            val duplicateUids =
                persisted
                    .filter { !seen.add(it.canonicalIdentity()) }
                    .map { it.uid }
                    .filter { it > 0L }
                    .distinct()
            return if (duplicateUids.isNotEmpty()) {
                val removed = chapterDao.removeAll(duplicateUids)
                Timber.i(
                    "[Chapters] REPAIR_DUPLICATES removed=$removed " +
                        "candidates=${duplicateUids.size}",
                )
                removed
            } else {
                0
            }
        }

        /**
         * Limits the number of elements returned in cases where it doesn't make sense to return all
         * elements in the database
         */
        private val limitReturnCount = 25

        override fun getAllBooks(): LiveData<List<Audiobook>> {
            // Use lightweight query and convert to Audiobook for backwards compatibility
            return bookDao.getAllRowsLightweight(prefsRepo.offlineMode).map { items ->
                items.toAudiobooks()
            }
        }
    
        override fun getAllBooksLightweight(): LiveData<List<AudiobookListItem>> {
            return bookDao.getAllRowsLightweight(prefsRepo.offlineMode)
        }

        override suspend fun getBookCount(): Int {
            return withContext(Dispatchers.IO) {
                bookDao.getBookCount()
            }
        }

        override suspend fun getBookCountForLibrary(libraryId: String): Int {
            return withContext(Dispatchers.IO) {
                bookDao.getBookCountForLibrary(libraryId)
            }
        }

        /** Explicit library-sync boundary; does not consult PlexPrefsRepo or the global service. */
        suspend fun refreshDataPaginated(
            context: PlexRequestContext,
            libraryId: String,
            numericLibraryId: String,
        ): LibraryBookSyncStatus {
            if (prefsRepo.offlineMode) return LibraryBookSyncStatus.SKIPPED_OFFLINE
            val networkBooks = mutableListOf<Audiobook>()
            return withContext(Dispatchers.IO) {
                var booksLeft = 1L
                var page = 0
                var firstResponse: local.oss.chronicle.data.sources.plex.model.PlexMediaContainer? = null
                while (booksLeft > 0 && page < 5000) {
                    val response = scopedPlexServiceFactory
                        .create(context)
                        .retrieveAlbumPage(numericLibraryId, page * 100)
                        .plexMediaContainer
                    if (firstResponse == null) firstResponse = response
                    if (!isValidPage(response, page)) {
                        Timber.w(
                            "[LIBRARY_SYNC] SYNC_RESULT status=INVALID_RESPONSE library=${safeLibraryId(libraryId)} " +
                                "page=$page total=${response.totalSize} size=${response.size} offset=${response.offset}",
                        )
                        return@withContext LibraryBookSyncStatus.INVALID_RESPONSE
                    }
                    booksLeft = response.totalSize - (response.offset + response.size)
                    networkBooks += response.asAudiobooks(libraryId)
                    page++
                }
                val localBooks = bookDao.getAudiobooks()
                val localBooksForLibrary = localBooks.filter { it.libraryId == libraryId }
                val emptyResponse = networkBooks.isEmpty()
                val library = libraryRepository.getLibraryById(libraryId)
                if (library == null) {
                    Timber.w("[LIBRARY_SYNC] SYNC_RESULT status=CONTEXT_FAILURE library=${safeLibraryId(libraryId)}")
                    return@withContext LibraryBookSyncStatus.CONTEXT_FAILURE
                }
                val confirmedEmpty =
                    emptyResponse &&
                        library.itemCount == 0 &&
                        firstResponse?.let(::isConfirmedEmpty) == true
                Timber.i(
                    "[LIBRARY_CACHE] CACHE_BEFORE_SYNC library=${safeLibraryId(libraryId)} " +
                        "books=${localBooksForLibrary.size} networkBooks=${networkBooks.size}",
                )
                if (emptyResponse && !confirmedEmpty) {
                    Timber.w(
                        "[LIBRARY_SYNC] SYNC_RESULT status=INVALID_EMPTY_RESPONSE " +
                            "library=${safeLibraryId(libraryId)} preserved=${localBooksForLibrary.size}",
                    )
                    return@withContext LibraryBookSyncStatus.INVALID_EMPTY_RESPONSE
                }
                val merged = networkBooks.map { network ->
                    localBooks.firstOrNull { it.id == network.id }?.let { local ->
                        Audiobook.merge(network = network, local = local)
                    } ?: network
                }
                val networkIds = networkBooks.map { it.id }
                val removed = localBooksForLibrary.filter { it.id !in networkIds }
                bookDao.replaceLibraryRows(removed.map { it.id }, merged)
                prefsRepo.lastRefreshTimeStamp = System.currentTimeMillis()
                val status = if (confirmedEmpty) {
                    LibraryBookSyncStatus.SUCCESS_VALID_EMPTY_LIBRARY
                } else {
                    LibraryBookSyncStatus.SUCCESS_WITH_DATA
                }
                Timber.i(
                    "[LIBRARY_SYNC] SYNC_RESULT status=$status " +
                        "library=${safeLibraryId(libraryId)} books=${networkBooks.size} removed=${removed.size}",
                )
                status
            }
        }

        override suspend fun clear() {
            withContext(Dispatchers.IO) {
                bookDao.clear()
            }
        }

        override suspend fun updateTrackData(
            bookId: String,
            bookProgress: Long,
            bookDuration: Long,
            trackCount: Int,
        ) {
            withContext(Dispatchers.IO) {
                bookDao.updateTrackData(bookId, bookProgress, bookDuration, trackCount)
            }
        }

        override fun getAudiobook(id: String): LiveData<Audiobook?> {
            return bookDao.getAudiobook(id, prefsRepo.offlineMode)
        }

        override fun getRecentlyAdded(): LiveData<List<Audiobook>> {
            return bookDao.getRecentlyAdded(limitReturnCount, prefsRepo.offlineMode)
        }

        override suspend fun getRecentlyAddedAsync(): List<Audiobook> {
            return withContext(Dispatchers.IO) {
                bookDao.getRecentlyAddedAsync(limitReturnCount, prefsRepo.offlineMode)
            }
        }

        override fun getRecentlyListened(): LiveData<List<Audiobook>> {
            return bookDao.getRecentlyListened(limitReturnCount, prefsRepo.offlineMode)
        }

        override suspend fun getRecentlyListenedAsync(): List<Audiobook> {
            return withContext(Dispatchers.IO) {
                bookDao.getRecentlyListenedAsync(limitReturnCount, prefsRepo.offlineMode)
            }
        }

        override suspend fun updateProgress(
            bookId: String,
            currentTime: Long,
            progress: Long,
        ) {
            withContext(Dispatchers.IO) {
                bookDao.updateProgress(bookId, currentTime, progress)
            }
        }

        override suspend fun searchAsync(query: String): List<Audiobook> {
            return withContext(Dispatchers.IO) {
                bookDao.searchAsync("%$query%", prefsRepo.offlineMode)
            }
        }

        override fun search(query: String): LiveData<List<Audiobook>> {
            return bookDao.search("%$query%", prefsRepo.offlineMode)
        }

        override suspend fun update(audiobook: Audiobook) {
            withContext(Dispatchers.IO) {
                // set the chapters stored in the db to also be cached
                bookDao.update(audiobook)
            }
        }

        override suspend fun updateCachedStatus(
            bookId: String,
            isCached: Boolean,
        ) {
            withContext(Dispatchers.IO) {
                // set the chapters stored in the db to also be cached
                bookDao.updateCachedStatus(bookId, isCached)
                val audiobook = bookDao.getAudiobookAsync(bookId)
                audiobook?.let { book ->
                    bookDao.update(
                        book.copy(chapters = book.chapters.map { it.copy(downloaded = isCached) }),
                    )
                }
            }
        }

        override suspend fun setWatched(bookId: String) {
            withContext(Dispatchers.IO) {
                try {
                    // Extract numeric ID for Plex API call
                    val numericId = bookId.removePrefix("plex:").toIntOrNull() ?: return@withContext

                    // Get audiobook to determine library ID
                    val audiobook = bookDao.getAudiobookAsync(bookId)
                    if (audiobook == null) {
                        Timber.w("Cannot set watched status - audiobook not found: $bookId")
                        return@withContext
                    }

                    val library = libraryRepository.getLibraryById(audiobook.libraryId) ?: return@withContext
                    val context = requestContextFor(audiobook.libraryId) ?: return@withContext
                    val scopedService = scopedPlexServiceFactory.create(context)

                    ProgressWriteCoordinator.withLock(
                        ProgressWriteCoordinator.bookKey(
                            serverId = library.serverId,
                            accountId = library.accountId,
                            libraryId = audiobook.libraryId,
                            bookId = bookId,
                        ),
                    ) {
                        // Use scoped service to call the correct server
                        scopedService.watched(numericId.toString())
                        bookDao.setWatched(bookId)
                        bookDao.resetBookProgress(bookId)
                    }
                } catch (t: Throwable) {
                    Timber.e(t, "Failed to update watched status for bookId=$bookId")
                }
            }
        }

        override suspend fun setUnwatched(bookId: String) {
            withContext(Dispatchers.IO) {
                try {
                    // Extract numeric ID for Plex API call
                    val numericId = bookId.removePrefix("plex:").toIntOrNull() ?: return@withContext

                    // Get audiobook to determine library ID
                    val audiobook = bookDao.getAudiobookAsync(bookId)
                    if (audiobook == null) {
                        Timber.w("Cannot set unwatched status - audiobook not found: $bookId")
                        return@withContext
                    }

                    val library = libraryRepository.getLibraryById(audiobook.libraryId) ?: return@withContext
                    val context = requestContextFor(audiobook.libraryId) ?: return@withContext
                    val scopedService = scopedPlexServiceFactory.create(context)

                    ProgressWriteCoordinator.withLock(
                        ProgressWriteCoordinator.bookKey(
                            serverId = library.serverId,
                            accountId = library.accountId,
                            libraryId = audiobook.libraryId,
                            bookId = bookId,
                        ),
                    ) {
                        // Use scoped service to call the correct server
                        scopedService.unwatched(numericId.toString())
                        bookDao.setUnwatched(bookId)
                    }
                } catch (t: Throwable) {
                    Timber.e(t, "Failed to update unwatched status for bookId=$bookId")
                }
            }
        }

        override suspend fun getMostRecentlyPlayed(): Audiobook {
            return bookDao.getMostRecent() ?: EMPTY_AUDIOBOOK
        }

        /**
         * Returns canonical chapter metadata already stored locally. Restoration must not use Plex or
         * the network-filtered UI queries to reconstruct a paused Now Playing presentation.
         */
        suspend fun getPersistedChaptersForBook(
            bookId: String,
            trackIds: Set<String>,
            tracks: List<MediaItemTrack> = emptyList(),
        ): List<Chapter> = withContext(Dispatchers.IO) {
            val persisted = chapterDao.getChapters()
                .asSequence()
                .filter { it.bookId == bookId && it.trackId in trackIds }
                .toList()
            ChapterTimelineDiagnostics.room(bookId, persisted, tracks)
            val normalization = persisted.normalizeCanonical(trackOrder = tracks)
            val repairedCount = repairDuplicatePersistedChapters(persisted, normalization)
            ChapterTimelineDiagnostics.roomSummary(
                bookId = bookId,
                inputCount = persisted.size,
                canonicalCount = normalization.chapters.size,
                duplicateCount = normalization.duplicatesRemoved,
                repairedCount = repairedCount,
            )
            normalization.chapters.filterTransitionMarkers()
        }

        override suspend fun getAudiobookAsync(bookId: String): Audiobook? {
            return withContext(Dispatchers.IO) {
                bookDao.getAudiobookAsync(bookId)
            }
        }

        override fun getCachedAudiobooks(): LiveData<List<Audiobook>> {
            return bookDao.getCachedAudiobooks()
        }

        override suspend fun getCachedAudiobooksAsync(): List<Audiobook> {
            return withContext(Dispatchers.IO) {
                bookDao.getCachedAudiobooksAsync()
            }
        }

        override suspend fun uncacheAll() {
            withContext(Dispatchers.IO) {
                bookDao.uncacheAll()
            }
        }

        override suspend fun getAllBooksAsync(): List<Audiobook> {
            // Use lightweight query and convert to Audiobook for backwards compatibility
            return withContext(Dispatchers.IO) {
                bookDao.getAllBooksLightweightAsync(prefsRepo.offlineMode).toAudiobooks()
            }
        }
    
        override suspend fun getAllBooksLightweightAsync(): List<AudiobookListItem> {
            return withContext(Dispatchers.IO) {
                bookDao.getAllBooksLightweightAsync(prefsRepo.offlineMode)
            }
        }

        override suspend fun getRandomBookAsync(): Audiobook {
            return withContext(Dispatchers.IO) {
                bookDao.getRandomBookAsync() ?: EMPTY_AUDIOBOOK
            }
        }

        override suspend fun syncAudiobook(
            audiobook: Audiobook,
            tracks: List<MediaItemTrack>,
            forceNetwork: Boolean,
        ): Boolean {
            // Book-relative progress and chapter order must use the same physical track order as
            // playback restoration, regardless of the order returned by a network response.
            val orderedTracks = tracks.sorted()
            Timber.i(
                "Loading chapter data. Book ID is ${audiobook.id}, it is ${
                    if (audiobook.isCached) "cached" else "uncached"
                }, tracks are $tracks",
            )
            withContext(Dispatchers.IO) {
                // Delegate chapter loading to ChapterRepository (library-aware)
                try {
                    chapterRepository.loadChapterData(audiobook.id, audiobook.isCached, orderedTracks)
                } catch (t: Throwable) {
                    Timber.e("Failed to load chapters: $t")
                    return@withContext false
                }

                // Read chapters back from database, filtering by track IDs
                val trackIds = orderedTracks.map { it.id }.toSet()
                val persistedChapters: List<Chapter> =
                    try {
                        chapterDao.getChapters().filter { chapter ->
                            trackIds.contains(chapter.trackId) && chapter.bookId == audiobook.id
                        }.filterTransitionMarkers()
                    } catch (t: Throwable) {
                        Timber.e("Failed to retrieve chapters from database: $t")
                        emptyList()
                    }

                ChapterTimelineDiagnostics.room(audiobook.id, persistedChapters, tracks)

                val normalization = persistedChapters.normalizeCanonical(trackOrder = orderedTracks)
                val repairedCount = repairDuplicatePersistedChapters(persistedChapters, normalization)
                ChapterTimelineDiagnostics.roomSummary(
                    bookId = audiobook.id,
                    inputCount = persistedChapters.size,
                    canonicalCount = normalization.chapters.size,
                    duplicateCount = normalization.duplicatesRemoved,
                    repairedCount = repairedCount,
                )
                val chapters = normalization.chapters
                ChapterTimelineDiagnostics.canonical(audiobook.id, chapters, orderedTracks)
                Timber.i(
                    "[Chapters] NORMALIZE source=ROOM book=${audiobook.id.substringAfterLast(':')} " +
                        "input=${normalization.inputCount} output=${chapters.size} " +
                        "duplicates=${normalization.duplicatesRemoved}",
                )

                Timber.i("Loaded chapters: ${chapters.map { "[${it.index}/${it.discNumber}]" }}")

                val networkBook =
                    try {
                        val retrievedBook = fetchBookAsync(audiobook.id, audiobook.libraryId)
                        retrievedBook ?: return@withContext false
                    } catch (t: Throwable) {
                        Timber.e("Failed to load audiobook update: $t")
                        return@withContext false
                    }

                val merged =
                    Audiobook.merge(
                        network = networkBook,
                        local = audiobook,
                        forceNetwork = forceNetwork,
                    ).copy(
                        progress = orderedTracks.getProgress(),
                        duration = orderedTracks.getDuration(),
                        chapters = chapters,
                    )
                bookDao.update(merged)
            }
            return true
        }

        override suspend fun fetchBookAsync(
            bookId: String,
            libraryId: String,
        ): Audiobook? =
            withContext(Dispatchers.IO) {
                try {
                    // Extract numeric ID for Plex API call
                    val numericId = bookId.removePrefix("plex:").toIntOrNull() ?: return@withContext null

                    val context = requestContextFor(libraryId) ?: return@withContext null
                    val scopedService = scopedPlexServiceFactory.create(context)

                    Timber.d("Fetching book metadata for bookId=$bookId from libraryId=$libraryId")

                    // Use scoped service to call the correct server
                    scopedService.retrieveAlbum(numericId)
                        .plexMediaContainer
                        .asAudiobooks(libraryId) // Tag with the correct libraryId
                        .firstOrNull()
                } catch (t: Throwable) {
                    Timber.e(t, "Failed to fetch book async for bookId=$bookId, libraryId=$libraryId")
                    null
                }
            }

        suspend fun deleteByLibraryId(libraryId: String) {
            withContext(Dispatchers.IO) {
                bookDao.deleteByLibraryId(libraryId)
            }
        }

        private suspend fun requestContextFor(libraryId: String): PlexRequestContext? {
            val library = libraryRepository.getLibraryById(libraryId)
            if (library == null) {
                Timber.w("Cannot resolve Plex request context; library not found: $libraryId")
                return null
            }
            return when (val result = plexRequestContextProvider.getContext(library.serverId, libraryId, PlexConnectionRequestReason.REMOTE_PLAYBACK)) {
                is PlexRequestContextResult.Success -> result.context
                is PlexRequestContextResult.Failure -> {
                    Timber.w("Cannot resolve Plex request context for $libraryId: ${result.reason}")
                    null
                }
            }
        }

        private fun isValidPage(
            response: local.oss.chronicle.data.sources.plex.model.PlexMediaContainer,
            page: Int,
        ): Boolean {
            if (response.totalSize < 0 || response.size < 0 || response.offset < 0) return false
            if (response.size > response.totalSize) return false
            if (page > 0 && response.offset == 0L && response.totalSize > 0L) return false
            return response.offset + response.size <= response.totalSize
        }

        private fun isConfirmedEmpty(
            response: local.oss.chronicle.data.sources.plex.model.PlexMediaContainer,
        ): Boolean = response.totalSize == 0L && response.size == 0L && response.offset == 0L

        private fun safeLibraryId(libraryId: String): String = libraryId.substringAfterLast(':')
    }
