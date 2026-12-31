package local.oss.chronicle.features.player

import android.support.v4.media.session.PlaybackStateCompat
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackInputPolicyTest {
    @Test
    fun `playing or buffering pauses`() {
        assertEquals(
            PlaybackInputDecision.PAUSE,
            PlaybackInputPolicy.decide(true, PlaybackStateCompat.STATE_PLAYING, true),
        )
        assertEquals(
            PlaybackInputDecision.PAUSE,
            PlaybackInputPolicy.decide(true, PlaybackStateCompat.STATE_BUFFERING, true),
        )
    }

    @Test
    fun `paused plays`() {
        assertEquals(
            PlaybackInputDecision.PLAY,
            PlaybackInputPolicy.decide(true, PlaybackStateCompat.STATE_PAUSED, true),
        )
    }

    @Test
    fun `none stopped and error reconstruct logical now playing`() {
        listOf(
            PlaybackStateCompat.STATE_NONE,
            PlaybackStateCompat.STATE_STOPPED,
            PlaybackStateCompat.STATE_ERROR,
        ).forEach { state ->
            assertEquals(
                PlaybackInputDecision.RECONSTRUCT,
                PlaybackInputPolicy.decide(true, state, true),
            )
        }
    }

    @Test
    fun `controller unavailable defers without autoplay`() {
        assertEquals(
            PlaybackInputDecision.DEFER,
            PlaybackInputPolicy.decide(false, PlaybackStateCompat.STATE_NONE, true),
        )
    }

    @Test
    fun `missing logical state blocks explicitly`() {
        assertEquals(
            PlaybackInputDecision.BLOCK,
            PlaybackInputPolicy.decide(true, PlaybackStateCompat.STATE_NONE, false),
        )
    }

    @Test
    fun `missing local source blocks quickly only when network is unavailable`() {
        assertEquals(true, OfflinePlaybackPolicy.shouldBlockMissingLocalSource(false, false))
        assertEquals(false, OfflinePlaybackPolicy.shouldBlockMissingLocalSource(false, true))
        assertEquals(false, OfflinePlaybackPolicy.shouldBlockMissingLocalSource(true, false))
    }

    @Test
    fun `sentinel media id is never considered playable`() {
        assertEquals(false, PlaybackInputPolicy.isPlayableMediaId("no-audiobook-found"))
        assertEquals(false, PlaybackInputPolicy.isPlayableMediaId(""))
        assertEquals(false, PlaybackInputPolicy.isPlayableMediaId(null))
        assertEquals(true, PlaybackInputPolicy.isPlayableMediaId("plex:125637"))
    }
}
