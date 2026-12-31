package local.oss.chronicle.features.player

/**
 * Describes which player lifecycle path a playback request took. This is diagnostic state only;
 * it must not be used to choose a different playback path.
 */
enum class PlaybackStartClassification {
    RESUME_EXISTING_PLAYER,
    REPREPARE_EXISTING_PLAYER,
    RECONSTRUCT_PLAYBACK,
    NEW_MEDIA_SELECTION,
}

data class PlaybackStartClassificationInput(
    val playerHasMedia: Boolean,
    val requestedMediaMatchesCurrent: Boolean,
    val playerIsPrepared: Boolean,
    val rebuildsMediaSource: Boolean,
    val restoredFromDurableState: Boolean,
)

fun classifyPlaybackStart(input: PlaybackStartClassificationInput): PlaybackStartClassification =
    when {
        input.playerHasMedia &&
            input.requestedMediaMatchesCurrent &&
            input.playerIsPrepared &&
            !input.rebuildsMediaSource -> PlaybackStartClassification.RESUME_EXISTING_PLAYER
        input.playerHasMedia &&
            input.requestedMediaMatchesCurrent &&
            input.rebuildsMediaSource -> PlaybackStartClassification.REPREPARE_EXISTING_PLAYER
        input.playerHasMedia && !input.requestedMediaMatchesCurrent ->
            PlaybackStartClassification.NEW_MEDIA_SELECTION
        input.restoredFromDurableState || !input.playerHasMedia ->
            PlaybackStartClassification.RECONSTRUCT_PLAYBACK
        else -> PlaybackStartClassification.RECONSTRUCT_PLAYBACK
    }
