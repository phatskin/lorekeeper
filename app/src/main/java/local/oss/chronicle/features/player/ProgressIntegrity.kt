package local.oss.chronicle.features.player

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import local.oss.chronicle.data.model.Chapter
import local.oss.chronicle.data.model.MediaItemTrack
import local.oss.chronicle.data.sources.plex.ProgressSyncRequestState
import local.oss.chronicle.data.sources.plex.ProgressSyncStateStore
import local.oss.chronicle.data.local.ProgressSyncStateEntity
import local.oss.chronicle.data.sources.plex.model.PlexOffsetProvenance
import local.oss.chronicle.features.feedback.FeedbackDiagnosticsRegistry
import timber.log.Timber
import javax.inject.Singleton
import kotlin.math.abs

enum class ProgressCandidateSource {
    LOCAL_DEVICE,
    PLEX,
}

enum class ProgressTimestampQuality {
    TRUSTED,
    UNAVAILABLE,
}

enum class ProgressBadge {
    MOST_RECENT,
    FURTHEST_PROGRESS,
    RECOMMENDED,
}

enum class ProgressReconciliationResult {
    EQUIVALENT,
    REMOTE_IMPORTED,
    LOCAL_NEWER,
    REMOTE_NEWER,
    AMBIGUOUS_CONFLICT,
    REMOTE_ZERO_REJECTED,
    REMOTE_OFFSET_UNAVAILABLE,
    INVALID_CANDIDATE_REJECTED,
}

enum class DurableProgressDecision {
    NO_BASELINE,
    NO_CHANGE,
    LOCAL_ONLY,
    REMOTE_ONLY,
    CONVERGED,
    OWN_WRITE_OBSERVED,
    INDEPENDENT_CONFLICT,
    LOCAL_SYNC_PENDING,
    LOCAL_SYNC_FAILED,
    REMOTE_UNAVAILABLE,
    REMOTE_MISSING,
    REMOTE_INVALID,
}

data class DurableProgressReconciliation(
    val decision: DurableProgressDecision,
    val requiresUserChoice: Boolean,
    val automaticSource: ProgressCandidateSource?,
    val reason: String,
)

enum class ProgressCandidateValidity {
    VALID,
    UNKNOWN_DURATION,
    INVALID_OUT_OF_RANGE,
    REMOTE_OFFSET_MISSING,
    REMOTE_OFFSET_INVALID,
    REMOTE_OFFSET_UNAVAILABLE,
}

enum class ProgressPositionProvenance {
    ABSOLUTE_TRACK,
    CHAPTER_RELATIVE_CONVERSION,
    EXPLICIT_USER_NAVIGATION,
    TRACK_END,
    RESTORED_SNAPSHOT,
    EXTERNAL_ARGUMENT,
}

enum class ProgressConflictChoice {
    LOCAL,
    REMOTE,
    CANCEL,
}

enum class ProgressWriteReason {
    PLAYBACK_TICK,
    PAUSE,
    STOP,
    TRACK_TRANSITION,
    APP_BACKGROUND,
    REMOTE_SYNC,
    REMOTE_REFRESH,
    DOWNLOAD_REHYDRATION,
    SOURCE_SWITCH,
    USER_CONFLICT_SELECTION,
    USER_NAVIGATION,
    EXPLICIT_RESTART,
    COMPLETION,
}

/** Timestamp/provenance guard used by local persistence and deterministic race tests. */
object ProgressWritePolicy {
    const val POSITION_BOUNDARY_TOLERANCE_MS = 1_000L

    fun accepts(
        currentUpdatedAtMs: Long,
        incomingUpdatedAtMs: Long,
        reason: ProgressWriteReason,
    ): Boolean =
        when (reason) {
            ProgressWriteReason.USER_CONFLICT_SELECTION,
            ProgressWriteReason.EXPLICIT_RESTART,
            ProgressWriteReason.COMPLETION,
            -> true
            else -> incomingUpdatedAtMs >= currentUpdatedAtMs
        }

    data class Validation(
        val accepted: Boolean,
        val reason: String,
    )

