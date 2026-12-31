package local.oss.chronicle.features.download

import com.tonyodev.fetch2.Status

/**
 * Fetch remains the owner of rows that are still eligible for its scheduler. Chronicle must not
 * retire those rows while reconciling a retry: doing so can create duplicate requests and consume
 * all available Fetch slots without making progress.
 */
internal object DownloadFetchRowPolicy {
    fun isSchedulerOwned(status: Status): Boolean = status in setOf(
        Status.NONE,
        Status.ADDED,
        Status.QUEUED,
        Status.DOWNLOADING,
    )

    fun isIntentionalRemovalOnly(statuses: List<Status>): Boolean =
        statuses.isNotEmpty() && statuses.all {
            it == Status.REMOVED || it == Status.DELETED || it == Status.CANCELLED
        }
}
