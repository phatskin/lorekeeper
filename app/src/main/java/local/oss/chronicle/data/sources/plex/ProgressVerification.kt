package local.oss.chronicle.data.sources.plex

import kotlin.math.abs
import local.oss.chronicle.data.sources.plex.model.PlexOffsetProvenance

enum class ProgressVerificationStatus {
    MATCHED,
    MISMATCH,
    UNAVAILABLE,
}

data class ProgressVerification(
    val status: ProgressVerificationStatus,
    val expectedPositionMs: Long,
    val observedPositionMs: Long?,
    val observedProvenance: PlexOffsetProvenance,
    val attempts: Int,
)

/** Pure interpretation of Plex metadata; missing is never interpreted as an explicit zero. */
object ProgressVerificationPolicy {
    const val POSITION_TOLERANCE_MS = 1_000L

    fun evaluate(
        expectedPositionMs: Long,
        observedPositionMs: Long?,
        observedProvenance: PlexOffsetProvenance,
        attempts: Int,
    ): ProgressVerification {
        val status =
            when (observedProvenance) {
                PlexOffsetProvenance.PRESENT,
                PlexOffsetProvenance.EXPLICIT_ZERO,
                -> {
                    if (
                        observedPositionMs != null &&
                        abs(observedPositionMs - expectedPositionMs) <= POSITION_TOLERANCE_MS
                    ) {
                        ProgressVerificationStatus.MATCHED
                    } else {
                        ProgressVerificationStatus.MISMATCH
                    }
                }
                PlexOffsetProvenance.MISSING,
                PlexOffsetProvenance.INVALID,
                PlexOffsetProvenance.UNAVAILABLE,
                -> ProgressVerificationStatus.UNAVAILABLE
            }
        return ProgressVerification(
            status = status,
            expectedPositionMs = expectedPositionMs,
            observedPositionMs = observedPositionMs,
            observedProvenance = observedProvenance,
            attempts = attempts,
        )
    }
}
