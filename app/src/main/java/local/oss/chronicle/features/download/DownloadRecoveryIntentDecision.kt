package local.oss.chronicle.features.download

import com.tonyodev.fetch2.Status

/** Decides whether an unfinished Fetch lifecycle still needs durable rediscovery. */
internal object DownloadRecoveryIntentDecision {
    fun retainAfterFetchFinished(
        fetchStatuses: List<Status>,
        finalStatus: DownloadStatus,
    ): Boolean = when {
        finalStatus == DownloadStatus.WAITING_NETWORK -> true
        finalStatus == DownloadStatus.REPAIRABLE && fetchStatuses.any {
            it == Status.REMOVED || it == Status.DELETED
        } -> true
        else -> false
    }
}
