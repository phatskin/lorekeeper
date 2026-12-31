package local.oss.chronicle.features.download

import com.tonyodev.fetch2.Download
import com.tonyodev.fetch2.Error
import com.tonyodev.fetch2.Status

enum class DownloadStatus {
    NOT_DOWNLOADED,
    QUEUED,
    CONNECTING,
    DOWNLOADING,
    REPAIRABLE,
    REPAIRING,
    PAUSED,
    WAITING_NETWORK,
    COMPLETED,
    FAILED,
    CANCELLED,
}

data class DownloadState(
    val bookId: String,
    val status: DownloadStatus,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long? = null,
    val progressPercent: Int? = null,
    val failureReason: String? = null,
) {
    val displayLabel: String
        get() = when (status) {
            DownloadStatus.NOT_DOWNLOADED -> ""
            DownloadStatus.QUEUED -> "Queued"
            DownloadStatus.CONNECTING -> "Connecting"
            DownloadStatus.DOWNLOADING -> progressPercent?.let { "Downloading $it%" } ?: "Downloading"
            DownloadStatus.REPAIRABLE -> "Repair available"
            DownloadStatus.REPAIRING -> "Repairing"
            DownloadStatus.PAUSED -> "Paused"
            DownloadStatus.WAITING_NETWORK -> "Waiting for network"
            DownloadStatus.COMPLETED -> "Downloaded"
            DownloadStatus.FAILED -> "Failed"
            DownloadStatus.CANCELLED -> "Cancelled"
        }

    companion object {
        fun notDownloaded(bookId: String) = DownloadState(bookId, DownloadStatus.NOT_DOWNLOADED)

        fun queued(bookId: String) = DownloadState(bookId, DownloadStatus.QUEUED)

        fun connecting(bookId: String) = DownloadState(bookId, DownloadStatus.CONNECTING)

        fun repairable(bookId: String, reason: String = "INVALID_COMPLETED_FILE") =
            DownloadState(bookId, DownloadStatus.REPAIRABLE, failureReason = reason)

        fun repairing(bookId: String) = DownloadState(bookId, DownloadStatus.REPAIRING)

        fun cancelled(bookId: String) = DownloadState(bookId, DownloadStatus.CANCELLED)
    }
}

/** Converts Fetch's per-track state into the one application-facing book state. */
object DownloadStateMapper {
    fun fromGroupEvent(
        bookId: String,
        groupDownloads: List<Download>,
        authoritativeDownload: Download,
        waitingForNetwork: Boolean,
    ): DownloadState {
        val mergedDownloads = groupDownloads.map { download ->
            if (download.id == authoritativeDownload.id) authoritativeDownload else download
        }.let { downloads ->
            if (downloads.any { it.id == authoritativeDownload.id }) downloads else downloads + authoritativeDownload
        }
        val activeEvent = authoritativeDownload.status in setOf(
            Status.DOWNLOADING,
            Status.PAUSED,
            Status.COMPLETED,
        )
        return fromDownloads(
            bookId = bookId,
            downloads = mergedDownloads,
            waitingForNetwork = waitingForNetwork && !activeEvent,
        )
    }

    fun fromDownloads(
        bookId: String,
        downloads: List<Download>,
        waitingForNetwork: Boolean = false,
    ): DownloadState {
        if (downloads.isEmpty()) return DownloadState.notDownloaded(bookId)

        val bytesDownloaded = downloads.fold(0L) { total, download ->
            safeAdd(total, download.downloaded.coerceAtLeast(0L))
        }
        // A partial aggregate is not a trustworthy book total. Keep it unknown until every
        // track reports a positive size so the UI never presents a misleading denominator.
        val totalBytes = downloads
            .takeIf { group -> group.all { it.total > 0L } }
            ?.fold(0L) { total, download -> safeAdd(total, download.total) }
            ?.takeIf { it > 0L }
        val allCompleted = downloads.all { it.status == Status.COMPLETED }
        val progressPercent = when {
            allCompleted -> 100
            totalBytes == null -> null
            else -> percentage(bytesDownloaded, totalBytes)
        }
        val failedDownloads = downloads.filter { it.status == Status.FAILED || it.error != Error.NONE }
        val terminalFailure = failedDownloads.firstOrNull { !DownloadErrorClassifier.isRecoverable(it.error) }
        val recoverableFailure = failedDownloads.firstOrNull { DownloadErrorClassifier.isRecoverable(it.error) }
        val failedDownload = terminalFailure ?: recoverableFailure
        val status = when {
            terminalFailure != null -> DownloadStatus.FAILED
            waitingForNetwork || recoverableFailure != null -> DownloadStatus.WAITING_NETWORK
            downloads.any { it.status == Status.PAUSED } -> DownloadStatus.PAUSED
            downloads.any { it.status == Status.DOWNLOADING } -> DownloadStatus.DOWNLOADING
            downloads.all { it.status == Status.COMPLETED } -> DownloadStatus.COMPLETED
            else -> DownloadStatus.QUEUED
        }

        return DownloadState(
            bookId = bookId,
            status = status,
            bytesDownloaded = bytesDownloaded,
            totalBytes = totalBytes,
            progressPercent = progressPercent,
            failureReason = failedDownload?.let { download ->
                if (download.error == Error.NONE) "FETCH_${download.status.name}" else download.error.name
            },
        )
    }

    private fun safeAdd(first: Long, second: Long): Long =
        if (Long.MAX_VALUE - first < second) Long.MAX_VALUE else first + second

    private fun percentage(downloaded: Long, total: Long): Int {
        if (total <= 0L) return 0
        if (downloaded >= total) return 100
        return ((downloaded % total) * 100L / total).toInt().coerceIn(0, 100)
    }
}
