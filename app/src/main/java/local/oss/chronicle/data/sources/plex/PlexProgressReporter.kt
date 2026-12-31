package local.oss.chronicle.data.sources.plex

import local.oss.chronicle.data.local.LibraryRepository
import local.oss.chronicle.data.model.Audiobook
import local.oss.chronicle.data.model.MediaItemTrack
import local.oss.chronicle.data.sources.plex.model.getDuration
import local.oss.chronicle.data.sources.plex.model.PlexOffsetProvenance
import local.oss.chronicle.data.sources.plex.model.viewOffsetProvenance
import local.oss.chronicle.data.sources.plex.model.toPlayQueueItemMap
import local.oss.chronicle.architecture.PlexConnectionRequestReason
import local.oss.chronicle.architecture.PlexRequestContext
import local.oss.chronicle.architecture.PlexRequestContextProvider
import local.oss.chronicle.architecture.PlexRequestContextResult
import local.oss.chronicle.features.player.MediaPlayerService.Companion.PLEX_STATE_PAUSED
import local.oss.chronicle.features.player.MediaPlayerService.Companion.PLEX_STATE_STOPPED
import local.oss.chronicle.features.player.ProgressUpdater.Companion.BOOK_FINISHED_END_OFFSET_MILLIS
import local.oss.chronicle.features.player.ProgressDiagnostics
import local.oss.chronicle.features.player.ProgressPositionProvenance
import local.oss.chronicle.features.player.ProgressWritePolicy
import local.oss.chronicle.util.RetryConfig
import local.oss.chronicle.util.RetryResult
import local.oss.chronicle.util.withRetry
import kotlinx.coroutines.delay
import retrofit2.HttpException
import timber.log.Timber
import local.oss.chronicle.util.SecurityUtils
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Reports playback progress to Plex servers with library-aware routing.
 *
 * Creates request-scoped Retrofit instances to avoid global state mutation.
 * Each progress report uses the correct server URL and auth token for the library.
 *
 * This class eliminates the race condition in multi-library setups where concurrent
 * workers would mutate global PlexConfig.url and interfere with each other.
 *
 * @see PlexSyncScrobbleWorker
 */
