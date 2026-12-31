package local.oss.chronicle.data.sources.plex

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import local.oss.chronicle.application.Injector
import local.oss.chronicle.data.local.ITrackRepository.Companion.TRACK_NOT_FOUND
import local.oss.chronicle.data.model.NO_AUDIOBOOK_FOUND_ID
import local.oss.chronicle.data.model.getTrackStartTime
import local.oss.chronicle.data.sources.plex.model.getDuration
import local.oss.chronicle.architecture.PlexConnectionRequestReason
import local.oss.chronicle.architecture.PlexRequestContextProvider
import local.oss.chronicle.architecture.PlexRequestContextResult
import local.oss.chronicle.features.player.ProgressDiagnostics
import local.oss.chronicle.features.player.ProgressPositionProvenance
import local.oss.chronicle.features.player.ProgressWritePolicy
import timber.log.Timber

data class ProgressReportSnapshot(
    val trackPositionMs: Long,
    val bookPositionMs: Long,
    val savedAtMs: Long,
)

data class ProgressReportSelection(
    val snapshot: ProgressReportSnapshot,
    val superseded: Boolean,
)

/** Chooses the latest local value, without treating a timestamp-only change as a lost report. */
object ProgressReportPolicy {
    const val MATERIAL_POSITION_DELTA_MS = 1_000L

    fun selectLatest(
        queued: ProgressReportSnapshot,
        current: ProgressReportSnapshot,
    ): ProgressReportSelection {
        val currentIsNewer = current.savedAtMs > queued.savedAtMs
        val currentValueIsAhead =
            current.trackPositionMs - queued.trackPositionMs >= MATERIAL_POSITION_DELTA_MS ||
                current.bookPositionMs - queued.bookPositionMs >= MATERIAL_POSITION_DELTA_MS
        val useCurrent = currentIsNewer || currentValueIsAhead
        return ProgressReportSelection(
            snapshot = if (useCurrent) current else queued,
            superseded = useCurrent && current != queued,
        )
    }
}

/**
 * Reports playback progress to Plex server using library-aware connections.
 *
 * Migrated from Worker to CoroutineWorker to properly handle suspend functions
 * and return Result only after async work completes.
 *
 * This worker eliminates the race condition in multi-library setups by using
 * [PlexProgressReporter] which creates request-scoped Retrofit instances instead
 * of mutating global [PlexConfig.url].
 *
 * @see PlexProgressReporter
 * @see docs/architecture/progress-reporting-overhaul.md
 */
