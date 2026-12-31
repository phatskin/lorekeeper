package local.oss.chronicle.data.sources.plex

import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkRequest
import local.oss.chronicle.data.local.LibraryRepository
import local.oss.chronicle.data.local.ProgressSyncStateEntity
import local.oss.chronicle.features.player.ProgressDiagnostics
import javax.inject.Inject
import javax.inject.Singleton
import timber.log.Timber
import java.util.concurrent.TimeUnit

/** Schedules the durable, network-constrained Plex progress worker from any playback surface. */
@Singleton
class ProgressSyncScheduler
    @Inject
    constructor(
        private val workManager: WorkManager,
        private val libraryRepository: LibraryRepository,
        private val stateStore: ProgressSyncStateStore,
    ) {
        suspend fun enqueue(
            trackId: String,
            playbackState: String,
            trackProgressMs: Long,
            bookProgressMs: Long,
            libraryId: String,
            savedAtMs: Long,
            bookId: String = "",
            writeSource: String = "UNKNOWN",
            verifyAfterWrite: Boolean = playbackState != "playing",
        ): Boolean {
            if (trackId.isBlank() || libraryId.isBlank()) return false
            if (trackProgressMs < 0L || bookProgressMs < 0L) {
                ProgressDiagnostics.record(
                    event = "POSITION_WRITE_REJECTED",
                    trackId = trackId,
                    positionMs = trackProgressMs,
                    reason = "NEGATIVE_QUEUED_PROGRESS",
                )
                return false
            }
            val library = libraryRepository.getLibraryById(libraryId) ?: return false
            val state =
                stateStore.persistIntent(
                    serverId = library.serverId,
                    accountId = library.accountId,
                    libraryId = libraryId,
                    bookId = bookId,
                    trackId = trackId,
                    localPositionMs = trackProgressMs,
                    localBookPositionMs = bookProgressMs,
                    localActivityAtMs = savedAtMs,
                    playbackState = playbackState,
                    writeSource = writeSource,
                    verifyAfterWrite = verifyAfterWrite,
                )
            val orderingKey = state.syncKey
            val orderingId = state.intentRevision
            val supersededOrderingId = ProgressWriteCoordinator.markQueued(orderingKey, orderingId)
            return try {
                val request =
                    OneTimeWorkRequestBuilder<PlexSyncScrobbleWorker>()
                        .setInputData(
                            PlexSyncScrobbleWorker.makeWorkerData(
                                trackId = trackId,
                                playbackState = playbackState,
                                trackProgress = trackProgressMs,
                                bookProgress = bookProgressMs,
                                libraryId = libraryId,
                                progressUpdatedAt = savedAtMs,
                                orderingId = orderingId,
                                syncKey = state.syncKey,
                                verifyAfterWrite = verifyAfterWrite,
                                writeSource = writeSource,
                            ),
                        )
                        .setConstraints(
                            Constraints.Builder()
                                .setRequiredNetworkType(NetworkType.CONNECTED)
                                .build(),
                        )
                        .setBackoffCriteria(
                            BackoffPolicy.EXPONENTIAL,
                            WorkRequest.MIN_BACKOFF_MILLIS,
                            TimeUnit.MILLISECONDS,
                        )
                        .build()

                workManager
                    .beginUniqueWork(orderingKey, ExistingWorkPolicy.REPLACE, request)
                    .enqueue()
                if (supersededOrderingId != null && supersededOrderingId != orderingId) {
                    ProgressDiagnostics.record(
                        event = "PROGRESS_WRITE_SUPERSEDED",
                        trackId = trackId,
                        bookId = bookId,
                        positionMs = trackProgressMs,
                        reason = "newer_durable_intent_queued",
                        orderingId = orderingId,
                        activityAtMs = savedAtMs,
                        source = writeSource,
                    )
                }
                ProgressDiagnostics.record(
                    event = "PROGRESS_WRITE_QUEUED",
                    trackId = trackId,
                    positionMs = trackProgressMs,
                    reason = "work_manager",
                    orderingId = orderingId,
                    activityAtMs = savedAtMs,
                    source = writeSource,
                )
                Timber.i(
                    "[ProgressSync] REMOTE_PROGRESS_QUEUED " +
                    "track=${trackId.substringAfterLast(':')} " +
                        "trackPositionMs=$trackProgressMs " +
                        "bookPositionMs=$bookProgressMs " +
                        "savedAtMs=$savedAtMs",
                )
                true
            } catch (t: Throwable) {
                Timber.e(
                    t,
                    "[ProgressSync] REMOTE_PROGRESS_QUEUE_FAILED " +
                        "track=${trackId.substringAfterLast(':')}",
                )
                false
            }
        }

        /** Re-enqueues durable intents left between persistence and WorkManager dispatch. */
        suspend fun recoverPending() {
            val candidates = stateStore.getRecoveryCandidates()
            if (candidates.isEmpty()) return
            ProgressDiagnostics.record(
                event = "RECOVERY_STARTED",
                reason = "durable_progress_intents",
            )
            var recovered = 0
            candidates.forEach { state ->
                if (enqueueExisting(state)) recovered++
            }
            ProgressDiagnostics.record(
                event = "RECOVERY_COMPLETED",
                reason = "requeued=$recovered candidates=${candidates.size}",
            )
        }

        private suspend fun enqueueExisting(state: ProgressSyncStateEntity): Boolean {
            val position = state.pendingPositionMs ?: state.localPositionMs
            val bookPosition = state.pendingBookPositionMs ?: state.localBookPositionMs
            return try {
                ProgressWriteCoordinator.markQueued(state.syncKey, state.intentRevision)
                val request =
                    OneTimeWorkRequestBuilder<PlexSyncScrobbleWorker>()
                        .setInputData(
                            PlexSyncScrobbleWorker.makeWorkerData(
                                trackId = state.trackId,
                                playbackState = state.pendingPlaybackState ?: "paused",
                                trackProgress = position,
                                bookProgress = bookPosition,
                                libraryId = state.libraryId,
                                progressUpdatedAt = state.localActivityAtMs,
                                orderingId = state.intentRevision,
                                syncKey = state.syncKey,
                                verifyAfterWrite = state.verifyAfterWrite,
                                writeSource = state.pendingWriteSource ?: "RECOVERY",
                            ),
                        )
                        .setConstraints(
                            Constraints.Builder()
                                .setRequiredNetworkType(NetworkType.CONNECTED)
                                .build(),
                        )
                        .setBackoffCriteria(
                            BackoffPolicy.EXPONENTIAL,
                            WorkRequest.MIN_BACKOFF_MILLIS,
                            TimeUnit.MILLISECONDS,
                        )
                        .build()
                workManager.beginUniqueWork(state.syncKey, ExistingWorkPolicy.REPLACE, request).enqueue()
                stateStore.markRecoveryQueued(state)
                true
            } catch (t: Throwable) {
                Timber.e(t, "[ProgressSync] recovery enqueue failed for ${state.syncKey}")
                false
            }
        }
    }
