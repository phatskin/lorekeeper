package local.oss.chronicle.features.currentlyplaying

import local.oss.chronicle.features.player.PlaybackAvailability
import local.oss.chronicle.features.player.PlaybackState

/**
 * Read-only state shared by the persistent mini-player and the future full Now Playing surface.
 *
 * This model deliberately contains no repository, Plex, MediaSession, or player objects. It is a
 * deterministic projection of [PlaybackState] and can therefore render restored paused state
 * before a playback service exists.
 */
data class NowPlayingPresentation(
    val hasMedia: Boolean = false,
    val bookId: String? = null,
    val libraryId: String? = null,
    val trackId: String? = null,
    val chapter: ChapterIdentity? = null,
    val artworkUri: String? = null,
    val bookTitle: String = "",
    val chapterTitle: String = "",
    val playbackStatus: PlaybackStatus = PlaybackStatus.UNKNOWN,
    val canPlay: Boolean = false,
    val canPause: Boolean = false,
    val canSeek: Boolean = false,
    val bookTimeline: Timeline = Timeline.NotReady(0L),
    val trackTimeline: Timeline = Timeline.NotReady(0L),
    val chapterTimeline: Timeline = Timeline.NotReady(0L),
    val source: NowPlayingSource = NowPlayingSource.UNKNOWN,
    val localAvailability: LocalAvailability = LocalAvailability.UNKNOWN,
    val playbackSpeed: Float? = null,
) {
    /** The compact mini-player progress uses the book timeline only when it is genuinely ready. */
    val compactProgressFraction: Float?
        get() = (bookTimeline as? Timeline.Ready)?.fraction

    val isPlaying: Boolean
        get() = playbackStatus == PlaybackStatus.PLAYING

    val isPaused: Boolean
        get() = playbackStatus == PlaybackStatus.PAUSED
}

/** Stable identity for a canonical chapter, including boundaries for repeated chapter titles. */
data class ChapterIdentity(
    val bookId: String,
    val trackId: String,
    val id: Long,
    val index: Long,
    val startTimeOffsetMs: Long,
    val endTimeOffsetMs: Long,
)

sealed interface Timeline {
    val positionMs: Long

    /** Position is retained, but no duration or fraction is claimed yet. */
    data class NotReady(override val positionMs: Long) : Timeline

    /** Duration is real and the fraction is safe for a progress indicator. */
    data class Ready(
        override val positionMs: Long,
        val durationMs: Long,
        val fraction: Float,
    ) : Timeline
}

enum class PlaybackStatus {
    PLAYING,
    PAUSED,
    BUFFERING,
    UNAVAILABLE,
    ERROR,
    UNKNOWN,
}

enum class NowPlayingSource {
    LOCAL,
    REMOTE,
    UNAVAILABLE_OFFLINE,
    UNKNOWN,
}

enum class LocalAvailability {
    AVAILABLE_OFFLINE,
    NOT_AVAILABLE_LOCALLY,
    UNKNOWN,
}

/** Explicit mini-player intents; execution remains in the existing activity command boundary. */
sealed interface NowPlayingIntent {
    data object TogglePlayPause : NowPlayingIntent
    data object OpenNowPlaying : NowPlayingIntent
}

/** Pure projection from the controller's durable state into presentation state. */
fun PlaybackState.toNowPlayingPresentation(): NowPlayingPresentation {
    val book = audiobook ?: return NowPlayingPresentation()
    val track = currentTrack ?: return NowPlayingPresentation()

    val unavailable = playbackAvailability == PlaybackAvailability.UNAVAILABLE_OFFLINE
    val error = playbackAvailability == PlaybackAvailability.ERROR
    val source =
        when {
            unavailable -> NowPlayingSource.UNAVAILABLE_OFFLINE
            track.cached -> NowPlayingSource.LOCAL
            else -> NowPlayingSource.REMOTE
        }
    val status =
        when {
            unavailable -> PlaybackStatus.UNAVAILABLE
            error -> PlaybackStatus.ERROR
            isPlaying -> PlaybackStatus.PLAYING
            else -> PlaybackStatus.PAUSED
        }
    val canPlay = !unavailable && !error
    val chapter = currentChapter

    return NowPlayingPresentation(
        hasMedia = true,
        bookId = book.id,
        libraryId = book.libraryId,
        trackId = track.id,
        chapter = chapter?.let {
            ChapterIdentity(
                bookId = it.bookId,
                trackId = it.trackId,
                id = it.id,
                index = it.index,
                startTimeOffsetMs = it.startTimeOffset,
                endTimeOffsetMs = it.endTimeOffset,
            )
        },
        artworkUri = book.thumb.takeIf { it.isNotBlank() },
        bookTitle = book.title,
        chapterTitle = chapter?.title ?: track.title,
        playbackStatus = status,
        canPlay = canPlay,
        canPause = isPlaying && !unavailable && !error,
        canSeek = canPlay && currentTrackDurationMs > 0L,
        bookTimeline = timeline(bookPositionMs, bookDurationMs),
        trackTimeline = timeline(currentTrackPositionMs, currentTrackDurationMs),
        chapterTimeline = timeline(currentChapterPositionMs, currentChapterDurationMs),
        source = source,
        localAvailability =
            when {
                track.cached -> LocalAvailability.AVAILABLE_OFFLINE
                else -> LocalAvailability.NOT_AVAILABLE_LOCALLY
            },
        playbackSpeed = playbackSpeed,
    )
}

private fun timeline(
    positionMs: Long,
    durationMs: Long,
): Timeline {
    val retainedPosition = positionMs.coerceAtLeast(0L)
    if (durationMs <= 0L) {
        return Timeline.NotReady(retainedPosition)
    }
    val safePosition = retainedPosition.coerceIn(0L, durationMs)
    return Timeline.Ready(
        positionMs = safePosition,
        durationMs = durationMs,
        fraction = (safePosition.toDouble() / durationMs.toDouble()).toFloat().coerceIn(0f, 1f),
    )
}
