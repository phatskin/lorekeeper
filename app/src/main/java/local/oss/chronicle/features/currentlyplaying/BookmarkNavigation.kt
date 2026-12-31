package local.oss.chronicle.features.currentlyplaying

import local.oss.chronicle.data.model.Bookmark
import local.oss.chronicle.data.model.Chapter
import local.oss.chronicle.data.model.MediaItemTrack

object BookmarkNavigation {
    fun canNavigate(
        bookmark: Bookmark,
        currentBookId: String?,
        tracks: List<MediaItemTrack>,
    ): Boolean = bookmark.bookId == currentBookId && tracks.any { it.id == bookmark.trackId }

    fun chapterTitle(
        bookmark: Bookmark,
        chapters: List<Chapter>,
        tracks: List<MediaItemTrack>,
    ): String =
        chapters.firstOrNull { chapter ->
            chapter.trackId == bookmark.trackId &&
                bookmark.positionMs in chapter.startTimeOffset until chapter.endTimeOffset
        }?.title ?: tracks.firstOrNull { it.id == bookmark.trackId }?.title ?: "Track"
}
