package local.oss.chronicle.features.download

import android.content.Context
import android.view.View
import androidx.appcompat.widget.PopupMenu
import local.oss.chronicle.R
import local.oss.chronicle.data.model.Audiobook

/** Shared audiobook long-press menu used by Home and Library surfaces. */
object AudiobookContextMenu {
    fun show(
        context: Context,
        anchor: View,
        audiobook: Audiobook,
        downloadState: DownloadState?,
        playbackAction: PlaybackMenuAction? = null,
        onPlaybackAction: ((Audiobook, PlaybackMenuAction) -> Unit)? = null,
        onDownloadAction: (Audiobook, DownloadMenuAction) -> Unit,
        onRemoveFromContinueListening: (() -> Unit)? = null,
    ) {
        PopupMenu(context, anchor).apply {
            val playbackItem = playbackAction?.let { action ->
                menu.add(playbackActionLabel(action))
            }
            val downloadItems = DownloadMenuActionProjection.actionsForState(downloadState).associateWith { action ->
                menu.add(downloadActionLabel(action))
            }
            val removeFromContinueItem = onRemoveFromContinueListening?.let {
                menu.add(R.string.remove_from_continue_listening)
            }
            setOnMenuItemClickListener { item ->
                val action = downloadItems.entries.firstOrNull { it.value === item }?.key
                when {
                    item === playbackItem -> {
                        playbackAction?.let { onPlaybackAction?.invoke(audiobook, it) }
                        true
                    }
                    action != null -> {
                        onDownloadAction(audiobook, action)
                        true
                    }
                    item === removeFromContinueItem -> {
                        onRemoveFromContinueListening?.invoke()
                        true
                    }
                    else -> false
                }
            }
            show()
        }
    }

    private fun playbackActionLabel(action: PlaybackMenuAction): Int =
        when (action) {
            PlaybackMenuAction.PLAY -> R.string.play
            PlaybackMenuAction.PAUSE -> R.string.pause
            PlaybackMenuAction.RESUME_PLAYBACK -> R.string.resume_playback
        }

    private fun downloadActionLabel(action: DownloadMenuAction): Int =
        when (action) {
            DownloadMenuAction.DOWNLOAD -> R.string.download_menu_download
            DownloadMenuAction.REMOVE_DOWNLOAD -> R.string.download_menu_remove_download
            DownloadMenuAction.PAUSE_DOWNLOAD -> R.string.download_menu_pause_download
            DownloadMenuAction.RESUME_DOWNLOAD -> R.string.download_menu_resume_download
            DownloadMenuAction.REPAIR_DOWNLOAD -> R.string.download_menu_repair_download
            DownloadMenuAction.CANCEL_DOWNLOAD -> R.string.download_menu_cancel_download
        }
}
