package local.oss.chronicle.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.util.AttributeSet
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.core.graphics.withClip
import local.oss.chronicle.features.download.DownloadState

/**
 * Displays a cover as a desaturated base with the original artwork revealed from left to right.
 *
 * The two child images are intentionally identical and are loaded by the existing Fresco binding
 * adapter. Progress changes only update the clip performed during drawing; they do not reload or
 * allocate image content.
 */
class DownloadProgressFillView
    @JvmOverloads
    constructor(
        context: Context,
        attrs: AttributeSet? = null,
    ) : FrameLayout(context, attrs) {
        private val grayscaleFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
        private var downloadState: DownloadState? = null

        init {
            visibility = VISIBLE
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            clipChildren = true
            clipToPadding = true
        }

        override fun onFinishInflate() {
            super.onFinishInflate()
            (getChildAt(BASE_LAYER_INDEX) as? ImageView)?.colorFilter = grayscaleFilter
        }

        fun setDownloadState(state: DownloadState?) {
            if (downloadState == state) return
            downloadState = state
            contentDescription = state?.takeIf { DownloadCoverProgress.isProgressVisible(it) }?.let {
                "${it.displayLabel}."
            }
            invalidate()
        }

        override fun dispatchDraw(canvas: Canvas) {
            if (childCount < 2) {
                super.dispatchDraw(canvas)
                return
            }

            val fraction = DownloadCoverProgress.fraction(downloadState)
            drawChild(canvas, getChildAt(BASE_LAYER_INDEX), drawingTime)

            if (fraction <= 0f) return
            if (fraction >= 1f) {
                drawChild(canvas, getChildAt(COLOUR_LAYER_INDEX), drawingTime)
                return
            }

            canvas.withClip(0f, 0f, width * fraction, height.toFloat()) {
                drawChild(this, getChildAt(COLOUR_LAYER_INDEX), drawingTime)
            }
        }

        private companion object {
            const val BASE_LAYER_INDEX = 0
            const val COLOUR_LAYER_INDEX = 1
        }
    }
