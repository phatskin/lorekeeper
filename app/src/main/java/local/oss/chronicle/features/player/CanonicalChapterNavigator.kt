package local.oss.chronicle.features.player

import local.oss.chronicle.data.model.Chapter
import local.oss.chronicle.data.model.MediaItemTrack
import local.oss.chronicle.data.model.filterTransitionMarkers
import local.oss.chronicle.data.model.normalizeCanonical

enum class ChapterNavigationDirection {
    NEXT,
    PREVIOUS,
}

data class ChapterNavigationDecision(
    val direction: ChapterNavigationDirection,
    val canonicalChapters: List<Chapter>,
    val currentChapter: Chapter,
    val targetChapter: Chapter,
    val currentOrdinal: Int,
    val targetOrdinal: Int,
    val currentTrackId: String,
    val targetTrackId: String,
    val targetTrackIndex: Int,
    val targetTrackPositionMs: Long,
    val targetBookPositionMs: Long,
    val sameTrack: Boolean,
    val currentChapterPositionMs: Long,
)

/**
 * Pure canonical chapter navigation. Display numbers and Plex chapter indexes are never used as
 * list indexes; the normalized identity/order sequence is the only navigation authority.
 */
object CanonicalChapterNavigator {
    const val PREVIOUS_CHAPTER_THRESHOLD_MS = 5_000L

    fun canonicalSequence(chapters: List<Chapter>): List<Chapter> =
        chapters.normalizeCanonical().chapters.filterTransitionMarkers()

    fun canonicalSequence(
        chapters: List<Chapter>,
        tracks: List<MediaItemTrack>,
    ): List<Chapter> =
        chapters.normalizeCanonical(trackOrder = tracks).chapters.filterTransitionMarkers()

    fun decide(
        chapters: List<Chapter>,
        tracks: List<MediaItemTrack>,
        currentTrackId: String,
        currentTrackPositionMs: Long,
        direction: ChapterNavigationDirection,
        currentChapter: Chapter? = null,
    ): ChapterNavigationDecision? {
        val canonical = canonicalSequence(chapters, tracks)
        if (canonical.isEmpty() || tracks.isEmpty()) return null

        val resolvedCurrent = currentChapter
            ?.let { candidate -> canonical.firstOrNull { sameIdentity(it, candidate) } }
            ?: chapterAt(canonical, currentTrackId, currentTrackPositionMs)
            ?: return null
        val currentOrdinal = canonical.indexOfFirst { sameIdentity(it, resolvedCurrent) }
        if (currentOrdinal < 0) return null

        val currentRelativePosition =
            (currentTrackPositionMs - resolvedCurrent.startTimeOffset).coerceAtLeast(0L)
        val targetOrdinal = when (direction) {
            ChapterNavigationDirection.NEXT -> (currentOrdinal + 1).coerceAtMost(canonical.lastIndex)
            ChapterNavigationDirection.PREVIOUS -> {
                if (currentRelativePosition > PREVIOUS_CHAPTER_THRESHOLD_MS) {
                    currentOrdinal
                } else {
                    (currentOrdinal - 1).coerceAtLeast(0)
                }
            }
        }
        val target = canonical[targetOrdinal]
        val targetTrackIndex = tracks.indexOfFirst { it.id == target.trackId }
        if (targetTrackIndex < 0) return null

        return ChapterNavigationDecision(
            direction = direction,
            canonicalChapters = canonical,
            currentChapter = resolvedCurrent,
            targetChapter = target,
            currentOrdinal = currentOrdinal,
            targetOrdinal = targetOrdinal,
            currentTrackId = currentTrackId,
            targetTrackId = target.trackId,
            targetTrackIndex = targetTrackIndex,
            targetTrackPositionMs = target.startTimeOffset.coerceAtLeast(0L),
            targetBookPositionMs = tracks.take(targetTrackIndex).sumOf { it.duration } +
                target.startTimeOffset.coerceAtLeast(0L),
            sameTrack = currentTrackId == target.trackId,
            currentChapterPositionMs = currentRelativePosition,
        )
    }

    private fun chapterAt(
        chapters: List<Chapter>,
        trackId: String,
        trackPositionMs: Long,
    ): Chapter? {
        val trackChapters = chapters.filter { it.trackId == trackId }
        return trackChapters.firstOrNull {
            trackPositionMs >= it.startTimeOffset && trackPositionMs < it.endTimeOffset
        } ?: trackChapters.lastOrNull { it.startTimeOffset <= trackPositionMs }
    }

    private fun sameIdentity(left: Chapter, right: Chapter): Boolean =
        left.bookId == right.bookId &&
            left.trackId == right.trackId &&
            left.discNumber == right.discNumber &&
            left.index == right.index &&
            left.startTimeOffset == right.startTimeOffset &&
            left.endTimeOffset == right.endTimeOffset
}