@Singleton
class PlexProgressReporter
    @Inject
    constructor(
        private val libraryRepository: LibraryRepository,
        private val scopedPlexServiceFactory: ScopedPlexServiceFactory,
        private val requestContextProvider: PlexRequestContextProvider,
    ) {
        companion object {
            /**
             * Retry configuration for progress reporting.
             * Uses shorter delays than default since progress updates are frequent.
             */
            private val PROGRESS_RETRY_CONFIG =
                RetryConfig(
                    maxAttempts = 3,
                    initialDelayMs = 1000L, // 1 second
                    maxDelayMs = 5000L, // Max 5 seconds
                    multiplier = 2.0,
                )
        }

        /**
         * In-memory cache of play queue item IDs by track ID.
         *
         * This maps track IDs (e.g., "plex:12345") to their playQueueItemID values
         * returned from POST /playQueues. These IDs are required for timeline updates
         * to appear in the Plex dashboard.
         *
         * Cleared when playback stops or a new play queue is created.
         *
         * Thread-safe: ConcurrentHashMap handles concurrent reads/writes from
         * worker threads and main thread.
         */
        private val playQueueItemCache = ConcurrentHashMap<String, Long>()

        /**
         * Clears the play queue item cache.
         * Should be called when playback stops or a new audiobook is loaded.
         */
        fun clearPlayQueueCache() {
            playQueueItemCache.clear()
            Timber.d("[PlayQueue] Cleared play queue item cache")
        }

        /**
         * Reports progress to Plex using library-specific connection.
         *
         * @param connection Library-specific server URL and auth token
         * @param track The track being played
         * @param book The audiobook containing the track
         * @param tracks All tracks in the audiobook
         * @param trackProgress Current position in track (ms)
         * @param bookProgress Current position in book (ms)
         * @param playbackState Plex state: "playing", "paused", or "stopped"
         */
        suspend fun reportProgress(
            track: MediaItemTrack,
            book: Audiobook,
            tracks: List<MediaItemTrack>,
            trackProgress: Long,
            bookProgress: Long,
            playbackState: String,
            requestContext: PlexRequestContext,
            orderingId: Long? = null,
            activityAtMs: Long? = null,
            retryCount: Int? = null,
            writeSource: String? = null,
        ) {
            val validation =
                ProgressWritePolicy.validate(
                    expectedTrackId = track.id,
                    trackId = track.id,
                    bookId = book.id,
                    trackPositionMs = trackProgress,
                    trackDurationMs = track.duration,
                    bookPositionMs = bookProgress,
                    bookDurationMs = tracks.sumOf { it.duration }.takeIf { it > 0L } ?: book.duration,
                    provenance = ProgressPositionProvenance.RESTORED_SNAPSHOT,
                )
            if (!validation.accepted) {
                ProgressDiagnostics.record(
                    event = "POSITION_WRITE_REJECTED",
                    trackId = track.id,
                    bookId = book.id,
                    positionMs = trackProgress,
                    reason = "PLEX_REPORT_${validation.reason}",
                    provenance = ProgressPositionProvenance.RESTORED_SNAPSHOT.name,
                )
                throw IllegalArgumentException("Invalid progress snapshot: ${validation.reason}")
            }
            val service = scopedPlexServiceFactory.create(requestContext)

            // Extract numeric IDs for API calls (strip "plex:" prefix)
            val numericTrackId =
                track.id.removePrefix("plex:").toIntOrNull()
                    ?: throw IllegalArgumentException("Invalid track ID: ${track.id}")

            val numericBookId =
                book.id.removePrefix("plex:").toIntOrNull()
                    ?: throw IllegalArgumentException("Invalid book ID: ${book.id}")

            // Resolve play queue item ID from cache, fall back to -1 if not found
            val playQueueItemId = playQueueItemCache[track.id] ?: -1L

            if (playQueueItemId == -1L) {
                Timber.w(
                    "No playQueueItemID cached for track ${track.id}. " +
                        "Dashboard activity may not work. Cache contents: $playQueueItemCache",
                )
            }

            // Report timeline progress with retry
            when (
                val result =
                    withRetry(
                        config = PROGRESS_RETRY_CONFIG,
                        shouldRetry = { error -> isRetryableError(error) },
                        onRetry = { attempt, delay, error ->
                            Timber.w(
                                "[ProgressSync] REMOTE_PROGRESS_RETRY " +
                                    "identity=${track.id.substringAfterLast(':')} attempt=$attempt " +
                                    "delayMs=$delay reason=${error.javaClass.simpleName}",
                            )
                        },
                    ) { _ ->
                        service.progress(
                            ratingKey = numericTrackId.toString(),
                            offset = trackProgress.toString(),
                            playbackTime = trackProgress,
                            playQueueItemId = playQueueItemId,
                            key = "${MediaItemTrack.PARENT_KEY_PREFIX}$numericTrackId",
                            duration = track.duration,
                            playState = playbackState,
                            hasMde = 1,
                        )
                    }
            ) {
                is RetryResult.Success -> {
                    ProgressDiagnostics.record(
                        event = "PROGRESS_WRITE_ACKNOWLEDGED",
                        trackId = track.id,
                        bookId = book.id,
                        positionMs = trackProgress,
                        reason = "timeline_http_success",
                        orderingId = orderingId,
                        activityAtMs = activityAtMs,
                        retryCount = retryCount,
                        source = writeSource,
                    )
                    Timber.i(
                        "[ProgressSync] REMOTE_PROGRESS_SUCCEEDED " +
                            "identity=${track.id.substringAfterLast(':')} state=$playbackState " +
                            "trackPositionMs=$trackProgress playQueueItemId=$playQueueItemId",
                    )
                }
                is RetryResult.Failure -> {
                    // Surface the failure to the WorkManager caller so the durable worker can
                    // retry it. Direct playback-session callers do not use this reporting path.
                    Timber.e(
                        "[ProgressSync] REMOTE_PROGRESS_FAILED " +
                            "identity=${track.id.substringAfterLast(':')} attempts=${result.attemptsMade} " +
                            "reason=${result.error.javaClass.simpleName}",
                    )
                    throw result.error.cause ?: IllegalStateException(result.error.message)
                }
            }

            // Mark track as watched if finished (within 1 second of end)
            val isTrackFinished = trackProgress > track.duration - 1000
            if (isTrackFinished) {
                when (
                    val result =
                        withRetry(
                            config = PROGRESS_RETRY_CONFIG,
                            shouldRetry = { error -> isRetryableError(error) },
                        ) { _ ->
                            service.watched(numericTrackId.toString())
                        }
                ) {
                    is RetryResult.Success -> {
                        Timber.i("Marked track watched: ${track.title}")
                    }
                    is RetryResult.Failure -> {
                        Timber.e("Failed to mark track watched: ${result.error.message}")
                        throw result.error.cause ?: IllegalStateException(result.error.message)
                    }
                }
            }

            // Mark book as watched if finished
            val isBookFinished = isBookCompleted(bookProgress, tracks.getDuration(), playbackState)
            if (isBookFinished) {
                when (
                    val result =
                        withRetry(
                            config = PROGRESS_RETRY_CONFIG,
                            shouldRetry = { error -> isRetryableError(error) },
                        ) { _ ->
                            service.watched(numericBookId.toString())
                        }
                ) {
                    is RetryResult.Success -> {
                        Timber.i("Marked book watched: ${book.title}")
                    }
                    is RetryResult.Failure -> {
                        Timber.e("Failed to mark book watched: ${result.error.message}")
                        throw result.error.cause ?: IllegalStateException(result.error.message)
                    }
                }
            }
        }

        /**
         * Reads the physical Plex track offset after a high-value write. Plex can briefly expose
         * the previous metadata snapshot, so this performs a small bounded propagation window.
         */
        suspend fun verifyProgress(
            track: MediaItemTrack,
            expectedTrackProgressMs: Long,
            requestContext: PlexRequestContext,
        ): ProgressVerification {
            val numericTrackId =
                track.id.removePrefix("plex:").toIntOrNull()
                    ?: return ProgressVerification(
                        status = ProgressVerificationStatus.UNAVAILABLE,
                        expectedPositionMs = expectedTrackProgressMs,
                        observedPositionMs = null,
                        observedProvenance = PlexOffsetProvenance.UNAVAILABLE,
                        attempts = 0,
                    )
            val service = scopedPlexServiceFactory.create(requestContext)
            var lastVerification =
                ProgressVerification(
                    status = ProgressVerificationStatus.UNAVAILABLE,
                    expectedPositionMs = expectedTrackProgressMs,
                    observedPositionMs = null,
                    observedProvenance = PlexOffsetProvenance.UNAVAILABLE,
                    attempts = 0,
                )

            repeat(3) { attemptIndex ->
                val metadata =
                    runCatching {
                        service.retrieveChapterInfo(
                            trackId = numericTrackId,
                            includeChapters = 0,
                        ).plexMediaContainer.metadata
                    }.getOrNull().orEmpty()
                val directory =
                    metadata.firstOrNull { it.ratingKey == numericTrackId.toString() }
                        ?: metadata.firstOrNull()
                val provenance =
                    directory?.viewOffsetProvenance
                        ?: PlexOffsetProvenance.UNAVAILABLE
                lastVerification =
                    ProgressVerificationPolicy.evaluate(
                        expectedPositionMs = expectedTrackProgressMs,
                        observedPositionMs = directory?.viewOffset,
                        observedProvenance = provenance,
                        attempts = attemptIndex + 1,
                    )
                if (lastVerification.status == ProgressVerificationStatus.MATCHED) return lastVerification
                if (attemptIndex < 2) delay(250L shl attemptIndex)
            }
            return lastVerification
        }

        /**
         * Starts a media session on the Plex server and captures play queue item IDs.
         *
         * CRITICAL: The playQueueItemID values from the response are stored in
         * playQueueItemCache and MUST be sent in subsequent timeline updates for
         * Plex dashboard activity reporting to work.
         *
         * This call is non-critical - failure will be logged but will NOT prevent playback.
         *
         * @param bookId The audiobook's rating key (with "plex:" prefix)
         * @param libraryId The library ID this audiobook belongs to
         */
        suspend fun startMediaSession(
            bookId: String,
            libraryId: String,
        ) {
            try {
                Timber.d("[PlayQueue] startMediaSession() called - bookId=$bookId, libraryId=$libraryId")

                // Clear previous play queue cache when starting new session
                clearPlayQueueCache()
                Timber.d("[PlayQueue] Cleared previous play queue cache")

                // Extract numeric book ID
                val numericBookId =
                    bookId.removePrefix("plex:").toIntOrNull()
                        ?: throw IllegalArgumentException("Invalid book ID: $bookId")
                Timber.d("[PlayQueue] Extracted numeric book ID: $numericBookId")

                // Get library to retrieve serverId (machine identifier)
                val library =
                    try {
                        libraryRepository.getLibraryById(libraryId)
                    } catch (e: Exception) {
                        Timber.e(e, "[PlayQueue] Failed to get library for id: $libraryId")
                        return // Non-critical, don't prevent playback
                    }

                if (library == null) {
                    Timber.w("[PlayQueue] Library not found for id: $libraryId. Cannot start media session.")
                    return // Non-critical, don't prevent playback
                }

                Timber.d(
                    "[PlayQueue] Retrieved library from DB - name='${library.name}', " +
                        "serverId='${library.serverId}', serverName='${library.serverName}', " +
                        "serverUrl=${library.serverUrl}, authToken=${if (library.authToken.isNullOrEmpty()) "EMPTY" else "SET"}",
                )

                val serverId = library.serverId
                Timber.d("[PlayQueue] Checking serverId value: '$serverId' (isEmpty=${serverId.isEmpty()})")

                if (serverId.isEmpty()) {
                    Timber.w("[PlayQueue] Server ID not set for library: $libraryId. Cannot start media session.")
                    return // Non-critical, don't prevent playback
                }

                val explicitContext = when (val result = requestContextProvider.getContext(serverId, libraryId, PlexConnectionRequestReason.PLAYBACK_SESSION)) {
                        is PlexRequestContextResult.Success -> result.context
                        is PlexRequestContextResult.Failure -> {
                            Timber.w("[PlayQueue] Request context unavailable: ${result.reason}")
                            return
                        }
                    }
                val service = scopedPlexServiceFactory.create(explicitContext)
                Timber.d("[PlayQueue] Created library-scoped PlexService")

                // Build the media item URI
                val uri = getMediaItemUri(serverId, numericBookId.toString())
                Timber.d("[PlayQueue] Built media item URI for POST /playQueues: ${SecurityUtils.redactSensitiveUrl(uri.toString())}")

                // Start media session and capture play queue response
                Timber.d("[PlayQueue] Calling POST /playQueues with URI: ${SecurityUtils.redactSensitiveUrl(uri.toString())}")
                val response = service.startMediaSession(uri)
                Timber.d(
                    "[PlayQueue] Received API response - playQueueID=${response.mediaContainer?.playQueueID}, metadata count=${response.mediaContainer?.metadata?.size ?: 0}",
                )

                // Extract and cache play queue item IDs
                val playQueueMap = response.toPlayQueueItemMap()
                Timber.d("[PlayQueue] Extracted play queue item map - size=${playQueueMap.size}, contents=$playQueueMap")

                playQueueItemCache.putAll(playQueueMap)
                Timber.d("[PlayQueue] Updated playQueueItemCache - total cached items: ${playQueueItemCache.size}")

                Timber.i(
                    "[PlayQueue] Started media session for book $bookId on server $serverId (library: $libraryId). " +
                        "Cached ${playQueueMap.size} play queue item IDs",
                )
            } catch (e: Exception) {
                // This is non-critical - log but never throw
                Timber.e(e, "[PlayQueue] Failed to start media session for book $bookId: ${e.message}")
            }
        }

        /**
         * Determines if book is completed based on progress.
         * Called when playback pauses/stops to avoid auto-marking during playback.
         *
         * @param bookProgress Current position in book (ms)
         * @param bookDuration Total duration of book (ms)
         * @param playbackState Current playback state
         * @return true if book should be marked as watched
         */
        private fun isBookCompleted(
            bookProgress: Long,
            bookDuration: Long,
            playbackState: String,
        ): Boolean {
            // Only consider book finished when user explicitly pauses/stops near the end
            val isNearEnd = bookDuration - bookProgress < BOOK_FINISHED_END_OFFSET_MILLIS
            val hasUserStopped = playbackState == PLEX_STATE_PAUSED || playbackState == PLEX_STATE_STOPPED
            return isNearEnd && hasUserStopped
        }

        /**
         * Determines if an error is transient and should be retried.
         *
         * Retryable errors:
         * - Network timeouts and connection failures
         * - HTTP 5xx server errors
         *
         * Non-retryable errors:
         * - HTTP 401/403 authentication/authorization failures
         * - HTTP 404 not found
         * - Other client errors (4xx)
         *
         * @param error The error to check
         * @return true if the error is retryable
         */
        private fun isRetryableError(error: Throwable): Boolean {
            return when (error) {
                is SocketTimeoutException,
                is UnknownHostException,
                is ConnectException,
                is IOException,
                -> true
                is HttpException -> {
                    // Only retry server errors (5xx), not client errors (4xx)
                    // Specifically do NOT retry 401/403 auth errors
                    error.code() in 500..599
                }
                else -> false
            }
        }
    }
