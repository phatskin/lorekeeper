package local.oss.chronicle.features.download

import com.tonyodev.fetch2.Status

enum class DownloadDispatchAction {
    ELIGIBLE,
    WAITING_NETWORK,
    WAITING_FOR_CAPACITY,
    ALREADY_ACTIVE,
    NO_QUEUED_DOWNLOAD,
    FETCH_CLOSED,
}

/** Reports whether an accepted Fetch queue is eligible for Fetch's own scheduler. */
object DownloadDispatchPlanner {
    fun plan(
        groupStatuses: List<Status>,
        activeCount: Int,
        concurrentLimit: Int,
        networkUsable: Boolean,
        fetchClosed: Boolean,
    ): DownloadDispatchAction {
        if (fetchClosed) return DownloadDispatchAction.FETCH_CLOSED
        if (!networkUsable) return DownloadDispatchAction.WAITING_NETWORK
        if (groupStatuses.any { it == Status.DOWNLOADING }) return DownloadDispatchAction.ALREADY_ACTIVE
        if (concurrentLimit > 0 && activeCount >= concurrentLimit) {
            return DownloadDispatchAction.WAITING_FOR_CAPACITY
        }
        return if (groupStatuses.any { it == Status.QUEUED }) {
            DownloadDispatchAction.ELIGIBLE
        } else {
            DownloadDispatchAction.NO_QUEUED_DOWNLOAD
        }
    }
}