    /** Single gate for values that can be written locally or sent to Plex. */
    fun validate(
        expectedTrackId: String,
        trackId: String,
        bookId: String,
        trackPositionMs: Long,
        trackDurationMs: Long,
        bookPositionMs: Long,
        bookDurationMs: Long,
        chapter: Chapter? = null,
        provenance: ProgressPositionProvenance = ProgressPositionProvenance.EXTERNAL_ARGUMENT,
    ): Validation {
        if (expectedTrackId.isBlank() || trackId.isBlank() || expectedTrackId != trackId) {
            return Validation(false, "PHYSICAL_TRACK_ID_MISMATCH")
        }
        if (bookId.isBlank()) return Validation(false, "BOOK_ID_UNAVAILABLE")
        if (trackPositionMs < 0L || bookPositionMs < 0L) {
            return Validation(false, "NEGATIVE_POSITION")
        }
        if (trackDurationMs <= 0L || bookDurationMs <= 0L) {
            return Validation(false, "DURATION_UNAVAILABLE")
        }
        if (trackPositionMs > trackDurationMs + POSITION_BOUNDARY_TOLERANCE_MS) {
            return Validation(false, "TRACK_POSITION_OUT_OF_RANGE")
        }
        if (bookPositionMs > bookDurationMs + POSITION_BOUNDARY_TOLERANCE_MS) {
            return Validation(false, "BOOK_POSITION_OUT_OF_RANGE")
        }
        if (provenance == ProgressPositionProvenance.CHAPTER_RELATIVE_CONVERSION && chapter != null) {
            if (chapter.trackId != trackId || chapter.endTimeOffset <= chapter.startTimeOffset) {
                return Validation(false, "CHAPTER_BOUNDARY_UNAVAILABLE")
            }
            if (trackPositionMs !in chapter.startTimeOffset..chapter.endTimeOffset) {
                return Validation(false, "CHAPTER_POSITION_OUT_OF_RANGE")
            }
        }
        return Validation(true, "VALID")
    }
}

/** Bounded, structured diagnostics for integrity decisions. */
object ProgressDiagnostics {
    private const val MIN_REPEAT_INTERVAL_MS = 30_000L
    private val lastLoggedAt = mutableMapOf<String, Long>()

    @Synchronized
    fun record(
        event: String,
        trackId: String? = null,
        bookId: String? = null,
        positionMs: Long? = null,
        observedPositionMs: Long? = null,
        reason: String? = null,
        provenance: String? = null,
        orderingId: Long? = null,
        activityAtMs: Long? = null,
        retryCount: Int? = null,
        source: String? = null,
    ) {
        val identity = trackId?.substringAfterLast(':')?.take(80) ?: "unknown"
        val key = "$event:$identity:${reason ?: ""}"
        val now = System.currentTimeMillis()
        val last = lastLoggedAt[key]
        if (last != null && now - last < MIN_REPEAT_INTERVAL_MS) return
        lastLoggedAt[key] = now
        Timber.i(
            "[ProgressIntegrity] event=$event track=$identity " +
                "book=${bookId?.substringAfterLast(':')?.take(80) ?: "unknown"} " +
                "positionMs=${positionMs ?: "unknown"} reason=${reason ?: "none"} " +
                "observedPositionMs=${observedPositionMs ?: "unknown"} " +
                "provenance=${provenance ?: "unknown"} orderingId=${orderingId ?: "unknown"} " +
                "activityAtMs=${activityAtMs ?: "unknown"} retryCount=${retryCount ?: "unknown"} " +
                "source=${source ?: "unknown"}",
        )
        FeedbackDiagnosticsRegistry.record(
            "PROGRESS_SYNC",
            event,
            mapOf(
                "reason" to (reason ?: "none"),
                "provenance" to (provenance ?: "unknown"),
                "source" to (source ?: "unknown"),
                "retry_count" to (retryCount?.toString() ?: "unknown"),
            ),
        )
    }
}

/**
 * A source-independent progress candidate. The URI is deliberately absent: it is a locator, not
 * the identity of user progress.
 */
data class ProgressCandidate(
    val logicalId: String,
    val bookId: String,
    val trackId: String,
    val source: ProgressCandidateSource,
    val trackPositionMs: Long,
    val overallPositionMs: Long,
    val durationMs: Long,
    val totalDurationMs: Long? = null,
    val updatedAtMs: Long?,
    val timestampQuality: ProgressTimestampQuality,
    val chapterTitle: String? = null,
    val chapterIndex: Int? = null,
    val chapterRelativePositionMs: Long? = null,
    val explicitReset: Boolean = false,
    val remoteOffsetProvenance: PlexOffsetProvenance = PlexOffsetProvenance.PRESENT,
) {
    val validity: ProgressCandidateValidity
        get() {
            if (source == ProgressCandidateSource.PLEX) {
                when (remoteOffsetProvenance) {
                    PlexOffsetProvenance.MISSING -> return ProgressCandidateValidity.REMOTE_OFFSET_MISSING
                    PlexOffsetProvenance.INVALID -> return ProgressCandidateValidity.REMOTE_OFFSET_INVALID
                    PlexOffsetProvenance.UNAVAILABLE -> return ProgressCandidateValidity.REMOTE_OFFSET_UNAVAILABLE
                    else -> Unit
                }
            }
            if (logicalId.isBlank() || bookId.isBlank() || trackId.isBlank()) {
                return ProgressCandidateValidity.INVALID_OUT_OF_RANGE
            }
            if (trackPositionMs < 0L || durationMs < 0L) {
                return ProgressCandidateValidity.INVALID_OUT_OF_RANGE
            }
            if (durationMs > 0L && trackPositionMs > durationMs + ProgressWritePolicy.POSITION_BOUNDARY_TOLERANCE_MS) {
                return ProgressCandidateValidity.INVALID_OUT_OF_RANGE
            }
            if (overallPositionMs < 0L) return ProgressCandidateValidity.INVALID_OUT_OF_RANGE
            val total = totalDurationMs ?: return ProgressCandidateValidity.UNKNOWN_DURATION
            if (total <= 0L) return ProgressCandidateValidity.UNKNOWN_DURATION
            val allowed = if (total > Long.MAX_VALUE - ProgressIntegrityPolicy.POSITION_TOLERANCE_MS) {
                Long.MAX_VALUE
            } else {
                total + ProgressIntegrityPolicy.POSITION_TOLERANCE_MS
            }
            return if (overallPositionMs > allowed) {
                ProgressCandidateValidity.INVALID_OUT_OF_RANGE
            } else {
                ProgressCandidateValidity.VALID
            }
        }

    val hasMeaningfulPosition: Boolean
        get() = validity in setOf(ProgressCandidateValidity.VALID, ProgressCandidateValidity.UNKNOWN_DURATION) &&
            overallPositionMs > ProgressIntegrityPolicy.MEANINGFUL_POSITION_MS

    fun timestampLabel(): String =
        if (timestampQuality == ProgressTimestampQuality.TRUSTED && updatedAtMs != null) {
            updatedAtMs.toString()
        } else {
            "unavailable"
        }
}

