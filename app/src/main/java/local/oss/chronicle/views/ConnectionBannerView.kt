package local.oss.chronicle.views

import android.content.Context
import android.graphics.Color
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.setPadding
import local.oss.chronicle.R
import local.oss.chronicle.data.sources.plex.PlexConfig
import local.oss.chronicle.features.appearance.lorekeeperColor

enum class ConnectionBannerState { HIDDEN, CONNECTING, OFFLINE, WAITING }

object ConnectionBannerProjection {
    fun from(status: PlexConfig.ConnectionStatus?): ConnectionBannerState = when (status) {
        PlexConfig.ConnectionStatus.OFFLINE -> ConnectionBannerState.OFFLINE
        PlexConfig.ConnectionStatus.NETWORK_AVAILABLE,
        PlexConfig.ConnectionStatus.CONNECTING -> ConnectionBannerState.CONNECTING
        PlexConfig.ConnectionStatus.CONNECTION_FAILED -> ConnectionBannerState.WAITING
        PlexConfig.ConnectionStatus.CONNECTED -> ConnectionBannerState.HIDDEN
        null -> ConnectionBannerState.HIDDEN
    }
}

/** Observer-only connection status surface. It never probes or owns connection state. */
class ConnectionBannerView
    @JvmOverloads
    constructor(
        context: Context,
        attrs: AttributeSet? = null,
    ) : LinearLayout(context, attrs) {
        private val titleView = TextView(context)
        private val messageView = TextView(context)
        private val retryButton = Button(context)

        var onRetry: (() -> Unit)? = null

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(resources.getDimensionPixelSize(R.dimen.space_medium))
            setBackgroundColor(context.lorekeeperColor(R.attr.lorekeeperSurface))
            elevation = resources.getDimension(R.dimen.elevation_raised)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE

            val textColumn = LinearLayout(context).apply {
                orientation = VERTICAL
                layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
            }
            titleView.setTextAppearance(R.style.TextAppearance_Chronicle_Label)
            titleView.setTextColor(context.lorekeeperColor(R.attr.lorekeeperPrimaryText))
            messageView.setTextAppearance(R.style.TextAppearance_Chronicle_Metadata)
            messageView.setTextColor(context.lorekeeperColor(R.attr.lorekeeperSecondaryText))
            textColumn.addView(titleView)
            textColumn.addView(messageView)
            addView(textColumn)

            retryButton.text = context.getString(R.string.connection_try_again)
            retryButton.setTextColor(context.lorekeeperColor(R.attr.lorekeeperAccent))
            retryButton.setBackgroundColor(Color.TRANSPARENT)
            retryButton.setOnClickListener { onRetry?.invoke() }
            addView(retryButton, LayoutParams(LayoutParams.WRAP_CONTENT, resources.getDimensionPixelSize(R.dimen.minimum_touch_target)))
            render(null)
        }

        fun render(status: PlexConfig.ConnectionStatus?) {
            when (ConnectionBannerProjection.from(status)) {
                ConnectionBannerState.HIDDEN -> visibility = GONE
                ConnectionBannerState.CONNECTING -> show(
                    R.string.connection_connecting_title,
                    R.string.connection_connecting_message,
                    showRetry = false,
                )
                ConnectionBannerState.OFFLINE -> show(
                    R.string.plex_status_offline,
                    R.string.connection_offline_message,
                    showRetry = false,
                )
                ConnectionBannerState.WAITING -> show(
                    R.string.connection_waiting_title,
                    R.string.connection_waiting_message,
                    showRetry = onRetry != null,
                )
            }
        }

        private fun show(title: Int, message: Int, showRetry: Boolean) {
            visibility = VISIBLE
            titleView.setText(title)
            messageView.setText(message)
            retryButton.visibility = if (showRetry) VISIBLE else GONE
        }
    }
