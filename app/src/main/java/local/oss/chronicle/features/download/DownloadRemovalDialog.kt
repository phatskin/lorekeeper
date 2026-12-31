package local.oss.chronicle.features.download

import android.content.Context
import android.widget.Toast
import android.widget.Toast.LENGTH_SHORT
import android.support.v4.media.session.PlaybackStateCompat
import local.oss.chronicle.R
import local.oss.chronicle.data.model.Audiobook
import local.oss.chronicle.features.currentlyplaying.CurrentlyPlaying
import local.oss.chronicle.features.player.MediaServiceConnection
import local.oss.chronicle.views.ChronicleModalDialog
import java.util.concurrent.atomic.AtomicBoolean

/** Confirmation and playback-safety gate shared by every audiobook surface. */
object DownloadRemovalDialog {
    fun show(
        context: Context,
        audiobook: Audiobook,
        currentlyPlaying: CurrentlyPlaying,
        mediaServiceConnection: MediaServiceConnection,
        onConfirmed: () -> Unit,
    ): android.app.Dialog {
        val confirmation = DownloadRemovalConfirmation(onConfirmed)
        return ChronicleModalDialog.show(
            context = context,
            title = context.getString(R.string.remove_download_title),
            message = context.getString(R.string.remove_download_message),
            positiveText = context.getString(R.string.download_menu_remove_download),
            negativeText = context.getString(R.string.cancel),
            destructive = true,
        ) { dialog ->
            if (confirmation.isConfirmed) return@show
            if (!stopActivePlaybackIfNeeded(context, audiobook.id, currentlyPlaying, mediaServiceConnection)) return@show
            if (!confirmation.confirm()) return@show
            dialog.dismiss()
            confirmation.dispatch()
        }
    }

    private fun stopActivePlaybackIfNeeded(
        context: Context,
        bookId: String,
        currentlyPlaying: CurrentlyPlaying,
        mediaServiceConnection: MediaServiceConnection,
    ): Boolean {
        val currentBookId = currentlyPlaying.currentBook()?.id
        val playbackState = mediaServiceConnection.playbackState.value?.state
        if (!DownloadRemovalSafety.requiresPlaybackStop(bookId, currentBookId, playbackState)) {
            return true
        }

        val controls = mediaServiceConnection.transportControls
        if (!mediaServiceConnection.isControllerReady || controls == null) {
            Toast.makeText(
                context,
                R.string.remove_download_playback_unavailable,
                LENGTH_SHORT,
            ).show()
            return false
        }
        controls.stop()
        return true
    }
}

/** Ensures a destructive confirmation can dispatch its removal callback only once. */
internal class DownloadRemovalConfirmation(
    private val onConfirmed: () -> Unit,
) {
    private val confirmed = AtomicBoolean(false)

    val isConfirmed: Boolean
        get() = confirmed.get()

    fun confirm(): Boolean = confirmed.compareAndSet(false, true)

    fun dispatch() {
        onConfirmed()
    }
}

internal object DownloadRemovalSafety {
    fun requiresPlaybackStop(
        selectedBookId: String,
        currentBookId: String?,
        playbackState: Int?,
    ): Boolean {
        if (selectedBookId != currentBookId) return false
        return playbackState == PlaybackStateCompat.STATE_PLAYING ||
            playbackState == PlaybackStateCompat.STATE_BUFFERING
    }
}