data class ProgressCandidatePresentation(
    val candidate: ProgressCandidate,
    val badges: Set<ProgressBadge>,
    val accessibilityDescription: String,
) {
    val isRecommended: Boolean
        get() = ProgressBadge.RECOMMENDED in badges
}

data class ProgressReconciliation(
    val local: ProgressCandidatePresentation,
    val remote: ProgressCandidatePresentation,
    val result: ProgressReconciliationResult,
    val requiresUserChoice: Boolean,
    val recommendedSource: ProgressCandidateSource?,
    /** The candidate selected automatically when the positions are within tolerance. */
    val automaticSource: ProgressCandidateSource? = null,
    val durableDecision: DurableProgressDecision = DurableProgressDecision.NO_BASELINE,
)

/**
 * Deterministic policy for comparing device and Plex positions.
 *
 * Recency and furthest progress are intentionally independent signals. A position difference at
 * or below [POSITION_TOLERANCE_MS] is synchronization drift, not a user-facing conflict.
 */
object ProgressIntegrityPolicy {
    /** Small sync drift should not interrupt playback with a user-facing conflict. */
    const val POSITION_TOLERANCE_MS = 120_000L
    /** Preserve the existing guard that distinguishes a real saved position from zero. */
    const val MEANINGFUL_POSITION_MS = 10_000L

