package local.oss.chronicle.views

import android.content.Context
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatTextView
import local.oss.chronicle.R
import local.oss.chronicle.features.download.ByteSizeFormatter
import local.oss.chronicle.features.download.DownloadState
import local.oss.chronicle.features.download.DownloadStatus

/** User-facing download status; it only renders the canonical DownloadState it receives. */
class DownloadStateView
    @JvmOverloads
    constructor(
        context: Context,
        attrs: AttributeSet? = null,
    ) : AppCompatTextView(context, attrs) {
        init {
            setTextAppearance(R.style.TextAppearance_Chronicle_Status)
            setBackgroundResource(R.drawable.download_state_background)
            visibility = GONE
            minHeight = resources.getDimensionPixelSize(R.dimen.minimum_touch_target)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        }

        fun setDownloadState(state: DownloadState?) {
            val visible = state?.status in setOf(
                DownloadStatus.QUEUED,
                DownloadStatus.CONNECTING,
                DownloadStatus.DOWNLOADING,
                DownloadStatus.REPAIRABLE,
                DownloadStatus.REPAIRING,
                DownloadStatus.PAUSED,
                DownloadStatus.WAITING_NETWORK,
                DownloadStatus.FAILED,
            )
            visibility = if (visible) VISIBLE else GONE
            if (!visible || state == null) return
            text = labelFor(state)
            contentDescription = text
        }

        private fun labelFor(state: DownloadState): String = when (state.status) {
            DownloadStatus.QUEUED -> context.getString(R.string.download_state_queued)
            DownloadStatus.CONNECTING -> context.getString(R.string.download_state_connecting)
            DownloadStatus.DOWNLOADING -> state.totalBytes?.let {
                context.getString(
                    R.string.download_state_downloading_bytes,
                    ByteSizeFormatter.format(state.bytesDownloaded),
                    ByteSizeFormatter.format(it),
                ) + state.progressPercent?.let { percent -> " ($percent%)" }.orEmpty()
            } ?: state.progressPercent?.let {
                context.getString(R.string.download_state_downloading, it)
            } ?: context.getString(R.string.download_state_downloading_unknown)
            DownloadStatus.REPAIRABLE -> "Repair available"
            DownloadStatus.REPAIRING -> "Repairing"
            DownloadStatus.PAUSED -> context.getString(R.string.download_state_paused)
            DownloadStatus.WAITING_NETWORK -> context.getString(R.string.download_state_waiting)
            DownloadStatus.FAILED -> context.getString(R.string.download_failed_notification_title)
            else -> ""
        }
    }
