package local.oss.chronicle.views

import local.oss.chronicle.features.download.DownloadState
import local.oss.chronicle.features.download.DownloadStatus

/** Pure progress projection used by the cover renderer and its unit tests. */
internal object DownloadCoverProgress {
    fun fraction(state: DownloadState?): Float = when {
        state == null -> 1f
        !isProgressVisible(state) -> 1f
        state.status == DownloadStatus.COMPLETED -> 1f
        else -> (state.progressPercent ?: 0).coerceIn(0, 100) / 100f
    }

    fun isProgressVisible(state: DownloadState): Boolean = state.status in setOf(
        DownloadStatus.QUEUED,
        DownloadStatus.CONNECTING,
        DownloadStatus.DOWNLOADING,
        DownloadStatus.REPAIRABLE,
        DownloadStatus.REPAIRING,
        DownloadStatus.PAUSED,
        DownloadStatus.WAITING_NETWORK,
        DownloadStatus.FAILED,
    )
}