    fun reconcile(
        local: ProgressCandidate,
        remote: ProgressCandidate,
    ): ProgressReconciliation {
        require(local.source == ProgressCandidateSource.LOCAL_DEVICE)
        require(remote.source == ProgressCandidateSource.PLEX)
        require(local.logicalId == remote.logicalId)

        val remoteZeroRejected =
            remote.overallPositionMs <= 0L &&
                local.hasMeaningfulPosition &&
                !remote.explicitReset
        val remoteOffsetUnavailable =
            remote.validity in
                setOf(
                    ProgressCandidateValidity.REMOTE_OFFSET_MISSING,
                    ProgressCandidateValidity.REMOTE_OFFSET_INVALID,
                    ProgressCandidateValidity.REMOTE_OFFSET_UNAVAILABLE,
                )
        val invalidCandidate =
            local.validity == ProgressCandidateValidity.INVALID_OUT_OF_RANGE ||
                remote.validity == ProgressCandidateValidity.INVALID_OUT_OF_RANGE ||
                remote.validity == ProgressCandidateValidity.REMOTE_OFFSET_INVALID
        val freshLocalImport =
            local.overallPositionMs == 0L &&
                local.updatedAtMs == null &&
                remote.hasMeaningfulPosition
        val equivalent =
            !invalidCandidate &&
                !freshLocalImport &&
            abs(local.overallPositionMs - remote.overallPositionMs) <= POSITION_TOLERANCE_MS

        val localMostRecent = isMoreRecent(local, remote)
        val remoteMostRecent = isMoreRecent(remote, local)
        val localFurthest =
            !equivalent && local.overallPositionMs > remote.overallPositionMs
        val remoteFurthest =
            !equivalent && remote.overallPositionMs > local.overallPositionMs

        val result = when {
            invalidCandidate -> ProgressReconciliationResult.INVALID_CANDIDATE_REJECTED
            remoteOffsetUnavailable -> ProgressReconciliationResult.REMOTE_OFFSET_UNAVAILABLE
            freshLocalImport -> ProgressReconciliationResult.REMOTE_IMPORTED
            remoteZeroRejected -> ProgressReconciliationResult.REMOTE_ZERO_REJECTED
            equivalent -> ProgressReconciliationResult.EQUIVALENT
            localMostRecent -> ProgressReconciliationResult.LOCAL_NEWER
            remoteMostRecent -> ProgressReconciliationResult.REMOTE_NEWER
            else -> ProgressReconciliationResult.AMBIGUOUS_CONFLICT
        }

        // A remote position that is proven newer must not silently destroy the device position.
        // A local position that is proven newer remains the local authority and is reported later.
        val requiresUserChoice =
            !equivalent &&
                !invalidCandidate &&
                !remoteOffsetUnavailable &&
                !freshLocalImport &&
                !remoteZeroRejected &&
                result != ProgressReconciliationResult.LOCAL_NEWER

        val recommendedSource = when {
            !invalidCandidate && !remoteOffsetUnavailable && !freshLocalImport && localMostRecent && localFurthest -> ProgressCandidateSource.LOCAL_DEVICE
            !invalidCandidate && !remoteOffsetUnavailable && !freshLocalImport && remoteMostRecent && remoteFurthest -> ProgressCandidateSource.PLEX
            else -> null
        }

        // Within the tolerance, use reliable recency when available. Equal or unavailable
        // timestamps deliberately fall back to the device candidate: this is deterministic,
        // preserves local-first/offline playback, and does not mistake a larger position for
        // a more authoritative one. Fresh local state is the one exception: an uninitialized
        // device may import meaningful Plex progress.
        val automaticSource = when {
            invalidCandidate || remoteOffsetUnavailable || remoteZeroRejected -> null
            freshLocalImport -> ProgressCandidateSource.PLEX
            !equivalent -> null
            localMostRecent -> ProgressCandidateSource.LOCAL_DEVICE
            remoteMostRecent -> ProgressCandidateSource.PLEX
            else -> ProgressCandidateSource.LOCAL_DEVICE
        }

        val localBadges = buildSet {
            if (!invalidCandidate && !remoteOffsetUnavailable && !freshLocalImport && localMostRecent) add(ProgressBadge.MOST_RECENT)
            if (!invalidCandidate && !remoteOffsetUnavailable && !freshLocalImport && localFurthest) add(ProgressBadge.FURTHEST_PROGRESS)
            if (recommendedSource == ProgressCandidateSource.LOCAL_DEVICE) {
                add(ProgressBadge.RECOMMENDED)
            }
        }
        val remoteBadges = buildSet {
            if (!invalidCandidate && !remoteOffsetUnavailable && !freshLocalImport && remoteMostRecent) add(ProgressBadge.MOST_RECENT)
            if (!invalidCandidate && !remoteOffsetUnavailable && !freshLocalImport && remoteFurthest) add(ProgressBadge.FURTHEST_PROGRESS)
            if (recommendedSource == ProgressCandidateSource.PLEX) {
                add(ProgressBadge.RECOMMENDED)
            }
        }

        return ProgressReconciliation(
            local = local.presentation(localBadges),
            remote = remote.presentation(remoteBadges),
            result = result,
            requiresUserChoice = requiresUserChoice,
            recommendedSource = recommendedSource,
            automaticSource = automaticSource,
        )
    }

    private fun isMoreRecent(
        candidate: ProgressCandidate,
        other: ProgressCandidate,
    ): Boolean =
        candidate.timestampQuality == ProgressTimestampQuality.TRUSTED &&
            other.timestampQuality == ProgressTimestampQuality.TRUSTED &&
            candidate.updatedAtMs != null &&
            other.updatedAtMs != null &&
            candidate.updatedAtMs > other.updatedAtMs

    private fun ProgressCandidate.presentation(
        badges: Set<ProgressBadge>,
    ): ProgressCandidatePresentation {
        val badgeText = badges.map { it.name.replace('_', ' ') }
        val chapterText = chapterTitle ?: chapterIndex?.let { "Track ${it + 1}" } ?: "Chapter unavailable"
        val relativeText = chapterRelativePositionMs?.let { "${it}ms into chapter" } ?: "Position within chapter unavailable"
        val recencyText =
            if (timestampQuality == ProgressTimestampQuality.TRUSTED && updatedAtMs != null) {
                "saved timestamp available"
            } else {
                "save time unavailable"
            }
        val badgeDescription = if (badgeText.isEmpty()) "no comparison badges" else badgeText.joinToString(", ")
        return ProgressCandidatePresentation(
            candidate = this,
            badges = badges,
            accessibilityDescription =
                "${source.name.replace('_', ' ')}; physical track ${trackPositionMs}ms; " +
                    "$chapterText; $relativeText; overall ${overallPositionMs}ms; " +
                    "$recencyText; $badgeDescription",
        )
    }
}

