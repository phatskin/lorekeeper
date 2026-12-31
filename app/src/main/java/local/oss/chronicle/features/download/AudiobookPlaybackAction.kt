package local.oss.chronicle.features.download

import android.os.Bundle
import android.support.v4.media.session.PlaybackStateCompat
import local.oss.chronicle.data.model.Audiobook
import local.oss.chronicle.features.player.MediaPlayerService.Companion.ACTIVE_TRACK
import local.oss.chronicle.features.player.MediaPlayerService.Companion.KEY_SEEK_TO_TRACK_WITH_ID
import local.oss.chronicle.features.player.MediaPlayerService.Companion.KEY_START_TIME_TRACK_OFFSET
import local.oss.chronicle.features.player.MediaPlayerService.Companion.USE_SAVED_TRACK_PROGRESS
import local.oss.chronicle.features.player.MediaServiceConnection
import timber.log.Timber

/** Playback actions exposed by the shared audiobook context menu. */
enum class PlaybackMenuAction {
    PLAY,
    PAUSE,
    RESUME_PLAYBACK,
}

object PlaybackMenuActionProjection {
    fun forBook(
        bookId: String,
        selectedBookId: String?,
        playbackState: Int,
    ): PlaybackMenuAction {
        if (bookId != selectedBookId) return PlaybackMenuAction.PLAY
        return when (playbackState) {
            PlaybackStateCompat.STATE_PLAYING,
            PlaybackStateCompat.STATE_BUFFERING,
            -> PlaybackMenuAction.PAUSE
            PlaybackStateCompat.STATE_PAUSED -> PlaybackMenuAction.RESUME_PLAYBACK
            else -> PlaybackMenuAction.PLAY
        }
    }
}

/** Dispatches context-menu playback through Chronicle's existing media controller. */
object PlaybackMenuActionExecutor {
    fun execute(
        audiobook: Audiobook,
        action: PlaybackMenuAction,
        mediaServiceConnection: MediaServiceConnection,
        offlineMode: Boolean,
        onUnavailable: () -> Unit,
    ) {
        if (offlineMode && !audiobook.isCached) {
            Timber.i(
                "[PlaybackInput] MENU_PLAY_BLOCKED reason=OFFLINE_NO_LOCAL_SOURCE " +
                    "mediaId=${audiobook.id.substringAfterLast(':')}",
            )
            onUnavailable()
            return
        }

        val dispatch = {
            val sent = when (action) {
                PlaybackMenuAction.PAUSE -> mediaServiceConnection.sendPause()
                PlaybackMenuAction.RESUME_PLAYBACK -> mediaServiceConnection.sendPlay()
                PlaybackMenuAction.PLAY -> mediaServiceConnection.sendPlayFromMediaId(
                    audiobook.id,
                    Bundle().apply {
                        putLong(KEY_START_TIME_TRACK_OFFSET, USE_SAVED_TRACK_PROGRESS)
                        putString(KEY_SEEK_TO_TRACK_WITH_ID, ACTIVE_TRACK)
                    },
                )
            }
            if (!sent) onUnavailable()
        }

        if (mediaServiceConnection.isControllerReady) {
            dispatch()
        } else {
            Timber.i("[PlaybackInput] MENU_PLAY_DEFERRED reason=MEDIA_CONTROLLER_NOT_READY")
            mediaServiceConnection.connect(
                onConnected = dispatch,
                onFailed = onUnavailable,
            )
        }
    }
}
