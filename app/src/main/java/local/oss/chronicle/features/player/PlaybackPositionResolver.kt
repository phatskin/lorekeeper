package local.oss.chronicle.features.player

import local.oss.chronicle.data.model.Chapter

data class ResolvedPlaybackPosition(
    val positionMs: Long,
    val provenance: ProgressPositionProvenance,
)

/** Resolve a safe current-track position from MediaSession data. */
internal fun resolvePlaybackPosition(
    absoluteTrackPositionMs: Long?,
    absolutePositionPresent: Boolean,
    chapterRelativePositionMs: Long?,
    chapter: Chapter?,
    currentTrackId: String?,
): ResolvedPlaybackPosition? {
    if (absolutePositionPresent) {
        val absolute = absoluteTrackPositionMs ?: return null
        return absolute
            .takeIf { it >= 0L }
            ?.let { ResolvedPlaybackPosition(it, ProgressPositionProvenance.ABSOLUTE_TRACK) }
    }

    if (
        chapter != null &&
        chapter.trackId == currentTrackId &&
        chapter.endTimeOffset > chapter.startTimeOffset &&
        chapterRelativePositionMs != null &&
        chapterRelativePositionMs >= 0L &&
        chapterRelativePositionMs <= chapter.endTimeOffset - chapter.startTimeOffset
    ) {
        val position = chapter.startTimeOffset + chapterRelativePositionMs
        if (position >= chapter.startTimeOffset && position <= chapter.endTimeOffset) {
            ProgressDiagnostics.record(
                event = "POSITION_CONVERSION",
                trackId = currentTrackId,
                positionMs = position,
                reason = "chapter_relative_to_physical_track",
                provenance = ProgressPositionProvenance.CHAPTER_RELATIVE_CONVERSION.name,
            )
            return ResolvedPlaybackPosition(
                positionMs = position,
                provenance = ProgressPositionProvenance.CHAPTER_RELATIVE_CONVERSION,
            )
        }
    }

    return null
}

/** Compatibility helper for callers that only need the physical-track milliseconds. */
internal fun resolveCurrentTrackPosition(
    absoluteTrackPositionMs: Long?,
    chapterRelativePositionMs: Long?,
    chapter: Chapter?,
    currentTrackId: String?,
): Long? =
    resolvePlaybackPosition(
        absoluteTrackPositionMs = absoluteTrackPositionMs,
        absolutePositionPresent = absoluteTrackPositionMs != null,
        chapterRelativePositionMs = chapterRelativePositionMs,
        chapter = chapter,
        currentTrackId = currentTrackId,
    )?.positionMs