/** Durable comparison against the last verified local intent/remote observation. */
object DurableProgressReconciliationPolicy {
    fun decide(
        state: ProgressSyncStateEntity?,
        localPositionMs: Long,
        localActivityAtMs: Long?,
        remotePositionMs: Long?,
        remoteActivityAtMs: Long?,
        remoteProvenance: PlexOffsetProvenance,
    ): DurableProgressReconciliation {
        if (remoteProvenance == PlexOffsetProvenance.MISSING) {
            return DurableProgressReconciliation(
                DurableProgressDecision.REMOTE_MISSING,
                requiresUserChoice = false,
                automaticSource = null,
                reason = "remote_offset_missing",
            )
        }
        if (remoteProvenance == PlexOffsetProvenance.INVALID) {
            return DurableProgressReconciliation(
                DurableProgressDecision.REMOTE_INVALID,
                requiresUserChoice = false,
                automaticSource = null,
                reason = "remote_offset_invalid",
            )
        }
        if (remoteProvenance == PlexOffsetProvenance.UNAVAILABLE || remotePositionMs == null) {
            return DurableProgressReconciliation(
                DurableProgressDecision.REMOTE_UNAVAILABLE,
                requiresUserChoice = false,
                automaticSource = null,
                reason = "remote_offset_unavailable",
            )
        }
        if (state == null || state.lastVerifiedPositionMs == null) {
            return DurableProgressReconciliation(
                DurableProgressDecision.NO_BASELINE,
                requiresUserChoice = false,
                automaticSource = null,
                reason = "no_trusted_baseline",
            )
        }
        if (state.requestState == ProgressSyncRequestState.PENDING ||
            state.requestState == ProgressSyncRequestState.DISPATCHED
        ) {
            return DurableProgressReconciliation(
                DurableProgressDecision.LOCAL_SYNC_PENDING,
                requiresUserChoice = false,
                automaticSource = null,
                reason = "local_intent_pending",
            )
        }
        if (state.requestState == ProgressSyncRequestState.FAILED) {
            return DurableProgressReconciliation(
                DurableProgressDecision.LOCAL_SYNC_FAILED,
                requiresUserChoice = false,
                automaticSource = null,
                reason = "local_intent_failed",
            )
        }
        if (state.remoteActivityAtMs != null && remoteActivityAtMs != null && remoteActivityAtMs < state.remoteActivityAtMs) {
            return DurableProgressReconciliation(
                DurableProgressDecision.NO_CHANGE,
                requiresUserChoice = false,
                automaticSource = null,
                reason = "stale_remote_observation",
            )
        }

        val baseline = state.lastVerifiedPositionMs
        val positionEquivalent = abs(localPositionMs - remotePositionMs) <= ProgressIntegrityPolicy.POSITION_TOLERANCE_MS
        val localChanged =
            abs(localPositionMs - baseline) > ProgressIntegrityPolicy.POSITION_TOLERANCE_MS ||
                (state.intentRevision > (state.lastVerifiedIntentRevision ?: 0L) &&
                    localActivityAtMs != null &&
                    localActivityAtMs > (state.lastVerifiedAtMs ?: 0L))
        val remoteChanged = abs(remotePositionMs - baseline) > ProgressIntegrityPolicy.POSITION_TOLERANCE_MS
        val ownWriteObserved =
            state.pendingPositionMs != null &&
                abs(remotePositionMs - state.pendingPositionMs) <= ProgressIntegrityPolicy.POSITION_TOLERANCE_MS

        if (ownWriteObserved) {
            return DurableProgressReconciliation(
                DurableProgressDecision.OWN_WRITE_OBSERVED,
                requiresUserChoice = false,
                automaticSource = ProgressCandidateSource.LOCAL_DEVICE,
                reason = "remote_matches_pending_local_intent",
            )
        }
        return when {
            !localChanged && !remoteChanged -> DurableProgressReconciliation(
                DurableProgressDecision.NO_CHANGE,
                requiresUserChoice = false,
                automaticSource = null,
                reason = "both_match_verified_baseline",
            )
            localChanged && !remoteChanged -> DurableProgressReconciliation(
                DurableProgressDecision.LOCAL_ONLY,
                requiresUserChoice = false,
                automaticSource = null,
                reason = "only_local_changed",
            )
            !localChanged && remoteChanged -> DurableProgressReconciliation(
                DurableProgressDecision.REMOTE_ONLY,
                requiresUserChoice = false,
                automaticSource = ProgressCandidateSource.PLEX,
                reason = "only_remote_changed",
            )
            positionEquivalent -> DurableProgressReconciliation(
                DurableProgressDecision.CONVERGED,
                requiresUserChoice = false,
                automaticSource = ProgressCandidateSource.LOCAL_DEVICE,
                reason = "independent_changes_converged",
            )
            else -> DurableProgressReconciliation(
                DurableProgressDecision.INDEPENDENT_CONFLICT,
                requiresUserChoice = true,
                automaticSource = null,
                reason = "both_changed_independently",
            )
        }
    }
}

/** Plex's lastViewedAt is a Unix timestamp in seconds; Chronicle stores durable local times in ms. */
fun normalizePlexTimestampToMillis(timestamp: Long): Long? =
    timestamp.takeIf { it > 0L }?.let { seconds ->
        if (seconds < 10_000_000_000L) seconds * 1_000L else seconds
    }

data class ProgressConflict(
    val id: String,
    val reconciliation: ProgressReconciliation,
)

