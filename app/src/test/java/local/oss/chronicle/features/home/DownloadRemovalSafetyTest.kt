package local.oss.chronicle.features.home

import android.support.v4.media.session.PlaybackStateCompat
import local.oss.chronicle.features.download.DownloadRemovalSafety
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadRemovalSafetyTest {
    @Test
    fun `active selected playback requires stopping before file removal`() {
        assertTrue(
            DownloadRemovalSafety.requiresPlaybackStop(
                selectedBookId = "plex:1",
                currentBookId = "plex:1",
                playbackState = PlaybackStateCompat.STATE_PLAYING,
            ),
        )
    }

    @Test
    fun `different or paused audiobook does not require a playback stop`() {
        assertFalse(
            DownloadRemovalSafety.requiresPlaybackStop(
                selectedBookId = "plex:1",
                currentBookId = "plex:2",
                playbackState = PlaybackStateCompat.STATE_PLAYING,
            ),
        )
        assertFalse(
            DownloadRemovalSafety.requiresPlaybackStop(
                selectedBookId = "plex:1",
                currentBookId = "plex:1",
                playbackState = PlaybackStateCompat.STATE_PAUSED,
            ),
        )
    }
}
