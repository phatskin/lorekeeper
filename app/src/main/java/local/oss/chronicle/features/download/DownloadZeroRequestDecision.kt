package local.oss.chronicle.features.download

/** Outcomes for request preparation that produced no new Fetch requests. */
internal enum class DownloadZeroRequestOutcome {
    COMPLETE,
    WAITING_NETWORK,
    REPAIRABLE,
    FAILED,
}

internal object DownloadZeroRequestDecision {
    fun decide(
        requiredTrackCount: Int,
        validTrackCount: Int,
        waitingForNetwork: Boolean,
        metadataAvailable: Boolean,
        repairing: Boolean,
    ): DownloadZeroRequestOutcome = when {
        requiredTrackCount > 0 && validTrackCount == requiredTrackCount ->
            DownloadZeroRequestOutcome.COMPLETE
        waitingForNetwork -> DownloadZeroRequestOutcome.WAITING_NETWORK
        repairing && metadataAvailable -> DownloadZeroRequestOutcome.REPAIRABLE
        else -> DownloadZeroRequestOutcome.FAILED
    }
}