/** Process-scoped unresolved conflict state. Candidates remain intact until a choice is persisted. */
@Singleton
class ProgressConflictStore
    constructor(
        internal val stateStore: ProgressSyncStateStore? = null,
    ) {
        private data class Suppression(
            val remotePositionMs: Long,
            val remoteUpdatedAtMs: Long?,
            val choice: ProgressConflictChoice,
        )

        private val _active = MutableStateFlow<ProgressConflict?>(null)
        val active: StateFlow<ProgressConflict?> = _active.asStateFlow()
        private val suppressedFingerprints = mutableMapOf<String, String>()
        private val resolvedRemoteCandidates = mutableMapOf<String, Suppression>()

        @Synchronized
        fun publishIfNeeded(conflict: ProgressConflict) {
            val remote = conflict.reconciliation.remote.candidate
            if (
                stateStore?.let {
                    runBlocking {
                        it.isConflictSuppressed(
                            identity = conflict.id,
                            remotePositionMs = remote.overallPositionMs,
                            remoteUpdatedAtMs = remote.updatedAtMs,
                        )
                    }
                } == true
            ) {
                ProgressDiagnostics.record(
                    event = "CONFLICT_SUPPRESSED",
                    trackId = remote.trackId,
                    bookId = remote.bookId,
                    positionMs = remote.trackPositionMs,
                    reason = "durable_resolution",
                )
                Timber.i("[ProgressIntegrity] CONFLICT_SUPPRESSED id=${conflict.id} reason=durable_resolution")
                return
            }
            if (suppressedFingerprints[conflict.id] == conflict.fingerprint()) {
                ProgressDiagnostics.record(
                    event = "CONFLICT_SUPPRESSED",
                    trackId = remote.trackId,
                    bookId = remote.bookId,
                    positionMs = remote.trackPositionMs,
                    reason = "same_process_fingerprint",
                )
                return
            }
            resolvedRemoteCandidates[conflict.id]?.let { suppression ->
                if (
                    remote.overallPositionMs == suppression.remotePositionMs &&
                    remote.updatedAtMs == suppression.remoteUpdatedAtMs
                ) {
                    Timber.i(
                        "[ProgressIntegrity] CONFLICT_SUPPRESSED " +
                            "id=${conflict.id} reason=RECONCILIATION_PENDING choice=${suppression.choice}",
                    )
                    ProgressDiagnostics.record(
                        event = "CONFLICT_SUPPRESSED",
                        trackId = remote.trackId,
                        bookId = remote.bookId,
                        positionMs = remote.trackPositionMs,
                        reason = "same_remote_candidate",
                    )
                    return
                }
                resolvedRemoteCandidates.remove(conflict.id)
            }
            val existing = _active.value
            if (existing?.id == conflict.id && existing.reconciliation == conflict.reconciliation) return
            _active.value = conflict
            ProgressDiagnostics.record(
                event = "CONFLICT_DETECTED",
                trackId = conflict.reconciliation.local.candidate.trackId,
                bookId = conflict.reconciliation.local.candidate.bookId,
                positionMs = conflict.reconciliation.local.candidate.trackPositionMs,
                reason = conflict.reconciliation.durableDecision.name,
                provenance = conflict.reconciliation.remote.candidate.remoteOffsetProvenance.name,
            )
        }

        @Synchronized
        fun retractIfObsolete(
            conflictId: String,
            reason: ProgressReconciliationResult,
        ) {
            if (_active.value?.id != conflictId) return
            _active.value = null
            Timber.i("[ProgressIntegrity] CONFLICT_RETRACTED reason=$reason")
        }

        /** Dismisses only the presentation. It does not alter either candidate. */
        @Synchronized
        fun cancel(conflictId: String) {
            _active.value?.takeIf { it.id == conflictId }?.let {
                // Keep the unresolved candidates intact, but suppress this exact conflict for
                // the remainder of the process-scoped playback session. A changed position or
                // timestamp produces a new fingerprint and is eligible for a new prompt.
                suppressedFingerprints[conflictId] = it.fingerprint()
            }
            Timber.i("[ProgressIntegrity] CONFLICT_CANCELLED id=$conflictId")
        }

        @Synchronized
        fun resolved(
            conflictId: String,
            choice: ProgressConflictChoice,
        ) {
            _active.value?.takeIf { it.id == conflictId }?.let {
                suppressedFingerprints[conflictId] = it.fingerprint()
                stateStore?.let { stateStore ->
                    runBlocking {
                        stateStore.recordConflictResolution(
                            identity = conflictId,
                            remotePositionMs = it.reconciliation.remote.candidate.overallPositionMs,
                            remoteUpdatedAtMs = it.reconciliation.remote.candidate.updatedAtMs,
                            fingerprint = it.fingerprint(),
                            choice = choice.name,
                        )
                    }
                }
                resolvedRemoteCandidates[conflictId] =
                    Suppression(
                        remotePositionMs = it.reconciliation.remote.candidate.overallPositionMs,
                        remoteUpdatedAtMs = it.reconciliation.remote.candidate.updatedAtMs,
                        choice = choice,
                    )
            }
            if (_active.value?.id == conflictId) _active.value = null
            ProgressDiagnostics.record(
                event = "CONFLICT_RESOLVED",
                reason = "choice=$choice",
            )
        }

        private fun ProgressConflict.fingerprint(): String =
            listOf(
                id,
                reconciliation.local.candidate.overallPositionMs,
                reconciliation.local.candidate.updatedAtMs,
                reconciliation.remote.candidate.overallPositionMs,
                reconciliation.remote.candidate.updatedAtMs,
                reconciliation.result,
            ).joinToString("|")
    }

