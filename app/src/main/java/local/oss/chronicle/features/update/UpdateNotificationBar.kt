package local.oss.chronicle.features.update

import android.content.Context
import android.util.AttributeSet
import android.view.accessibility.AccessibilityManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.MotionEvent
import android.view.View
import android.view.Gravity
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import local.oss.chronicle.R
import java.util.Locale

class UpdateNotificationBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {
    private val title = TextView(context)
    private val subtitle = TextView(context)
    private val viewButton = TextView(context)
    private val closeButton = ImageButton(context)
    private var timeoutRunnable: Runnable? = null
    private var downX = 0f
    private var downY = 0f

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = GONE
        setPadding(dp(16), dp(8), dp(8), dp(8))
        background = GradientDrawable().apply {
            setColor(Color.rgb(0xC6, 0xA1, 0x3B))
        }
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES

        val icon = ImageView(context).apply {
            setImageResource(R.drawable.ic_update)
            setColorFilter(Color.rgb(0x1B, 0x1A, 0x16))
            contentDescription = context.getString(R.string.update_available)
            layoutParams = LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(12) }
        }
        addView(icon)

        val copy = LinearLayout(context).apply {
            orientation = VERTICAL
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        title.text = context.getString(R.string.update_available)
        title.setTextColor(Color.rgb(0x1B, 0x1A, 0x16))
        title.textSize = 15f
        title.setTypeface(title.typeface, android.graphics.Typeface.BOLD)
        subtitle.setTextColor(Color.rgb(0x1B, 0x1A, 0x16))
        subtitle.textSize = 13f
        copy.addView(title)
        copy.addView(subtitle)
        addView(copy)

        viewButton.text = context.getString(R.string.update_view)
        viewButton.setTextColor(Color.rgb(0x1B, 0x1A, 0x16))
        viewButton.textSize = 14f
        viewButton.setTypeface(viewButton.typeface, android.graphics.Typeface.BOLD)
        viewButton.gravity = Gravity.CENTER
        viewButton.minHeight = dp(48)
        viewButton.minWidth = dp(56)
        viewButton.isClickable = true
        addView(viewButton)

        closeButton.setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
        closeButton.setColorFilter(Color.rgb(0x1B, 0x1A, 0x16))
        closeButton.background = null
        closeButton.contentDescription = context.getString(R.string.update_close)
        closeButton.minimumWidth = dp(48)
        closeButton.minimumHeight = dp(48)
        addView(closeButton)

        setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val horizontal = event.rawX - downX
                    val vertical = event.rawY - downY
                    if (kotlin.math.abs(horizontal) > dp(48) && kotlin.math.abs(horizontal) > kotlin.math.abs(vertical)) {
                        closeButton.performClick()
                        true
                    } else {
                        false
                    }
                }
                else -> true
            }
        }
    }

    fun show(
        release: UpdateRelease,
        onView: () -> Unit,
        onDismiss: () -> Unit,
        onAutomaticTimeout: () -> Unit,
    ) {
        timeoutRunnable?.let(::removeCallbacks)
        subtitle.text = context.getString(R.string.update_available_version, release.version)
        viewButton.setOnClickListener { onView() }
        closeButton.setOnClickListener { onDismiss(); hide() }
        visibility = VISIBLE
        announceForAccessibility(context.getString(R.string.update_available_version, release.version))
        val timeoutMs = context.getSystemService(AccessibilityManager::class.java)
            ?.getRecommendedTimeoutMillis(
                8_000,
                AccessibilityManager.FLAG_CONTENT_TEXT or AccessibilityManager.FLAG_CONTENT_CONTROLS,
            )
            ?.toLong() ?: 8_000L
        timeoutRunnable = Runnable {
            hide()
            onAutomaticTimeout()
        }.also { postDelayed(it, timeoutMs) }
    }

    fun hide() {
        timeoutRunnable?.let(::removeCallbacks)
        timeoutRunnable = null
        visibility = GONE
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
