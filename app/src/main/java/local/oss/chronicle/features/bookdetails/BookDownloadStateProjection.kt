package local.oss.chronicle.features.bookdetails

import local.oss.chronicle.features.download.DownloadState
import local.oss.chronicle.features.download.DownloadStatus

/**
 * The Book Details projection of the singleton download authority.
 *
 * This object contains no connection or transfer logic. Recreated screens receive the latest
 * canonical state map and project only their own book entry.
 */
internal object BookDownloadStateProjection {
    fun forBook(
        states: Map<String, DownloadState>,
        bookId: String,
        bookCached: Boolean,
    ): DownloadState =
        states[bookId]
            ?: if (bookCached) {
                DownloadState(
                    bookId = bookId,
                    status = DownloadStatus.COMPLETED,
                    progressPercent = 100,
                )
            } else {
                DownloadState.notDownloaded(bookId)
            }

    fun isActive(state: DownloadState?): Boolean =
        state?.status in setOf(
            DownloadStatus.QUEUED,
            DownloadStatus.CONNECTING,
            DownloadStatus.DOWNLOADING,
            DownloadStatus.REPAIRING,
            DownloadStatus.PAUSED,
            DownloadStatus.WAITING_NETWORK,
        )
}
