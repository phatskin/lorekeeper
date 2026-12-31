package local.oss.chronicle.features.download

import android.support.v4.media.session.PlaybackStateCompat
import org.junit.Assert.assertEquals
import org.junit.Test

class AudiobookPlaybackActionTest {
    @Test
    fun `different audiobook exposes Play`() {
        assertEquals(
            PlaybackMenuAction.PLAY,
            PlaybackMenuActionProjection.forBook(
                bookId = "plex:other",
                selectedBookId = "plex:current",
                playbackState = PlaybackStateCompat.STATE_PLAYING,
            ),
        )
    }

    @Test
    fun `selected playing audiobook exposes Pause`() {
        assertEquals(
            PlaybackMenuAction.PAUSE,
            PlaybackMenuActionProjection.forBook(
                bookId = "plex:current",
                selectedBookId = "plex:current",
                playbackState = PlaybackStateCompat.STATE_BUFFERING,
            ),
        )
    }

    @Test
    fun `selected paused audiobook exposes Resume Playback`() {
        assertEquals(
            PlaybackMenuAction.RESUME_PLAYBACK,
            PlaybackMenuActionProjection.forBook(
                bookId = "plex:current",
                selectedBookId = "plex:current",
                playbackState = PlaybackStateCompat.STATE_PAUSED,
            ),
        )
    }

    @Test
    fun `stopped selected audiobook reconstructs with Play`() {
        assertEquals(
            PlaybackMenuAction.PLAY,
            PlaybackMenuActionProjection.forBook(
                bookId = "plex:current",
                selectedBookId = "plex:current",
                playbackState = PlaybackStateCompat.STATE_STOPPED,
            ),
        )
    }
}
