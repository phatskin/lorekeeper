package local.oss.chronicle.features.download

import local.oss.chronicle.data.model.Audiobook
import local.oss.chronicle.data.sources.plex.ICachedFileManager

/** The only primary operation a download affordance may invoke for a canonical state. */
enum class DownloadPrimaryAction {
    START,
    CANCEL,
    RETRY,
    REMOVE,
    NONE,
}

/** Download actions shown by an audiobook's long-press menu. */
enum class DownloadMenuAction {
    DOWNLOAD,
    REMOVE_DOWNLOAD,
    PAUSE_DOWNLOAD,
    RESUME_DOWNLOAD,
    REPAIR_DOWNLOAD,
    CANCEL_DOWNLOAD,
}

/**
 * Keeps presentation/action semantics independent from Android views and cache bookkeeping.
 * In particular, WAITING_NETWORK is recoverable and must never map to CANCEL.
 */
object DownloadActionProjection {
    fun forState(
        state: DownloadState,
        bookCached: Boolean = false,
    ): DownloadPrimaryAction =
        when (state.status) {
            DownloadStatus.NOT_DOWNLOADED,
            DownloadStatus.CANCELLED,
            -> DownloadPrimaryAction.START
            DownloadStatus.QUEUED,
            DownloadStatus.CONNECTING,
            DownloadStatus.DOWNLOADING,
            -> DownloadPrimaryAction.CANCEL
            DownloadStatus.REPAIRING -> DownloadPrimaryAction.CANCEL
            DownloadStatus.PAUSED,
            DownloadStatus.WAITING_NETWORK,
            DownloadStatus.FAILED,
            DownloadStatus.REPAIRABLE,
            -> DownloadPrimaryAction.RETRY
            DownloadStatus.COMPLETED ->
                if (bookCached) DownloadPrimaryAction.REMOVE else DownloadPrimaryAction.NONE
        }
}

/**
 * Projects the authoritative per-book download state into the context-menu action.
 *
 * A missing state is deliberately treated as not downloaded. The menu must not infer completed
 * storage from a stale book flag when the download-state service has no authoritative entry.
 */
object DownloadMenuActionProjection {
    fun actionsForState(state: DownloadState?): List<DownloadMenuAction> =
        when (state?.status) {
            null,
            DownloadStatus.NOT_DOWNLOADED,
            DownloadStatus.CANCELLED,
            -> listOf(DownloadMenuAction.DOWNLOAD)
            DownloadStatus.COMPLETED -> listOf(DownloadMenuAction.REMOVE_DOWNLOAD)
            DownloadStatus.QUEUED,
            DownloadStatus.CONNECTING,
            DownloadStatus.DOWNLOADING,
            DownloadStatus.WAITING_NETWORK,
            -> listOf(DownloadMenuAction.PAUSE_DOWNLOAD, DownloadMenuAction.CANCEL_DOWNLOAD)
            DownloadStatus.PAUSED -> listOf(DownloadMenuAction.RESUME_DOWNLOAD, DownloadMenuAction.CANCEL_DOWNLOAD)
            DownloadStatus.FAILED,
            DownloadStatus.REPAIRABLE,
            -> listOf(DownloadMenuAction.REPAIR_DOWNLOAD, DownloadMenuAction.CANCEL_DOWNLOAD)
            DownloadStatus.REPAIRING -> listOf(DownloadMenuAction.CANCEL_DOWNLOAD)
        }

    /** Compatibility projection for single-action affordances. */
    fun forState(state: DownloadState?): DownloadMenuAction? = actionsForState(state).firstOrNull()
}

object DownloadMenuActionExecutor {
    fun execute(
        manager: ICachedFileManager,
        audiobook: Audiobook,
        action: DownloadMenuAction,
    ) {
        when (action) {
            DownloadMenuAction.DOWNLOAD -> manager.downloadTracks(audiobook.id, audiobook.title)
            DownloadMenuAction.PAUSE_DOWNLOAD -> manager.pauseGroup(audiobook.id)
            DownloadMenuAction.RESUME_DOWNLOAD -> manager.resumeGroup(audiobook.id)
            DownloadMenuAction.REPAIR_DOWNLOAD -> manager.retryDownload(audiobook.id, audiobook.title)
            DownloadMenuAction.REMOVE_DOWNLOAD -> Unit
            DownloadMenuAction.CANCEL_DOWNLOAD -> manager.cancelGroup(audiobook.id)
        }
    }
}
