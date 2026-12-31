package local.oss.chronicle.features.home

import local.oss.chronicle.data.model.Audiobook
import local.oss.chronicle.features.download.DownloadState
import local.oss.chronicle.features.download.DownloadStatus

object HomePresentation {
    private val activeStatuses = setOf(
        DownloadStatus.QUEUED,
        DownloadStatus.CONNECTING,
        DownloadStatus.DOWNLOADING,
        DownloadStatus.REPAIRING,
        DownloadStatus.PAUSED,
        DownloadStatus.WAITING_NETWORK,
    )

    fun activeDownloads(states: Map<String, DownloadState>): Map<String, DownloadState> =
        states.filterValues { it.status in activeStatuses }

    fun activeBooks(
        books: List<Audiobook>,
        states: Map<String, DownloadState>,
    ): List<Audiobook> {
        val activeIds = activeDownloads(states).keys
        return books.filter { it.id in activeIds }
    }

    fun shouldShowDownloading(states: Map<String, DownloadState>): Boolean =
        activeDownloads(states).isNotEmpty()

    fun continueListeningBooks(
        books: List<Audiobook>,
        dismissedBookIds: Set<String>,
        offline: Boolean,
    ): List<Audiobook> = books.filter { book ->
        book.id !in dismissedBookIds && (!offline || book.isCached)
    }

    fun qualifiesForContinueListening(
        lastViewedAt: Long,
        progress: Long,
        duration: Long,
    ): Boolean =
        lastViewedAt != 0L && progress >= 0L && (duration <= 0L || progress < duration - 120_000L)
}
