package local.oss.chronicle.views

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import android.provider.Settings
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.view.isVisible

/**
 * Thin indeterminate activity chrome for foreground work.
 *
 * The shader is a repeating diagonal rainbow stripe pattern. Only its matrix translates during
 * animation, so frames do not allocate bitmaps or new gradient objects.
 */
class RainbowActivityBar
    @JvmOverloads
    constructor(
        context: Context,
        attrs: AttributeSet? = null,
        defStyleAttr: Int = 0,
    ) : View(context, attrs, defStyleAttr) {
        companion object {
            private const val ANIMATION_DURATION_MS = 1_200L
            private const val STRIPE_WIDTH_DP = 8f
            private const val COLOR_COUNT = 6
            private val RAINBOW_COLORS =
                intArrayOf(
                    // red
                    0xFFF44336.toInt(),
                    // orange
                    0xFFFF9800.toInt(),
                    // yellow
                    0xFFFFD740.toInt(),
                    // green
                    0xFF4CAF50.toInt(),
                    // blue
                    0xFF2196F3.toInt(),
                    // violet
                    0xFF7E57C2.toInt(),
                )
        }

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val shaderMatrix = Matrix()
        private var rainbowShader: LinearGradient? = null
        private var stripePeriodPx = 0f
        private var translationPx = 0f
        private var activityActive = false
        private var animator: ValueAnimator? = null

        init {
            contentDescription = "Loading"
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
            visibility = GONE
        }

        /** Shows or hides the foreground activity state represented by this bar. */
        fun setActivityActive(active: Boolean) {
            activityActive = active
            isVisible = active
            if (active) {
                startAnimationIfAllowed()
            } else {
                stopAnimation()
            }
            invalidate()
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (activityActive && visibility == VISIBLE) startAnimationIfAllowed()
        }

        override fun onDetachedFromWindow() {
            stopAnimation()
            super.onDetachedFromWindow()
        }

        override fun onVisibilityChanged(
            changedView: View,
            visibility: Int,
        ) {
            super.onVisibilityChanged(changedView, visibility)
            if (changedView === this) {
                if (isVisible && activityActive) {
                    startAnimationIfAllowed()
                } else {
                    stopAnimation()
                }
            }
        }

        override fun onWindowVisibilityChanged(visibility: Int) {
            super.onWindowVisibilityChanged(visibility)
            if (visibility == VISIBLE && activityActive && isVisible) {
                startAnimationIfAllowed()
            } else {
                stopAnimation()
            }
        }

        override fun onSizeChanged(
            width: Int,
            height: Int,
            oldWidth: Int,
            oldHeight: Int,
        ) {
            super.onSizeChanged(width, height, oldWidth, oldHeight)
            val density = resources.displayMetrics.density
            stripePeriodPx = STRIPE_WIDTH_DP * density * COLOR_COUNT
            rainbowShader = null
            if (activityActive && visibility == VISIBLE) startAnimationIfAllowed()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (width == 0 || height == 0) return
            if (rainbowShader == null) {
                rainbowShader = createRainbowShader(height.toFloat())
            }
            val shader = rainbowShader ?: return
            shaderMatrix.setTranslate(translationPx, 0f)
            shader.setLocalMatrix(shaderMatrix)
            paint.shader = shader
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
        }

        private fun createRainbowShader(heightPx: Float): LinearGradient {
            val stripeWidth = stripePeriodPx / COLOR_COUNT
            val colors = IntArray(COLOR_COUNT * 2)
            val positions = FloatArray(COLOR_COUNT * 2)
            for (index in 0 until COLOR_COUNT) {
                val start = index * 2
                colors[start] = RAINBOW_COLORS[index]
                colors[start + 1] = RAINBOW_COLORS[index]
                positions[start] = index * stripeWidth / stripePeriodPx
                positions[start + 1] = (index + 1) * stripeWidth / stripePeriodPx
            }
            return LinearGradient(
                -stripeWidth,
                heightPx,
                stripePeriodPx - stripeWidth,
                0f,
                colors,
                positions,
                Shader.TileMode.REPEAT,
            )
        }

        private fun startAnimationIfAllowed() {
            if (!isAttachedToWindow || !animationsEnabled()) return
            if (animator?.isRunning == true) return
            if (stripePeriodPx <= 0f) return

            animator =
                ValueAnimator.ofFloat(0f, stripePeriodPx).apply {
                    duration = ANIMATION_DURATION_MS
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = LinearInterpolator()
                    addUpdateListener {
                        translationPx = it.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
        }

        private fun stopAnimation() {
            animator?.cancel()
            animator = null
            translationPx = 0f
        }

        private fun animationsEnabled(): Boolean {
            val durationScale =
                Settings.Global.getFloat(
                    context.contentResolver,
                    Settings.Global.ANIMATOR_DURATION_SCALE,
                    1f,
                )
            return durationScale > 0f
        }

        internal fun isAnimationRunningForTest(): Boolean = animator?.isRunning == true

        internal fun isActivityActiveForTest(): Boolean = activityActive
    }
