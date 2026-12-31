package local.oss.chronicle.data.sources.plex

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import local.oss.chronicle.data.local.ProgressConflictLedgerDao
import local.oss.chronicle.data.local.ProgressConflictLedgerEntity
import local.oss.chronicle.data.local.ProgressSyncStateDao
import local.oss.chronicle.data.local.ProgressSyncStateEntity
import local.oss.chronicle.data.sources.plex.model.PlexOffsetProvenance
import local.oss.chronicle.features.player.ProgressDiagnostics
import local.oss.chronicle.features.feedback.FeedbackDiagnosticsRegistry
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

object ProgressSyncIdentity {
    fun key(
        serverId: String,
        accountId: String,
        libraryId: String,
        trackId: String,
    ): String = "plex|$serverId|$accountId|$libraryId|$trackId"
}

object ProgressSyncRequestState {
    const val PENDING = "PENDING"
    const val DISPATCHED = "DISPATCHED"
    const val ACKNOWLEDGED = "ACKNOWLEDGED"
    const val VERIFIED = "VERIFIED"
    const val FAILED = "FAILED"
    const val VERIFICATION_UNAVAILABLE = "VERIFICATION_UNAVAILABLE"
    const val MISMATCH = "MISMATCH"
}

object ProgressReconciliationStatus {
    const val NO_BASELINE = "NO_BASELINE"
    const val PENDING = "PENDING"
    const val SYNCED = "SYNCED"
    const val REMOTE_UNAVAILABLE = "REMOTE_UNAVAILABLE"
    const val CONFLICT_PENDING = "CONFLICT_PENDING"
    const val RESOLUTION_PENDING = "RESOLUTION_PENDING"
}

