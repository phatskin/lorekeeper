package local.oss.chronicle.features.player

import android.app.Service
import android.hardware.SensorManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.support.v4.media.session.MediaControllerCompat
import android.widget.Toast
import com.squareup.seismic.ShakeDetector
import local.oss.chronicle.R
import local.oss.chronicle.data.local.PrefsRepo
import local.oss.chronicle.features.feedback.FeedbackDiagnosticsRegistry
import local.oss.chronicle.features.player.SleepTimer.SleepTimerAction.*
import local.oss.chronicle.util.showToast
import local.oss.chronicle.views.BottomSheetChooser
import timber.log.Timber
import javax.inject.Inject

/** A duration countdown which pauses playback when the remaining wall-clock time expires. */
interface SleepTimer {
    fun cancel()

    fun start(justStarting: Boolean = false)

    fun update(timeRemaining: Long)

    fun extend(extensionDurationMS: Long)

    /** Called only for an intentional user pause delivered by the media-session callback. */
    fun onUserPaused()

    /** Called when playback resumes after a pause or an external interruption. */
    fun onPlaybackResumed()

    fun handleAction(
        action: SleepTimerAction,
        durationMillis: Long,
    )

    companion object {
        /** UI-to-service command broadcasts. */
        const val ACTION_SLEEP_TIMER_CHANGE = "action sleep timer change"
        /** Service-to-UI state broadcasts. */
        const val ACTION_SLEEP_TIMER_STATE = "action sleep timer state"
        const val ARG_SLEEP_TIMER_ACTION = "arg sleep timer action"
        const val ARG_SLEEP_TIMER_DURATION_MILLIS = "sleep_timer_duration"
    }

    enum class SleepTimerAction {
        BEGIN,
        EXTEND,
        CANCEL,
        UPDATE,
        PAUSE_DECISION_REQUIRED,
        PAUSE_MAINTAIN,
        PAUSE_CANCEL,
        QUERY,
    }

    interface SleepTimerBroadcaster {
        fun broadcastUpdate(
            sleepTimerAction: SleepTimerAction,
            durationMillis: Long = 0L,
        )
    }
}

fun interface SleepTimerClock {
    fun elapsedRealtime(): Long
}

