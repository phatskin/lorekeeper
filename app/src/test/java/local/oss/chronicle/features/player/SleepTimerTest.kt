package local.oss.chronicle.features.player

import android.app.Service
import android.media.ToneGenerator
import android.support.v4.media.session.MediaControllerCompat
import android.support.v4.media.session.MediaControllerCompat.TransportControls
import android.support.v4.media.session.PlaybackStateCompat
import android.hardware.SensorManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import local.oss.chronicle.data.local.PrefsRepo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class SleepTimerTest {
    private lateinit var service: Service
    private lateinit var broadcaster: RecordingSleepTimerBroadcaster
    private lateinit var mediaController: MediaControllerCompat
    private lateinit var controls: TransportControls
    private lateinit var prefsRepo: PrefsRepo
    private lateinit var timer: SimpleSleepTimer
    private var nowMs = 0L

    @Before
    fun setUp() {
        service = mockk(relaxed = true)
        broadcaster = RecordingSleepTimerBroadcaster()
        mediaController = mockk(relaxed = true)
        controls = mockk(relaxed = true)
        prefsRepo = mockk(relaxed = true)
        every { prefsRepo.shakeToSnooze } returns false
        every { mediaController.transportControls } returns controls
        every { mediaController.playbackState } returns PlaybackStateCompat.Builder()
            .setState(PlaybackStateCompat.STATE_PLAYING, 0L, 1.0f)
            .build()

        timer = SimpleSleepTimer(
            service = service,
            broadcastManager = broadcaster,
            mediaController = mediaController,
            sensorManager = mockk<SensorManager>(relaxed = true),
            toneGenerator = mockk<ToneGenerator>(relaxed = true),
            prefsRepo = prefsRepo,
            clock = SleepTimerClock { nowMs },
        )
    }

    @Test
    fun `countdown uses monotonic elapsed time and is independent of player position`() {
        timer.handleAction(SleepTimer.SleepTimerAction.BEGIN, 10_000L)

        nowMs = 3_000L
        timer.start(false)

        assertEquals(10_000L, broadcaster.events[0].durationMillis)
        assertEquals(7_000L, broadcaster.events.last().durationMillis)
    }

    @Test
    fun `user pause emits one decision and maintain freezes remaining time`() {
        timer.handleAction(SleepTimer.SleepTimerAction.BEGIN, 60_000L)
        nowMs = 5_000L

        timer.onUserPaused()
        timer.onUserPaused()

        val decisions = broadcaster.events.filter {
            it.action == SleepTimer.SleepTimerAction.PAUSE_DECISION_REQUIRED
        }
        assertEquals(1, decisions.size)
        assertEquals(55_000L, decisions.single().durationMillis)

        timer.handleAction(SleepTimer.SleepTimerAction.PAUSE_MAINTAIN, 0L)
        nowMs = 30_000L
        timer.start(false)
        assertEquals(55_000L, broadcaster.events.last().durationMillis)

        timer.onPlaybackResumed()
        nowMs = 35_000L
        timer.start(false)
        assertEquals(50_000L, broadcaster.events.last().durationMillis)
    }

    @Test
    fun `expiry pauses once and does not request a pause decision`() {
        timer.handleAction(SleepTimer.SleepTimerAction.BEGIN, 1_000L)
        nowMs = 1_000L
        timer.start(false)

        verify(exactly = 1) { controls.pause() }
        assertFalse(broadcaster.events.any {
            it.action == SleepTimer.SleepTimerAction.PAUSE_DECISION_REQUIRED
        })
        assertEquals(0L, broadcaster.events.last().durationMillis)
    }

    private class RecordingSleepTimerBroadcaster : SleepTimer.SleepTimerBroadcaster {
        data class Event(
            val action: SleepTimer.SleepTimerAction,
            val durationMillis: Long,
        )

        val events = mutableListOf<Event>()

        override fun broadcastUpdate(
            sleepTimerAction: SleepTimer.SleepTimerAction,
            durationMillis: Long,
        ) {
            events += Event(sleepTimerAction, durationMillis)
        }
    }
}