@Singleton
class ProgressSyncStateStore
    @Inject
    constructor(
        private val stateDao: ProgressSyncStateDao,
        private val conflictLedgerDao: ProgressConflictLedgerDao,
    ) {
        private val locks = ConcurrentHashMap<String, Mutex>()

        private suspend fun <T> withKeyLock(
            syncKey: String,
            block: suspend () -> T,
        ): T = locks.getOrPut(syncKey) { Mutex() }.withLock { block() }

        suspend fun get(syncKey: String): ProgressSyncStateEntity? = stateDao.get(syncKey)

        suspend fun getByLibraryAndTrack(
            libraryId: String,
            trackId: String,
        ): ProgressSyncStateEntity? = stateDao.getByLibraryAndTrack(libraryId, trackId)

        suspend fun persistIntent(
            serverId: String,
            accountId: String,
            libraryId: String,
            bookId: String,
            trackId: String,
            localPositionMs: Long,
            localBookPositionMs: Long,
            localActivityAtMs: Long,
            playbackState: String,
            writeSource: String,
            verifyAfterWrite: Boolean,
        ): ProgressSyncStateEntity {
            val syncKey = ProgressSyncIdentity.key(serverId, accountId, libraryId, trackId)
            return withKeyLock(syncKey) {
                val previous = stateDao.get(syncKey)
                val now = System.currentTimeMillis()
                val revision = maxOf(previous?.intentRevision ?: 0L, now) + 1L
                val next =
                    (previous ?: ProgressSyncStateEntity(
                        syncKey = syncKey,
                        serverId = serverId,
                        accountId = accountId,
                        libraryId = libraryId,
                        bookId = bookId,
                        trackId = trackId,
                        localPositionMs = localPositionMs,
                        localBookPositionMs = localBookPositionMs,
                        localActivityAtMs = localActivityAtMs,
                        intentRevision = revision,
                        pendingIntentRevision = null,
                        pendingPositionMs = null,
                        pendingBookPositionMs = null,
                        pendingPlaybackState = null,
                        pendingWriteSource = null,
                        verifyAfterWrite = verifyAfterWrite,
                        requestState = ProgressSyncRequestState.PENDING,
                        dispatchedAtMs = null,
                        acknowledgedAtMs = null,
                        remotePositionMs = null,
                        remoteOffsetProvenance = PlexOffsetProvenance.UNAVAILABLE.name,
                        remoteActivityAtMs = null,
                        remoteObservedAtMs = null,
                        lastVerifiedPositionMs = null,
                        lastVerifiedAtMs = null,
                        lastVerifiedIntentRevision = null,
                        lastAttemptAtMs = null,
                        lastSuccessfulVerificationAtMs = null,
                        reconciliationStatus = ProgressReconciliationStatus.NO_BASELINE,
                        failureCount = 0,
                        recoveryCount = 0,
                        updatedAtMs = now,
                    )).copy(
                        serverId = serverId,
                        accountId = accountId,
                        libraryId = libraryId,
                        bookId = bookId,
                        trackId = trackId,
                        localPositionMs = localPositionMs,
                        localBookPositionMs = localBookPositionMs,
                        localActivityAtMs = localActivityAtMs,
                        intentRevision = revision,
                        pendingIntentRevision = revision,
                        pendingPositionMs = localPositionMs,
                        pendingBookPositionMs = localBookPositionMs,
                        pendingPlaybackState = playbackState,
                        pendingWriteSource = writeSource,
                        verifyAfterWrite = verifyAfterWrite,
                        requestState = ProgressSyncRequestState.PENDING,
                        dispatchedAtMs = null,
                        acknowledgedAtMs = null,
                        lastAttemptAtMs = null,
                        failureCount = 0,
                        recoveryCount = 0,
                        reconciliationStatus = ProgressReconciliationStatus.PENDING,
                        updatedAtMs = now,
                    )
                stateDao.upsert(next)
                previous?.let {
                    ProgressDiagnostics.record(
                        event = "LOCAL_INTENT_SUPERSEDED",
                        trackId = trackId,
                        bookId = bookId,
                        positionMs = localPositionMs,
                        reason = "newer_durable_revision",
                        orderingId = revision,
                        activityAtMs = localActivityAtMs,
                        source = writeSource,
                    )
                }
                ProgressDiagnostics.record(
                    event = "LOCAL_INTENT_PERSISTED",
                    trackId = trackId,
                    bookId = bookId,
                    positionMs = localPositionMs,
                    reason = "durable_sync_state",
                    orderingId = revision,
                    activityAtMs = localActivityAtMs,
                    source = writeSource,
                )
                next
            }
        }

        suspend fun ensureLegacyIntent(
            serverId: String,
            accountId: String,
            libraryId: String,
            bookId: String,
            trackId: String,
            localPositionMs: Long,
            localBookPositionMs: Long,
            localActivityAtMs: Long,
            playbackState: String,
            writeSource: String,
            verifyAfterWrite: Boolean,
            requestedRevision: Long,
        ): ProgressSyncStateEntity {
            val syncKey = ProgressSyncIdentity.key(serverId, accountId, libraryId, trackId)
            return withKeyLock(syncKey) {
                stateDao.get(syncKey) ?: run {
                    val now = System.currentTimeMillis()
                    val revision = maxOf(requestedRevision, now)
                    ProgressSyncStateEntity(
                        syncKey = syncKey,
                        serverId = serverId,
                        accountId = accountId,
                        libraryId = libraryId,
                        bookId = bookId,
                        trackId = trackId,
                        localPositionMs = localPositionMs,
                        localBookPositionMs = localBookPositionMs,
                        localActivityAtMs = localActivityAtMs,
                        intentRevision = revision,
                        pendingIntentRevision = revision,
                        pendingPositionMs = localPositionMs,
                        pendingBookPositionMs = localBookPositionMs,
                        pendingPlaybackState = playbackState,
                        pendingWriteSource = writeSource,
                        verifyAfterWrite = verifyAfterWrite,
                        requestState = ProgressSyncRequestState.PENDING,
                        dispatchedAtMs = null,
                        acknowledgedAtMs = null,
                        remotePositionMs = null,
                        remoteOffsetProvenance = PlexOffsetProvenance.UNAVAILABLE.name,
                        remoteActivityAtMs = null,
                        remoteObservedAtMs = null,
                        lastVerifiedPositionMs = null,
                        lastVerifiedAtMs = null,
                        lastVerifiedIntentRevision = null,
                        lastAttemptAtMs = null,
                        lastSuccessfulVerificationAtMs = null,
                        reconciliationStatus = ProgressReconciliationStatus.NO_BASELINE,
                        failureCount = 0,
                        recoveryCount = 0,
                        updatedAtMs = now,
                    ).also { stateDao.upsert(it) }
                }
            }
        }

        suspend fun isCurrent(
            syncKey: String,
            revision: Long,
        ): Boolean = stateDao.get(syncKey)?.intentRevision?.let { it == revision } ?: true

        suspend fun markDispatched(
            syncKey: String,
            revision: Long,
            now: Long = System.currentTimeMillis(),
        ) = updateCurrent(syncKey, revision) {
            it.copy(
                requestState = ProgressSyncRequestState.DISPATCHED,
                dispatchedAtMs = now,
                lastAttemptAtMs = now,
                updatedAtMs = now,
            )
        }

        suspend fun updateIntentSnapshot(
            syncKey: String,
            revision: Long,
            localPositionMs: Long,
            localBookPositionMs: Long,
            localActivityAtMs: Long,
            now: Long = System.currentTimeMillis(),
        ) = updateCurrent(syncKey, revision) {
            it.copy(
                localPositionMs = localPositionMs,
                localBookPositionMs = localBookPositionMs,
                localActivityAtMs = localActivityAtMs,
                pendingPositionMs = localPositionMs,
                pendingBookPositionMs = localBookPositionMs,
                updatedAtMs = now,
            )
        }

        suspend fun markAcknowledged(
            syncKey: String,
            revision: Long,
            verifyAfterWrite: Boolean,
            now: Long = System.currentTimeMillis(),
        ) = updateCurrent(syncKey, revision) {
            it.copy(
                requestState = ProgressSyncRequestState.ACKNOWLEDGED,
                acknowledgedAtMs = now,
                // Keep the last dispatched local intent as provenance even for periodic writes.
                // It is not a recovery candidate unless verification was requested, but it lets
                // reconciliation recognize Plex echoing our own acknowledged position.
                pendingIntentRevision = it.pendingIntentRevision,
                pendingPositionMs = it.pendingPositionMs,
                pendingBookPositionMs = it.pendingBookPositionMs,
                reconciliationStatus = if (verifyAfterWrite) ProgressReconciliationStatus.PENDING else it.reconciliationStatus,
                updatedAtMs = now,
            )
        }

        suspend fun markFailed(
            syncKey: String,
            revision: Long,
            now: Long = System.currentTimeMillis(),
        ) = updateCurrent(syncKey, revision) {
            it.copy(
                requestState = ProgressSyncRequestState.FAILED,
                lastAttemptAtMs = now,
                failureCount = it.failureCount + 1,
                reconciliationStatus = ProgressReconciliationStatus.PENDING,
                updatedAtMs = now,
            )
        }

        suspend fun recordVerification(
            syncKey: String,
            revision: Long,
            expectedPositionMs: Long,
            observedPositionMs: Long?,
            observedProvenance: PlexOffsetProvenance,
            status: ProgressVerificationStatus,
            now: Long = System.currentTimeMillis(),
        ): Unit = withKeyLock(syncKey) {
            val current = stateDao.get(syncKey) ?: return@withKeyLock
            if (current.intentRevision != revision) return@withKeyLock
            val matched = status == ProgressVerificationStatus.MATCHED
            val mismatch = status == ProgressVerificationStatus.MISMATCH
            val next = current.copy(
                requestState = when {
                    matched -> ProgressSyncRequestState.VERIFIED
                    mismatch -> ProgressSyncRequestState.MISMATCH
                    else -> ProgressSyncRequestState.VERIFICATION_UNAVAILABLE
                },
                pendingIntentRevision = if (matched || mismatch) null else current.pendingIntentRevision,
                pendingPositionMs = if (matched || mismatch) null else current.pendingPositionMs,
                pendingBookPositionMs = if (matched || mismatch) null else current.pendingBookPositionMs,
                remotePositionMs = observedPositionMs,
                remoteOffsetProvenance = observedProvenance.name,
                remoteObservedAtMs = now,
                lastVerifiedPositionMs = if (matched) expectedPositionMs else current.lastVerifiedPositionMs,
                lastVerifiedAtMs = if (matched) now else current.lastVerifiedAtMs,
                lastVerifiedIntentRevision = if (matched) revision else current.lastVerifiedIntentRevision,
                lastSuccessfulVerificationAtMs = if (matched) now else current.lastSuccessfulVerificationAtMs,
                reconciliationStatus = when {
                    matched -> ProgressReconciliationStatus.SYNCED
                    mismatch -> ProgressReconciliationStatus.CONFLICT_PENDING
                    else -> ProgressReconciliationStatus.REMOTE_UNAVAILABLE
                },
                updatedAtMs = now,
            )
            stateDao.upsert(next)
            ProgressDiagnostics.record(
                event = when {
                    matched && current.lastVerifiedPositionMs == null -> "BASELINE_CREATED"
                    matched -> "BASELINE_UPDATED"
                    status == ProgressVerificationStatus.UNAVAILABLE -> "BASELINE_UNAVAILABLE"
                    else -> "RECONCILIATION_DEFERRED"
                },
                trackId = current.trackId,
                bookId = current.bookId,
                positionMs = expectedPositionMs,
                observedPositionMs = observedPositionMs,
                reason = status.name,
                provenance = observedProvenance.name,
                orderingId = revision,
            )
            if (matched) {
                ProgressDiagnostics.record(
                    event = "BASELINE_VERIFIED",
                    trackId = current.trackId,
                    bookId = current.bookId,
                    positionMs = expectedPositionMs,
                    observedPositionMs = observedPositionMs,
                    reason = "read_after_write",
                    provenance = observedProvenance.name,
                    orderingId = revision,
                )
            }
        }

        suspend fun observeRemote(
            libraryId: String,
            trackId: String,
            positionMs: Long?,
            provenance: PlexOffsetProvenance,
            remoteActivityAtMs: Long?,
            observedAtMs: Long = System.currentTimeMillis(),
        ) {
            val current = stateDao.getByLibraryAndTrack(libraryId, trackId)
            if (current == null) {
                ProgressDiagnostics.record(
                    event = "BASELINE_UNAVAILABLE",
                    trackId = trackId,
                    reason = "remote_observation_without_sync_state",
                )
                return
            }
            withKeyLock(current.syncKey) {
                val latest = stateDao.get(current.syncKey) ?: return@withKeyLock
                stateDao.upsert(
                    latest.copy(
                        remotePositionMs = positionMs,
                        remoteOffsetProvenance = provenance.name,
                        remoteActivityAtMs = remoteActivityAtMs,
                        remoteObservedAtMs = observedAtMs,
                        updatedAtMs = observedAtMs,
                    ),
                )
            }
            ProgressDiagnostics.record(
                event = "REMOTE_PROGRESS_OBSERVED",
                trackId = trackId,
                positionMs = positionMs,
                observedPositionMs = positionMs,
                provenance = provenance.name,
                activityAtMs = remoteActivityAtMs,
            )
        }

        suspend fun getRecoveryCandidates(): List<ProgressSyncStateEntity> =
            stateDao.getRecoveryCandidates().filter { it.recoveryCount < 3 }

        suspend fun markRecoveryQueued(
            state: ProgressSyncStateEntity,
            now: Long = System.currentTimeMillis(),
        ) = updateCurrent(state.syncKey, state.intentRevision) {
            it.copy(recoveryCount = it.recoveryCount + 1, updatedAtMs = now)
        }

        suspend fun isConflictSuppressed(
            identity: String,
            remotePositionMs: Long,
            remoteUpdatedAtMs: Long?,
        ): Boolean {
            val entry = conflictLedgerDao.get(identity) ?: return false
            return entry.remotePositionMs == remotePositionMs && entry.remoteUpdatedAtMs == remoteUpdatedAtMs
        }

        suspend fun recordConflictResolution(
            identity: String,
            remotePositionMs: Long,
            remoteUpdatedAtMs: Long?,
            fingerprint: String,
            choice: String,
            now: Long = System.currentTimeMillis(),
        ) {
            conflictLedgerDao.upsert(
                ProgressConflictLedgerEntity(
                    identity = identity,
                    remotePositionMs = remotePositionMs,
                    remoteUpdatedAtMs = remoteUpdatedAtMs,
                    fingerprint = fingerprint,
                    choice = choice,
                    resolvedAtMs = now,
                ),
            )
        }

        private suspend fun updateCurrent(
            syncKey: String,
            revision: Long,
            transform: (ProgressSyncStateEntity) -> ProgressSyncStateEntity,
        ) = withKeyLock(syncKey) {
            val current = stateDao.get(syncKey)
            if (current?.intentRevision == revision) {
                val next = transform(current)
                stateDao.upsert(next)
                FeedbackDiagnosticsRegistry.record(
                    "PLEX_SYNC",
                    next.requestState,
                    mapOf("reconciliation" to next.reconciliationStatus),
                )
            }
        }
    }
