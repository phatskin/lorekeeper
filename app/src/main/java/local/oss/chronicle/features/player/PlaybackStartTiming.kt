package local.oss.chronicle.features.player

import android.os.SystemClock
import timber.log.Timber

/** Safe, monotonic startup milestones for one playback request. */
class PlaybackStartTiming(
    private val requestId: Long,
    private val nowElapsedMs: () -> Long = SystemClock::elapsedRealtime,
    private val sink: (String) -> Unit = { Timber.i(it) },
) {
    private val startedAt = nowElapsedMs()
    private var source = "PENDING"
    private var trackId = "unknown"
    private val emitted = mutableSetOf<String>()

    fun request(
        source: String,
        trackId: String,
    ) {
        this.source = source
        this.trackId = safeTrackId(trackId)
        emit("REQUEST source=$source track=${this.trackId}")
    }

    fun mark(event: String, detail: String? = null) {
        emit(event + (detail?.takeIf { it.isNotBlank() }?.let { " $it" } ?: ""))
    }

    fun sourceResolved() = emit(if (source == "LOCAL") "LOCAL_RESOLVED" else "REMOTE_RESOLVED")

    fun positionReady() = emit("POSITION_READY")

    fun positionAuthoritySelected(
        persistedAbsoluteBookPositionMs: Long?,
        selectedTrackId: String,
        selectedTrackIndex: Int,
        calculatedTrackRelativePositionMs: Long,
        canonicalChapterId: Long?,
        canonicalChapterIndex: Long?,
        calculatedChapterRelativePositionMs: Long?,
        authority: String,
    ) = emitPosition(
        event = "POSITION_AUTHORITY_SELECTED",
        persistedAbsoluteBookPositionMs = persistedAbsoluteBookPositionMs,
        selectedTrackId = selectedTrackId,
        selectedTrackIndex = selectedTrackIndex,
        calculatedTrackRelativePositionMs = calculatedTrackRelativePositionMs,
        canonicalChapterId = canonicalChapterId,
        canonicalChapterIndex = canonicalChapterIndex,
        calculatedChapterRelativePositionMs = calculatedChapterRelativePositionMs,
        authority = authority,
    )

    fun positionApplyRequest(
        persistedAbsoluteBookPositionMs: Long?,
        selectedTrackId: String,
        selectedTrackIndex: Int,
        calculatedTrackRelativePositionMs: Long,
        canonicalChapterId: Long?,
        canonicalChapterIndex: Long?,
        calculatedChapterRelativePositionMs: Long?,
        authority: String,
    ) = emitPosition(
        event = "POSITION_APPLY_REQUEST",
        persistedAbsoluteBookPositionMs = persistedAbsoluteBookPositionMs,
        selectedTrackId = selectedTrackId,
        selectedTrackIndex = selectedTrackIndex,
        calculatedTrackRelativePositionMs = calculatedTrackRelativePositionMs,
        canonicalChapterId = canonicalChapterId,
        canonicalChapterIndex = canonicalChapterIndex,
        calculatedChapterRelativePositionMs = calculatedChapterRelativePositionMs,
        authority = authority,
    )

    fun positionApplied(
        persistedAbsoluteBookPositionMs: Long?,
        selectedTrackId: String,
        selectedTrackIndex: Int,
        calculatedTrackRelativePositionMs: Long,
        canonicalChapterId: Long?,
        canonicalChapterIndex: Long?,
        calculatedChapterRelativePositionMs: Long?,
        authority: String,
    ) = emitPosition(
        event = "POSITION_APPLIED",
        persistedAbsoluteBookPositionMs = persistedAbsoluteBookPositionMs,
        selectedTrackId = selectedTrackId,
        selectedTrackIndex = selectedTrackIndex,
        calculatedTrackRelativePositionMs = calculatedTrackRelativePositionMs,
        canonicalChapterId = canonicalChapterId,
        canonicalChapterIndex = canonicalChapterIndex,
        calculatedChapterRelativePositionMs = calculatedChapterRelativePositionMs,
        authority = authority,
    )

    fun mediaItemReady() = emit("MEDIA_ITEM_READY")

    fun localMediaItemCreated() = emit("LOCAL_MEDIA_ITEM_CREATED")

    fun playerPrepare() = emit("PLAYER_PREPARE")

    fun playerReady() = emit("PLAYER_READY")

    fun firstReady() = emit("FIRST_READY")

    fun playing() = emit("PLAYING")

    fun audioOutputStartedProxy() = emit("AUDIO_OUTPUT_STARTED_PROXY proxy=Player.isPlaying")

    private fun emitPosition(
        event: String,
        persistedAbsoluteBookPositionMs: Long?,
        selectedTrackId: String,
        selectedTrackIndex: Int,
        calculatedTrackRelativePositionMs: Long,
        canonicalChapterId: Long?,
        canonicalChapterIndex: Long?,
        calculatedChapterRelativePositionMs: Long?,
        authority: String,
    ) = emit(
        event +
            " authority=$authority" +
            " persistedAbsoluteBookPositionMs=${persistedAbsoluteBookPositionMs ?: "unknown"}" +
            " selectedTrack=${safeTrackId(selectedTrackId)}" +
            " selectedTrackIndex=$selectedTrackIndex" +
            " calculatedTrackRelativePositionMs=$calculatedTrackRelativePositionMs" +
            " canonicalChapter=${canonicalChapterId ?: "unknown"}" +
            " canonicalChapterIndex=${canonicalChapterIndex ?: "unknown"}" +
            " calculatedChapterRelativePositionMs=${calculatedChapterRelativePositionMs ?: "unknown"}",
    )

    private fun emit(event: String) {
        if (!emitted.add(event)) return
        sink(
            "[PlaybackStart] $event source=$source track=$trackId " +
                "requestId=$requestId elapsedMs=${nowElapsedMs() - startedAt}",
        )
    }

    companion object {
        fun safeTrackId(trackId: String?): String =
            trackId
                ?.substringAfterLast(':')
                ?.replace(Regex("[^A-Za-z0-9_-]"), "_")
                ?.take(80)
                ?.ifEmpty { "unknown" }
                ?: "unknown"

        fun asyncProgressSyncStart(trackId: String) {
            Timber.d("[PlaybackStart] ASYNC_PROGRESS_SYNC_START track=${safeTrackId(trackId)}")
        }

        fun asyncProgressSyncComplete(trackId: String) {
            Timber.d("[PlaybackStart] ASYNC_PROGRESS_SYNC_COMPLETE track=${safeTrackId(trackId)}")
        }

        fun asyncSessionStart(requestId: Long) {
            Timber.d("[PlaybackStart] ASYNC_SESSION_START requestId=$requestId")
        }

        fun asyncSessionComplete(
            requestId: Long,
            success: Boolean,
        ) {
            Timber.d("[PlaybackStart] ASYNC_SESSION_COMPLETE requestId=$requestId success=$success")
        }
    }
}