class PlexSyncScrobbleWorker(
    context: Context,
    workerParameters: WorkerParameters,
) : CoroutineWorker(context, workerParameters) {
    // Inject dependencies via Injector.get() (WorkManager doesn't support constructor injection easily)
    private val trackRepository = Injector.get().trackRepo()
    private val bookRepository = Injector.get().bookRepo()
    private val progressReporter = Injector.get().progressReporter()
    private val progressSyncStateStore = Injector.get().progressSyncStateStore()
    private val requestContextProvider: PlexRequestContextProvider = Injector.get().plexRequestContextProvider()
    private val libraryRepository = Injector.get().libraryRepository()

    /**
     * Executes progress reporting with proper async handling.
     * Returns only after all API calls complete or fail.
     *
     * @return Result.success() if progress was reported successfully
     *         Result.retry() if a transient error occurred (network timeout, etc.)
     *         Result.failure() if a permanent error occurred (auth failure, etc.)
     */
    override suspend fun doWork(): Result {
        val trackId = inputData.requireString(TRACK_ID_ARG)
        val libraryId = inputData.requireString(LIBRARY_ID_ARG)
        val orderingId = inputData.getLong(ORDERING_ID_ARG, 0L)
        val orderingKey = inputData.getString(SYNC_KEY_ARG)
            ?: libraryRepository.getLibraryById(libraryId)?.let {
                ProgressWriteCoordinator.key(it.serverId, it.accountId, libraryId, trackId)
            }
            ?: ProgressWriteCoordinator.key(libraryId, trackId)
        return ProgressWriteCoordinator.withLock(orderingKey) {
            val durableCurrent = orderingId <= 0L || progressSyncStateStore.isCurrent(orderingKey, orderingId)
            if (orderingId > 0L && (!durableCurrent || !ProgressWriteCoordinator.isLatest(orderingKey, orderingId))) {
                ProgressDiagnostics.record(
                    event = "STALE_WORK_REJECTED",
                    trackId = trackId,
                    reason = "revision_obsolete_before_dispatch",
                    orderingId = orderingId,
                    activityAtMs = inputData.getLong(PROGRESS_UPDATED_AT_ARG, 0L),
                    source = inputData.getString(WRITE_SOURCE_ARG),
                )
                Result.success()
            } else {
                val bookId = trackRepository.getTrackAsync(trackId)?.parentKey
                if (bookId.isNullOrEmpty() || bookId == NO_AUDIOBOOK_FOUND_ID) {
                    doWorkInternal(orderingKey)
                } else {
                    // Book-level scrobble/unscrobble mutates the same remote progress state as a
                    // track timeline write. Acquire the book guard after the track guard so a
                    // reset cannot overlap an in-flight timeline call for one of its tracks.
                    val library = libraryRepository.getLibraryById(libraryId)
                    ProgressWriteCoordinator.withLock(
                        library?.let {
                            ProgressWriteCoordinator.bookKey(
                                serverId = it.serverId,
                                accountId = it.accountId,
                                libraryId = libraryId,
                                bookId = bookId,
                            )
                        } ?: ProgressWriteCoordinator.bookKey(libraryId, bookId),
                    ) {
                        doWorkInternal(orderingKey)
                    }
                }
            }
        }
    }

    private suspend fun doWorkInternal(initialSyncKey: String): Result {
        // Extract input data - libraryId is provided to avoid DB race condition
        val trackId = inputData.requireString(TRACK_ID_ARG)
        val playbackState = inputData.requireString(TRACK_STATE_ARG)
        val trackProgress = inputData.requireLong(TRACK_POSITION_ARG)
        val bookProgress = inputData.requireLong(BOOK_PROGRESS_ARG)
        val libraryId = inputData.requireString(LIBRARY_ID_ARG)
        val progressUpdatedAt = inputData.getLong(PROGRESS_UPDATED_AT_ARG, 0L)
        val orderingId = inputData.getLong(ORDERING_ID_ARG, 0L)
        val verifyAfterWrite = inputData.getBoolean(VERIFY_AFTER_WRITE_ARG, false)
        val writeSource = inputData.getString(WRITE_SOURCE_ARG) ?: "UNKNOWN"

        // Fetch track and book data (needed for API request payload)
        val track = trackRepository.getTrackAsync(trackId)
        if (track == null) {
            Timber.e("Track not found: $trackId")
            return Result.failure()
        }

        val bookId = track.parentKey
        if (bookId == NO_AUDIOBOOK_FOUND_ID) {
            Timber.e("No audiobook found for track: $trackId")
            return Result.failure()
        }

        val book = bookRepository.getAudiobookAsync(bookId)
        if (book == null) {
            Timber.e("Book not found: $bookId")
            return Result.failure()
        }

        val tracks = trackRepository.getTracksForAudiobookAsync(bookId)
        val currentTrack = tracks.firstOrNull { it.id == track.id } ?: track
        val currentBookPosition =
            tracks.takeIf { it.isNotEmpty() }?.let {
                it.getTrackStartTime(currentTrack) + currentTrack.progress
            } ?: book.progress
        val currentSnapshot =
            ProgressReportSnapshot(
                trackPositionMs = currentTrack.progress,
                bookPositionMs = currentBookPosition,
                savedAtMs = maxOf(currentTrack.lastViewedAt, book.lastViewedAt),
            )
        val queuedSnapshot =
            ProgressReportSnapshot(
                trackPositionMs = trackProgress,
                bookPositionMs = bookProgress,
                savedAtMs = progressUpdatedAt,
            )
        val selectedSnapshot = ProgressReportPolicy.selectLatest(queuedSnapshot, currentSnapshot)
        if (selectedSnapshot.superseded) {
            ProgressDiagnostics.record(
                event = "PROGRESS_WRITE_SUPERSEDED",
                trackId = track.id,
                positionMs = selectedSnapshot.snapshot.trackPositionMs,
                reason = "local_snapshot_newer_than_queue",
                orderingId = orderingId.takeIf { it > 0L },
                activityAtMs = selectedSnapshot.snapshot.savedAtMs,
                source = writeSource,
            )
            Timber.i(
                "[ProgressSync] STALE_UPDATE_REJECTED identity=${track.id.substringAfterLast(':')} " +
                    "queuedPositionMs=${queuedSnapshot.trackPositionMs} " +
                    "currentPositionMs=${selectedSnapshot.snapshot.trackPositionMs} " +
                    "queuedSavedAtMs=${queuedSnapshot.savedAtMs} " +
                    "currentSavedAtMs=${currentSnapshot.savedAtMs}",
            )
        }
        val reportTrack = track.copy(progress = selectedSnapshot.snapshot.trackPositionMs)
        val reportBook = book.copy(progress = selectedSnapshot.snapshot.bookPositionMs)
        val reportTracks = tracks.map { candidate ->
            if (candidate.id == reportTrack.id) reportTrack else candidate
        }
        val reportBookDuration = tracks.getDuration().takeIf { it > 0L } ?: book.duration
        val validation =
            ProgressWritePolicy.validate(
                expectedTrackId = track.id,
                trackId = reportTrack.id,
                bookId = book.id,
                trackPositionMs = reportTrack.progress,
                trackDurationMs = reportTrack.duration,
                bookPositionMs = reportBook.progress,
                bookDurationMs = reportBookDuration,
                provenance = ProgressPositionProvenance.RESTORED_SNAPSHOT,
            )
        if (!validation.accepted) {
            ProgressDiagnostics.record(
                event = "POSITION_WRITE_REJECTED",
                trackId = track.id,
                bookId = book.id,
                positionMs = reportTrack.progress,
                reason = "QUEUED_SNAPSHOT_${validation.reason}",
                provenance = ProgressPositionProvenance.RESTORED_SNAPSHOT.name,
            )
            return Result.failure()
        }

        // Use libraryId from input data (not book.libraryId) to avoid race condition
        // when switching between libraries
        val library = libraryRepository.getLibraryById(libraryId)
            ?: run {
                Timber.i(
                    "[ProgressSync] REMOTE_REPORT_DEFERRED identity=${track.id.substringAfterLast(':')} " +
                        "reason=LIBRARY_UNAVAILABLE",
                )
                return Result.retry()
            }
        val durableState =
            progressSyncStateStore.get(initialSyncKey)
                ?: progressSyncStateStore.ensureLegacyIntent(
                    serverId = library.serverId,
                    accountId = library.accountId,
                    libraryId = libraryId,
                    bookId = book.id,
                    trackId = track.id,
                    localPositionMs = selectedSnapshot.snapshot.trackPositionMs,
                    localBookPositionMs = selectedSnapshot.snapshot.bookPositionMs,
                    localActivityAtMs = selectedSnapshot.snapshot.savedAtMs,
                    playbackState = playbackState,
                    writeSource = writeSource,
                    verifyAfterWrite = verifyAfterWrite,
                    requestedRevision = orderingId,
                )
        val durableSyncKey = durableState.syncKey
        val durableRevision = durableState.intentRevision
        if (!progressSyncStateStore.isCurrent(durableSyncKey, durableRevision)) {
            ProgressDiagnostics.record(
                event = "STALE_WORK_REJECTED",
                trackId = track.id,
                bookId = book.id,
                positionMs = selectedSnapshot.snapshot.trackPositionMs,
                reason = "revision_changed_before_dispatch",
                orderingId = durableRevision,
                activityAtMs = selectedSnapshot.snapshot.savedAtMs,
                source = writeSource,
            )
            return Result.success()
        }
        progressSyncStateStore.updateIntentSnapshot(
            syncKey = durableSyncKey,
            revision = durableRevision,
            localPositionMs = selectedSnapshot.snapshot.trackPositionMs,
            localBookPositionMs = selectedSnapshot.snapshot.bookPositionMs,
            localActivityAtMs = selectedSnapshot.snapshot.savedAtMs,
        )
        val requestContext = when (
            val result = requestContextProvider.getContext(
                serverId = library.serverId,
                libraryId = libraryId,
                reason = PlexConnectionRequestReason.PROGRESS_SYNC,
            )
        ) {
            is PlexRequestContextResult.Success -> result.context
            is PlexRequestContextResult.Failure -> {
                Timber.e("Progress request context unavailable: ${result.reason}")
                Timber.i(
                    "[ProgressSync] REMOTE_REPORT_DEFERRED identity=${track.id.substringAfterLast(':')} " +
                        "reason=${result.reason}",
                )
                return Result.retry()
            }
        }

        Timber.i(
            "[ProgressSync] REMOTE_PROGRESS_ATTEMPT identity=${track.id.substringAfterLast(':')} " +
                "trackPositionMs=${selectedSnapshot.snapshot.trackPositionMs} " +
                "bookPositionMs=${selectedSnapshot.snapshot.bookPositionMs} " +
                "savedAtMs=${selectedSnapshot.snapshot.savedAtMs}",
        )
        Timber.d(
            "Reporting progress for book: ${book.title} in library: $libraryId " +
                "(input libraryId, not DB libraryId=${book.libraryId}) " +
                "to server=${requestContext.serverId}, state: $playbackState",
        )

        // Report progress using library-specific connection
        return try {
            val awaitingVerificationOnly =
                durableState.requestState == ProgressSyncRequestState.ACKNOWLEDGED &&
                    durableState.verifyAfterWrite &&
                    durableState.lastVerifiedIntentRevision != durableRevision
            if (!awaitingVerificationOnly) {
                progressSyncStateStore.markDispatched(durableSyncKey, durableRevision)
                ProgressDiagnostics.record(
                    event = "PROGRESS_WRITE_DISPATCHED",
                    trackId = track.id,
                    bookId = book.id,
                    positionMs = selectedSnapshot.snapshot.trackPositionMs,
                    reason = playbackState,
                    orderingId = durableRevision,
                    activityAtMs = selectedSnapshot.snapshot.savedAtMs,
                    retryCount = runAttemptCount,
                    source = writeSource,
                )
                progressReporter.reportProgress(
                    track = reportTrack,
                    book = reportBook,
                    tracks = reportTracks,
                    trackProgress = selectedSnapshot.snapshot.trackPositionMs,
                    bookProgress = selectedSnapshot.snapshot.bookPositionMs,
                    playbackState = playbackState,
                    requestContext = requestContext,
                    orderingId = durableRevision,
                    activityAtMs = selectedSnapshot.snapshot.savedAtMs,
                    retryCount = runAttemptCount,
                    writeSource = writeSource,
                )
                progressSyncStateStore.markAcknowledged(
                    durableSyncKey,
                    durableRevision,
                    verifyAfterWrite,
                )
            }

            if (verifyAfterWrite) {
                ProgressDiagnostics.record(
                    event = "PROGRESS_VERIFICATION_STARTED",
                    trackId = track.id,
                    bookId = book.id,
                    positionMs = selectedSnapshot.snapshot.trackPositionMs,
                    reason = "high_value_boundary",
                    orderingId = durableRevision,
                    activityAtMs = selectedSnapshot.snapshot.savedAtMs,
                    retryCount = runAttemptCount,
                    source = writeSource,
                )
                val verification =
                    progressReporter.verifyProgress(
                        track = reportTrack,
                        expectedTrackProgressMs = selectedSnapshot.snapshot.trackPositionMs,
                        requestContext = requestContext,
                    )
                when (verification.status) {
                    ProgressVerificationStatus.MATCHED ->
                        ProgressDiagnostics.record(
                            event = "PROGRESS_VERIFICATION_MATCHED",
                            trackId = track.id,
                            bookId = book.id,
                            positionMs = verification.expectedPositionMs,
                            observedPositionMs = verification.observedPositionMs,
                            reason = "remote_offset_match",
                            provenance = verification.observedProvenance.name,
                            orderingId = durableRevision,
                            activityAtMs = selectedSnapshot.snapshot.savedAtMs,
                            retryCount = verification.attempts,
                            source = writeSource,
                        )
                    ProgressVerificationStatus.MISMATCH -> {
                        ProgressDiagnostics.record(
                            event = "PROGRESS_VERIFICATION_MISMATCH",
                            trackId = track.id,
                            bookId = book.id,
                            positionMs = verification.expectedPositionMs,
                            observedPositionMs = verification.observedPositionMs,
                            reason = "remote_offset_mismatch",
                            provenance = verification.observedProvenance.name,
                            orderingId = durableRevision,
                            activityAtMs = selectedSnapshot.snapshot.savedAtMs,
                            retryCount = verification.attempts,
                            source = writeSource,
                        )
                        ProgressDiagnostics.record(
                            event = "PROGRESS_RECONCILIATION_REQUIRED",
                            trackId = track.id,
                            bookId = book.id,
                            positionMs = verification.expectedPositionMs,
                            observedPositionMs = verification.observedPositionMs,
                            reason = "verification_exhausted_without_overwrite",
                            provenance = verification.observedProvenance.name,
                            orderingId = durableRevision,
                            activityAtMs = selectedSnapshot.snapshot.savedAtMs,
                            retryCount = verification.attempts,
                            source = writeSource,
                        )
                    }
                    ProgressVerificationStatus.UNAVAILABLE ->
                        ProgressDiagnostics.record(
                            event = "PROGRESS_VERIFICATION_UNAVAILABLE",
                            trackId = track.id,
                            bookId = book.id,
                            positionMs = verification.expectedPositionMs,
                            observedPositionMs = verification.observedPositionMs,
                            reason = "remote_offset_not_available",
                            provenance = verification.observedProvenance.name,
                            orderingId = durableRevision,
                            activityAtMs = selectedSnapshot.snapshot.savedAtMs,
                            retryCount = verification.attempts,
                            source = writeSource,
                        )
                }
                progressSyncStateStore.recordVerification(
                    syncKey = durableSyncKey,
                    revision = durableRevision,
                    expectedPositionMs = verification.expectedPositionMs,
                    observedPositionMs = verification.observedPositionMs,
                    observedProvenance = verification.observedProvenance,
                    status = verification.status,
                )
            }

            Timber.i(
                "[ProgressSync] REMOTE_PROGRESS_SUCCEEDED identity=${track.id.substringAfterLast(':')} " +
                    "positionMs=${selectedSnapshot.snapshot.trackPositionMs}",
            )
            Result.success() // Only returns after API call completes
        } catch (e: Exception) {
            progressSyncStateStore.markFailed(durableSyncKey, durableRevision)
            ProgressDiagnostics.record(
                event = "PROGRESS_WRITE_FAILED",
                trackId = track.id,
                bookId = book.id,
                positionMs = selectedSnapshot.snapshot.trackPositionMs,
                reason = e.javaClass.simpleName,
                orderingId = durableRevision,
                activityAtMs = selectedSnapshot.snapshot.savedAtMs,
                retryCount = runAttemptCount,
                source = writeSource,
            )
            Timber.e(
                e,
                "[ProgressSync] REMOTE_PROGRESS_FAILED identity=${track.id.substringAfterLast(':')} " +
                    "positionMs=${selectedSnapshot.snapshot.trackPositionMs}",
            )
            Timber.i(
                "[ProgressSync] REMOTE_PROGRESS_RETRY_SCHEDULED " +
                    "identity=${track.id.substringAfterLast(':')}",
            )
            Result.retry() // WorkManager will retry with backoff
        }
    }

    companion object {
        const val TRACK_ID_ARG = "Track ID"
        const val TRACK_STATE_ARG = "State"
        const val TRACK_POSITION_ARG = "Track position"
        const val BOOK_PROGRESS_ARG = "Book progress"
        const val LIBRARY_ID_ARG = "Library ID"
        const val PROGRESS_UPDATED_AT_ARG = "Progress updated at"
        const val ORDERING_ID_ARG = "Progress ordering id"
        const val SYNC_KEY_ARG = "Progress sync key"
        const val VERIFY_AFTER_WRITE_ARG = "Verify after write"
        const val WRITE_SOURCE_ARG = "Progress write source"

        /**
         * Creates input data for the worker.
         *
         * @param trackId The track ID (e.g., "plex:12345")
         * @param playbackState Plex state: "playing", "paused", or "stopped"
         * @param trackProgress Current position in track (ms)
         * @param bookProgress Current position in book (ms)
         * @param libraryId The library ID (e.g., "plex:library:1")
         * @return Data for WorkManager
         */
        fun makeWorkerData(
            trackId: String,
            playbackState: String,
            trackProgress: Long,
            bookProgress: Long,
            libraryId: String,
            progressUpdatedAt: Long = 0L,
            orderingId: Long = 0L,
            syncKey: String = "",
            verifyAfterWrite: Boolean = false,
            writeSource: String = "UNKNOWN",
        ): Data {
            require(trackId != TRACK_NOT_FOUND) { "Invalid track ID: $trackId" }
            require(libraryId.isNotEmpty()) { "libraryId cannot be empty" }
            return workDataOf(
                TRACK_ID_ARG to trackId,
                TRACK_POSITION_ARG to trackProgress,
                TRACK_STATE_ARG to playbackState,
                BOOK_PROGRESS_ARG to bookProgress,
                LIBRARY_ID_ARG to libraryId,
                PROGRESS_UPDATED_AT_ARG to progressUpdatedAt,
                ORDERING_ID_ARG to orderingId,
                SYNC_KEY_ARG to syncKey,
                VERIFY_AFTER_WRITE_ARG to verifyAfterWrite,
                WRITE_SOURCE_ARG to writeSource,
            )
        }
    }

    private fun Data.requireInt(key: String): Int {
        val value = getInt(key, Int.MIN_VALUE)
        require(value != Int.MIN_VALUE) { "Missing required Int key: $key" }
        return value
    }

    private fun Data.requireLong(key: String): Long {
        val value = getLong(key, Long.MIN_VALUE)
        require(value != Long.MIN_VALUE) { "Missing required Long key: $key" }
        return value
    }

    private fun Data.requireString(key: String): String {
        val value = getString(key)
        require(!value.isNullOrEmpty()) { "Missing required String key: $key" }
        return value
    }
}
