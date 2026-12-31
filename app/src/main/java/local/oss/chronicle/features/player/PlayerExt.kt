package local.oss.chronicle.features.player

import android.view.Gravity
import android.widget.Toast
import androidx.media3.common.Player
import local.oss.chronicle.R
import local.oss.chronicle.application.Injector
import local.oss.chronicle.application.MILLIS_PER_SECOND
import local.oss.chronicle.features.currentlyplaying.CurrentlyPlaying
import timber.log.Timber
import kotlin.math.abs

/**
 * Seek in the play queue by an offset of [durationMillis]. Positive [duration] seeks forwards,
 * negative [duration] seeks backwards
 */
fun Player.seekRelative(
    trackListStateManager: TrackListStateManager,
    durationMillis: Long,
) {
    // if seeking within the current track, no need to calculate seek
    if (durationMillis > 0 && (duration - currentPosition) > durationMillis) {
        Timber.i(
            "Seeking forwards within window: pos = $currentPosition, window duration = $duration, seek= $durationMillis",
        )
        seekTo(currentPosition + durationMillis)
    } else if (durationMillis < 0 && currentPosition > abs(durationMillis)) {
        Timber.i(
            "Seeking backwards within window: pos = $currentPosition, duration = $durationMillis",
        )
        seekTo(currentPosition + durationMillis)
    } else {
        // Defense-in-depth: guard against empty track list
        if (trackListStateManager.trackList.isEmpty()) {
            Timber.w("seekRelative called with empty track list, ignoring seek")
            return
        }

        Timber.i("Seeking via trackliststatemanager")
        trackListStateManager.updatePositionBlocking(currentMediaItemIndex, currentPosition)
        trackListStateManager.seekByRelativeBlocking(durationMillis)
        seekTo(trackListStateManager.currentTrackIndex, trackListStateManager.currentTrackProgress)
    }
}

/** Skip to next chapter */
fun Player.skipToNext(
    trackListStateManager: TrackListStateManager,
    currentlyPlaying: CurrentlyPlaying,
    progressUpdater: ProgressUpdater,
) {
    navigateToChapter(
        trackListStateManager = trackListStateManager,
        currentlyPlaying = currentlyPlaying,
        progressUpdater = progressUpdater,
        direction = ChapterNavigationDirection.NEXT,
    ) ?: run {
        val toast =
            Toast.makeText(
                Injector.get().applicationContext(),
                R.string.skip_forwards_reached_last_chapter,
                Toast.LENGTH_LONG,
            )
        toast.setGravity(Gravity.BOTTOM, 0, 200)
        toast.show()
    }
}

/** Skip to previous chapter */
fun Player.skipToPrevious(
    trackListStateManager: TrackListStateManager,
    currentlyPlaying: CurrentlyPlaying,
    progressUpdater: ProgressUpdater,
) {
    navigateToChapter(
        trackListStateManager = trackListStateManager,
        currentlyPlaying = currentlyPlaying,
        progressUpdater = progressUpdater,
        direction = ChapterNavigationDirection.PREVIOUS,
    )
}

private fun Player.navigateToChapter(
    trackListStateManager: TrackListStateManager,
    currentlyPlaying: CurrentlyPlaying,
    progressUpdater: ProgressUpdater,
    direction: ChapterNavigationDirection,
): ChapterNavigationDecision? {
    val tracks = trackListStateManager.trackList
    val currentTrack = tracks.getOrNull(currentMediaItemIndex) ?: currentlyPlaying.track.value
    val playerPositionMs = if (currentTrack.id == currentlyPlaying.track.value.id) {
        this.currentPosition
    } else {
        currentlyPlaying.track.value.progress
    }
    Timber.i("[ChapterNav] COMMAND direction=$direction")
    Timber.i(
            "[ChapterNav] CURRENT track=${currentTrack.id.substringAfterLast(':')} " +
                "positionMs=$playerPositionMs chapter=${currentlyPlaying.chapter.value.title} " +
                "chapterPositionMs=${(playerPositionMs - currentlyPlaying.chapter.value.startTimeOffset).coerceAtLeast(0L)} " +
                "source=${if (currentTrack.cached) "LocalFile" else "RemoteUrl"}",
    )
    val decision = CanonicalChapterNavigator.decide(
        chapters = currentlyPlaying.book.value.chapters,
        tracks = tracks,
        currentTrackId = currentTrack.id,
        currentTrackPositionMs = playerPositionMs,
        direction = direction,
        currentChapter = currentlyPlaying.chapter.value,
    ) ?: run {
        Timber.w("[ChapterNav] DECISION direction=$direction target=NONE")
        return null
    }
    Timber.i(
        "[ChapterNav] DECISION direction=$direction currentOrdinal=${decision.currentOrdinal} " +
            "targetOrdinal=${decision.targetOrdinal} target=${decision.targetChapter.title} " +
            "sameTrack=${decision.sameTrack} playerState=${if (isPlaying) "PLAYING" else "PAUSED"}",
    )
    ChapterTimelineDiagnostics.navigationDecision(
        bookId = currentlyPlaying.book.value.id,
        action = direction.name,
        currentPositionMs = playerPositionMs,
        decision = decision,
    )
    seekTo(decision.targetTrackIndex, decision.targetTrackPositionMs)
    Timber.i(
        "[ChapterNav] SEEK targetTrack=${decision.targetTrackId.substringAfterLast(':')} " +
            "targetPositionMs=${decision.targetTrackPositionMs} sameTrack=${decision.sameTrack} " +
            "source=${if (tracks.getOrNull(decision.targetTrackIndex)?.cached == true) "LocalFile" else "RemoteUrl"}",
    )
    progressUpdater.updateProgress(
        trackId = decision.targetTrackId,
        playbackState = if (isPlaying) MediaPlayerService.PLEX_STATE_PLAYING else MediaPlayerService.PLEX_STATE_PAUSED,
        progress = decision.targetTrackPositionMs,
        forceNetworkUpdate = true,
        positionProvenance = ProgressPositionProvenance.EXPLICIT_USER_NAVIGATION,
        writeReason = ProgressWriteReason.USER_NAVIGATION,
    )
    Timber.i("[ChapterNav] COMPLETE target=${decision.targetChapter.title}")
    return decision
}