class SimpleSleepTimer
    @Inject
    constructor(
        private val service: Service,
        private val broadcastManager: SleepTimer.SleepTimerBroadcaster,
        private val mediaController: MediaControllerCompat,
        private val sensorManager: SensorManager,
        private val toneGenerator: ToneGenerator,
        private val prefsRepo: PrefsRepo,
        private val clock: SleepTimerClock,
    ) : SleepTimer {
        private val sleepTimerUpdateFrequencyMs = 1000L
        private var sleepTimeRemaining = 0L
        private val sleepTimerHandler = Handler(Looper.getMainLooper())
        private val updateSleepTimerAction = { tick() }
        private var isActive: Boolean = false
        private var userPaused: Boolean = false
        private var pauseDecisionPending: Boolean = false
        private var lastElapsedRealtimeMs: Long? = null
        private val shakeToSnoozeDurationMs = 5 * 60 * 1000L
        private val shakeOccurredSoundDurationMs = 150
        private val shakeDetector =
            ShakeDetector(
                ShakeDetector.Listener {
                    Timber.i("Shake detected. Extending")
                    if (prefsRepo.shakeToSnooze) {
                        extend(shakeToSnoozeDurationMs)
                        toneGenerator.startTone(
                            ToneGenerator.TONE_CDMA_PIP,
                            shakeOccurredSoundDurationMs,
                        )
                        showToast(
                            service,
                            BottomSheetChooser.FormattableString.from(
                                R.string.sleep_timer_extended_message,
                            ),
                            Toast.LENGTH_SHORT,
                        )
                    }
                },
            )

        override fun handleAction(
            action: SleepTimer.SleepTimerAction,
            durationMillis: Long,
        ) {
            if (action != SleepTimer.SleepTimerAction.UPDATE && action != SleepTimer.SleepTimerAction.QUERY) {
                FeedbackDiagnosticsRegistry.record(
                    "SLEEP_TIMER",
                    action.name,
                    mapOf("duration_bucket_minutes" to (durationMillis / 60_000L).toString()),
                )
            }
            when (action) {
                UPDATE -> update(durationMillis)
                EXTEND -> extend(durationMillis)
                CANCEL, PAUSE_CANCEL -> cancel()
                BEGIN -> {
                    update(durationMillis)
                    start(true)
                }
                PAUSE_MAINTAIN -> maintainAfterPause()
                QUERY -> publishCurrentState()
                PAUSE_DECISION_REQUIRED -> Unit
            }
        }

        override fun cancel() {
            clearState("cancelled", broadcast = true)
        }

        override fun start(justStarting: Boolean) {
            if (isActive && justStarting) return
            if (justStarting) {
                isActive = true
                userPaused = false
                pauseDecisionPending = false
                lastElapsedRealtimeMs = clock.elapsedRealtime()
                shakeDetector.start(sensorManager, SensorManager.SENSOR_DELAY_GAME)
            }
            tick()
        }

        override fun update(timeRemaining: Long) {
            sleepTimeRemaining = timeRemaining.coerceAtLeast(0L)
            lastElapsedRealtimeMs = clock.elapsedRealtime()
        }

        override fun extend(extensionDurationMS: Long) {
            if (!isActive) return
            tick()
            sleepTimeRemaining = (sleepTimeRemaining + extensionDurationMS).coerceAtLeast(0L)
            lastElapsedRealtimeMs = clock.elapsedRealtime()
            publishCurrentState()
            scheduleNextTick()
        }

        override fun onUserPaused() {
            if (!isActive || sleepTimeRemaining <= 0L || pauseDecisionPending) return
            tick()
            if (!isActive) return
            userPaused = true
            pauseDecisionPending = true
            lastElapsedRealtimeMs = clock.elapsedRealtime()
            sleepTimerHandler.removeCallbacksAndMessages(null)
            Timber.i("[SleepTimer] USER_PAUSE_DECISION_REQUIRED remainingMs=$sleepTimeRemaining")
            broadcastManager.broadcastUpdate(PAUSE_DECISION_REQUIRED, sleepTimeRemaining)
        }

        override fun onPlaybackResumed() {
            if (!isActive) return
            if (pauseDecisionPending) {
                // Safe default if playback resumes before the UI can present a decision.
                pauseDecisionPending = false
                Timber.i("[SleepTimer] PAUSE_DECISION_DEFAULTED reason=PLAYBACK_RESUMED")
            }
            userPaused = false
            lastElapsedRealtimeMs = clock.elapsedRealtime()
            publishCurrentState()
            scheduleNextTick()
        }

        private fun maintainAfterPause() {
            if (!isActive) return
            pauseDecisionPending = false
            userPaused = true
            lastElapsedRealtimeMs = clock.elapsedRealtime()
            sleepTimerHandler.removeCallbacksAndMessages(null)
            Timber.i("[SleepTimer] USER_PAUSE_DECISION choice=MAINTAIN remainingMs=$sleepTimeRemaining")
            publishCurrentState()
        }

        private fun tick() {
            if (!isActive) return
            val now = clock.elapsedRealtime()
            val previous = lastElapsedRealtimeMs ?: now
            if (!userPaused && mediaController.playbackState?.isPlaying == true) {
                sleepTimeRemaining -= (now - previous).coerceAtLeast(0L)
            }
            lastElapsedRealtimeMs = now
            Timber.d("[SleepTimer] TICK remainingMs=${sleepTimeRemaining.coerceAtLeast(0L)} paused=$userPaused")
            if (sleepTimeRemaining > 0L) {
                if (!userPaused) {
                    publishCurrentState()
                    scheduleNextTick()
                }
            } else {
                expire()
            }
        }

        private fun scheduleNextTick() {
            sleepTimerHandler.removeCallbacks(updateSleepTimerAction)
            sleepTimerHandler.postDelayed(updateSleepTimerAction, sleepTimerUpdateFrequencyMs)
        }

        private fun expire() {
            Timber.i("[SleepTimer] EXPIRED")
            clearState("expired", broadcast = true)
            // Clear state before pausing so the resulting onPause callback cannot open the dialog.
            mediaController.transportControls.pause()
        }

        private fun clearState(
            reason: String,
            broadcast: Boolean,
        ) {
            Timber.i("[SleepTimer] CLEARED reason=$reason")
            shakeDetector.stop()
            sleepTimerHandler.removeCallbacksAndMessages(null)
            isActive = false
            userPaused = false
            pauseDecisionPending = false
            lastElapsedRealtimeMs = null
            sleepTimeRemaining = 0L
            if (broadcast) broadcastManager.broadcastUpdate(CANCEL, 0L)
        }

        private fun publishCurrentState() {
            val action = if (pauseDecisionPending) PAUSE_DECISION_REQUIRED else UPDATE
            broadcastManager.broadcastUpdate(action, sleepTimeRemaining.coerceAtLeast(0L))
        }
    }