suspend fun ProgressConflictStore.consider(
    localTrack: MediaItemTrack,
    localOverallPositionMs: Long,
    localTotalDurationMs: Long,
    remoteTrack: MediaItemTrack,
    remoteOverallPositionMs: Long,
    remoteTotalDurationMs: Long,
): ProgressReconciliation {
    val local = ProgressCandidate(
        logicalId = localTrack.id,
        bookId = localTrack.parentKey,
        trackId = localTrack.id,
        source = ProgressCandidateSource.LOCAL_DEVICE,
        trackPositionMs = localTrack.progress,
        overallPositionMs = localOverallPositionMs,
        durationMs = localTrack.duration,
        updatedAtMs = localTrack.lastViewedAt.takeIf { it > 0L },
        timestampQuality = if (localTrack.lastViewedAt > 0L) ProgressTimestampQuality.TRUSTED else ProgressTimestampQuality.UNAVAILABLE,
        chapterIndex = null,
        chapterRelativePositionMs = null,
        totalDurationMs = localTotalDurationMs,
        remoteOffsetProvenance = PlexOffsetProvenance.UNAVAILABLE,
    )
    val remoteTimestamp = normalizePlexTimestampToMillis(remoteTrack.lastViewedAt)
    val remote = ProgressCandidate(
        logicalId = localTrack.id,
        bookId = localTrack.parentKey,
        trackId = localTrack.id,
        source = ProgressCandidateSource.PLEX,
        trackPositionMs = remoteTrack.progress,
        overallPositionMs = remoteOverallPositionMs,
        durationMs = remoteTrack.duration,
        updatedAtMs = remoteTimestamp,
        timestampQuality = if (remoteTimestamp != null) ProgressTimestampQuality.TRUSTED else ProgressTimestampQuality.UNAVAILABLE,
        chapterIndex = null,
        chapterRelativePositionMs = null,
        totalDurationMs = remoteTotalDurationMs,
        remoteOffsetProvenance = remoteTrack.remoteOffsetProvenance,
    )
    val baseReconciliation = ProgressIntegrityPolicy.reconcile(local, remote)
    val observedRemotePosition =
        remoteTrack.progress.takeIf {
            remoteTrack.remoteOffsetProvenance == PlexOffsetProvenance.PRESENT ||
                remoteTrack.remoteOffsetProvenance == PlexOffsetProvenance.EXPLICIT_ZERO
        }
    val durableState = stateStore?.getByLibraryAndTrack(localTrack.libraryId, localTrack.id)
    val durableDecision =
        stateStore?.let {
            DurableProgressReconciliationPolicy.decide(
                state = durableState,
                localPositionMs = localTrack.progress,
                localActivityAtMs = localTrack.lastViewedAt.takeIf { value -> value > 0L },
                remotePositionMs = observedRemotePosition,
                remoteActivityAtMs = remoteTimestamp,
                remoteProvenance = remoteTrack.remoteOffsetProvenance,
            )
        } ?: DurableProgressReconciliation(
            decision = DurableProgressDecision.NO_BASELINE,
            requiresUserChoice = baseReconciliation.requiresUserChoice,
            automaticSource = baseReconciliation.automaticSource,
            reason = "legacy_in_memory_policy",
        )
    val reconciliation =
        baseReconciliation.copy(
            requiresUserChoice =
                if (durableState == null && stateStore != null) {
                    baseReconciliation.requiresUserChoice
                } else {
                    durableDecision.requiresUserChoice
                },
            recommendedSource =
                if (durableState == null && stateStore != null) {
                    baseReconciliation.recommendedSource
                } else {
                    durableDecision.automaticSource
                },
            automaticSource =
                if (durableState == null && stateStore != null) {
                    baseReconciliation.automaticSource
                } else {
                    durableDecision.automaticSource
                },
            durableDecision = durableDecision.decision,
        )
    stateStore?.observeRemote(
        libraryId = localTrack.libraryId,
        trackId = localTrack.id,
        positionMs = observedRemotePosition,
        provenance = remoteTrack.remoteOffsetProvenance,
        remoteActivityAtMs = remoteTimestamp,
    )
    ProgressDiagnostics.record(
        event = "RECONCILIATION_DECISION",
        trackId = localTrack.id,
        bookId = localTrack.parentKey,
        positionMs = localTrack.progress,
        observedPositionMs = observedRemotePosition,
        reason = durableDecision.reason,
        provenance = remoteTrack.remoteOffsetProvenance.name,
    )
    when (durableDecision.decision) {
        DurableProgressDecision.REMOTE_ONLY ->
            ProgressDiagnostics.record(
                event = "REMOTE_ACTIVITY_CONFIRMED",
                trackId = localTrack.id,
                bookId = localTrack.parentKey,
                positionMs = observedRemotePosition,
                reason = durableDecision.reason,
                provenance = remoteTrack.remoteOffsetProvenance.name,
            )
        DurableProgressDecision.OWN_WRITE_OBSERVED ->
            ProgressDiagnostics.record(
                event = "REMOTE_ACTIVITY_UNCERTAIN",
                trackId = localTrack.id,
                bookId = localTrack.parentKey,
                positionMs = observedRemotePosition,
                reason = durableDecision.reason,
                provenance = remoteTrack.remoteOffsetProvenance.name,
            )
        DurableProgressDecision.LOCAL_SYNC_PENDING,
        DurableProgressDecision.LOCAL_SYNC_FAILED,
        DurableProgressDecision.REMOTE_UNAVAILABLE,
        DurableProgressDecision.REMOTE_MISSING,
        DurableProgressDecision.REMOTE_INVALID,
        -> ProgressDiagnostics.record(
            event = "RECONCILIATION_DEFERRED",
            trackId = localTrack.id,
            bookId = localTrack.parentKey,
            positionMs = localTrack.progress,
            observedPositionMs = observedRemotePosition,
            reason = durableDecision.reason,
            provenance = remoteTrack.remoteOffsetProvenance.name,
        )
        else -> Unit
    }
    if (remoteTrack.remoteOffsetProvenance == PlexOffsetProvenance.EXPLICIT_ZERO) {
        ProgressDiagnostics.record(
            event = "REMOTE_OFFSET_EXPLICIT_ZERO",
            trackId = remoteTrack.id,
            bookId = remoteTrack.parentKey,
            positionMs = remoteTrack.progress,
            reason = reconciliation.result.name,
        )
        if (reconciliation.result != ProgressReconciliationResult.REMOTE_ZERO_REJECTED) {
            ProgressDiagnostics.record(
                event = "EXPLICIT_ZERO_ACCEPTED",
                trackId = remoteTrack.id,
                bookId = remoteTrack.parentKey,
                positionMs = remoteTrack.progress,
                reason = reconciliation.result.name,
                provenance = PlexOffsetProvenance.EXPLICIT_ZERO.name,
            )
        }
    }
    Timber.i(
        "[ProgressIntegrity] REMOTE_RECEIVED identity=${localTrack.id.substringAfterLast(':')} " +
            "localMs=${local.overallPositionMs} remoteMs=${remote.overallPositionMs} " +
            "localUpdatedAtMs=${local.updatedAtMs} remoteUpdatedAtMs=${remote.updatedAtMs} " +
            "localTimestamp=${local.timestampQuality} remoteTimestamp=${remote.timestampQuality}",
    )
    Timber.i(
        "[ProgressIntegrity] RECONCILE result=${reconciliation.result} " +
            "automatic=${reconciliation.automaticSource} requiresChoice=${reconciliation.requiresUserChoice}",
    )
    if (reconciliation.result == ProgressReconciliationResult.REMOTE_ZERO_REJECTED) {
        Timber.i(
            "[ProgressIntegrity] ZERO_REJECTED reason=MEANINGFUL_LOCAL_EXISTS " +
                "identity=${localTrack.id.substringAfterLast(':')}",
        )
    }
    if (reconciliation.result == ProgressReconciliationResult.REMOTE_OFFSET_UNAVAILABLE) {
        ProgressDiagnostics.record(
            event = if (remoteTrack.remoteOffsetProvenance == PlexOffsetProvenance.INVALID) {
                "REMOTE_OFFSET_INVALID"
            } else if (remoteTrack.remoteOffsetProvenance == PlexOffsetProvenance.MISSING) {
                "REMOTE_OFFSET_MISSING"
            } else {
                "REMOTE_OFFSET_UNAVAILABLE"
            },
            trackId = remoteTrack.id,
            bookId = remoteTrack.parentKey,
            positionMs = remoteTrack.progress,
            reason = "not_a_competing_candidate",
        )
    }
    if (reconciliation.result == ProgressReconciliationResult.INVALID_CANDIDATE_REJECTED) {
        Timber.w(
            "[ProgressIntegrity] CANDIDATE_REJECTED reason=OUT_OF_RANGE " +
                "identity=${localTrack.id.substringAfterLast(':')} localMs=${local.overallPositionMs} " +
                "remoteMs=${remote.overallPositionMs}",
        )
    }
    val conflictId = "${localTrack.libraryId}:${localTrack.parentKey}:${localTrack.id}"
    if (reconciliation.requiresUserChoice) {
        publishIfNeeded(
            ProgressConflict(
                id = conflictId,
                reconciliation = reconciliation,
            ),
        )
    } else {
        retractIfObsolete(conflictId, reconciliation.result)
    }
    return reconciliation
}
