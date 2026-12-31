package local.oss.chronicle.features.player

import android.support.v4.media.session.PlaybackStateCompat
import local.oss.chronicle.data.model.NO_AUDIOBOOK_FOUND_ID

/** The only terminal actions allowed for a user-originated Play tap. */
internal enum class PlaybackInputDecision {
    PAUSE,
    PLAY,
    RECONSTRUCT,
    DEFER,
    BLOCK,
}

internal object PlaybackInputPolicy {
    fun isPlayableMediaId(mediaId: String?): Boolean =
        !mediaId.isNullOrBlank() && mediaId != NO_AUDIOBOOK_FOUND_ID

    fun decide(
        controllerReady: Boolean,
        playbackState: Int,
        hasLogicalNowPlaying: Boolean,
    ): PlaybackInputDecision {
        if (!controllerReady) return PlaybackInputDecision.DEFER
        if (!hasLogicalNowPlaying) return PlaybackInputDecision.BLOCK
        return when (playbackState) {
            PlaybackStateCompat.STATE_BUFFERING,
            PlaybackStateCompat.STATE_PLAYING,
            -> PlaybackInputDecision.PAUSE
            PlaybackStateCompat.STATE_PAUSED -> PlaybackInputDecision.PLAY
            PlaybackStateCompat.STATE_NONE,
            PlaybackStateCompat.STATE_STOPPED,
            PlaybackStateCompat.STATE_ERROR,
            -> PlaybackInputDecision.RECONSTRUCT
            else -> PlaybackInputDecision.RECONSTRUCT
        }
    }
}

internal object OfflinePlaybackPolicy {
    fun shouldBlockMissingLocalSource(
        hasLocalSource: Boolean,
        networkAvailable: Boolean,
    ): Boolean = !hasLocalSource && !networkAvailable
}
