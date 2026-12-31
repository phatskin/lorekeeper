package local.oss.chronicle.features.download

/** Decides what a local-file scan may safely publish for a persisted download. */
object DownloadReconciliationDecision {
    fun decide(
        hasTracks: Boolean,
        allTracksValid: Boolean,
        hasCachedEvidence: Boolean,
        previousStatus: DownloadStatus?,
    ): DownloadStatus? = when {
        !hasTracks -> null
        allTracksValid -> DownloadStatus.COMPLETED
        hasCachedEvidence || previousStatus in setOf(
            DownloadStatus.COMPLETED,
            DownloadStatus.REPAIRABLE,
        ) -> DownloadStatus.REPAIRABLE
        else -> null
    }
}
