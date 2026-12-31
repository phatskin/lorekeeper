package local.oss.chronicle.data.local

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import local.oss.chronicle.data.model.Chapter
import local.oss.chronicle.data.model.MediaItemTrack
import local.oss.chronicle.data.model.asChapter
import local.oss.chronicle.data.model.filterTransitionMarkers
import local.oss.chronicle.data.model.normalizeCanonical
import local.oss.chronicle.data.sources.plex.ScopedPlexServiceFactory
import local.oss.chronicle.data.sources.plex.DownloadedMediaLocator
import local.oss.chronicle.data.sources.plex.model.toChapter
import local.oss.chronicle.architecture.PlexConnectionRequestReason
import local.oss.chronicle.architecture.PlexRequestContextProvider
import local.oss.chronicle.architecture.PlexRequestContextResult
import local.oss.chronicle.features.player.ChapterTimelineDiagnostics
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * A repository abstracting all [Chapter]s
 *
 * TODO: this is a work in progress- usage is not recommended. Eventually we will silently move
 *       all chapters from being an attribute of [Audiobook] into this repo
 *
 * */
interface IChapterRepository {
    /**
     * Loads m4b chapter data and any other audiobook details which are not loaded in by default
     * by [BookRepository] or [TrackRepository] and saves results to the DB
     */
    suspend fun loadChapterData(
        bookId: String,
        isAudiobookCached: Boolean,
        tracks: List<MediaItemTrack>,
    )
}

@Singleton
class ChapterRepository
    @Inject
    constructor(
        private val chapterDao: ChapterDao,
        private val prefsRepo: PrefsRepo,
        private val scopedPlexServiceFactory: ScopedPlexServiceFactory,
        private val plexRequestContextProvider: PlexRequestContextProvider,
        private val libraryRepository: LibraryRepository,
        private val downloadedMediaLocator: DownloadedMediaLocator? = null,
    ) : IChapterRepository {
        override suspend fun loadChapterData(
            bookId: String,
            isAudiobookCached: Boolean,
            tracks: List<MediaItemTrack>,
        ) = withContext(Dispatchers.IO) {
            ChapterTimelineDiagnostics.trackOrder(bookId, tracks)
            Timber.i(
                "[Chapters] LOAD source=REMOTE book=${bookId.substringAfterLast(':')} " +
                    "tracks=${tracks.size}",
            )
            val loadedChapters: List<Chapter> =
                try {
                    tracks.mapIndexed { trackListPosition, track ->
                        // Extract numeric ID for Plex API call
                        val numericTrackId =
                            track.id.removePrefix("plex:").toIntOrNull()
                                ?: return@mapIndexed emptyList()

                        // Get libraryId from the track
                        val libraryId = track.libraryId
                        if (libraryId.isEmpty()) {
                            Timber.w("Track ${track.id} has no libraryId, skipping chapter load")
                            return@mapIndexed emptyList()
                        }

                        val library = libraryRepository.getLibraryById(libraryId)
                        if (library == null) {
                            Timber.e("No library identity for $libraryId (track ${track.id})")
                            return@mapIndexed emptyList()
                        }
                        val context = when (val result = plexRequestContextProvider.getContext(library.serverId, libraryId, PlexConnectionRequestReason.REMOTE_PLAYBACK)) {
                            is PlexRequestContextResult.Success -> result.context
                            is PlexRequestContextResult.Failure -> {
                                Timber.w("No Plex request context for $libraryId: ${result.reason}")
                                return@mapIndexed emptyList()
                            }
                        }
                        val scopedService = scopedPlexServiceFactory.create(context)

                        val networkChapters =
                            scopedService.retrieveChapterInfo(numericTrackId)
                                .plexMediaContainer.metadata.firstOrNull()?.plexChapters
                        ChapterTimelineDiagnostics.raw(
                            bookId = bookId,
                            track = track,
                            trackListPosition = trackListPosition,
                            chapters = networkChapters,
                        )
                        Timber.d(
                            "[Chapters] TRACK_LOAD source=REMOTE " +
                                "chapterCount=${networkChapters?.size ?: 0}",
                        )
                        // If no chapters for this track, make a chapter from the current track
                        val trackDownloaded = downloadedMediaLocator?.let { locator ->
                            locator.locate(track).localFile != null
                        } ?: isAudiobookCached
                        networkChapters?.map { plexChapter ->
                            plexChapter.toChapter(
                                trackId = track.id,
                                trackDiscNumber = track.discNumber,
                                downloaded = trackDownloaded,
                                bookId = bookId,
                            )
                        }?.filterTransitionMarkers().takeIf { !it.isNullOrEmpty() }
                            ?: listOf(track.asChapter(0L, bookId).copy(downloaded = trackDownloaded))
                    }.flatten()
                } catch (t: Throwable) {
                    Timber.e("Failed to load chapters: $t")
                    emptyList()
                }
            val normalization = loadedChapters.normalizeCanonical(trackOrder = tracks)
            Timber.i(
                "[Chapters] NORMALIZE input=${normalization.inputCount} " +
                    "output=${normalization.chapters.size} " +
                    "duplicates=${normalization.duplicatesRemoved}",
            )
            val chapters = normalization.chapters
            ChapterTimelineDiagnostics.canonical(bookId, chapters, tracks)
            // Delete existing chapters for this book to prevent duplicates
            // (uid auto-generation means OnConflictStrategy.REPLACE won't detect duplicates)
            chapterDao.deleteByBookId(bookId)
            chapterDao.insertAll(chapters)
            Timber.i(
                "[Chapters] PERSIST book=${bookId.substringAfterLast(':')} count=${chapters.size}",
            )
        }
    }
