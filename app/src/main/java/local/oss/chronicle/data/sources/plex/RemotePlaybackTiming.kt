package local.oss.chronicle.data.sources.plex

import android.os.SystemClock
import local.oss.chronicle.features.player.MediaStructureAtom
import timber.log.Timber
import java.util.Collections

/** Trace-only identity and position metadata for one logical Media3 item. */
data class RemotePlaybackTrackContext(
    val sourceUri: String,
    val bookId: String,
    val trackId: String,
    val mediaItemId: String,
    val trackSequenceIndex: Int,
    val libraryId: String? = null,
    val resourceSize: Long? = null,
    val resourceUpdatedAt: Long? = null,
    val durationMs: Long? = null,
    val container: String? = null,
    val requestedAbsoluteBookPositionMs: Long?,
    val requestedTrackRelativePositionMs: Long?,
    val canonicalChapterId: String?,
    val canonicalChapterIndex: Long?,
    val requestedChapterRelativePositionMs: Long?,
)

/** Correlates one remote playback request using monotonic elapsed time only. */
class RemotePlaybackTiming(
    val sessionId: Long,
    trackId: String? = null,
    private val nowElapsedMs: () -> Long = SystemClock::elapsedRealtime,
    private val sink: (String) -> Unit = { Timber.d(it) },
) {
    private val startedAtElapsedMs = nowElapsedMs()
    private val emittedMilestones = Collections.synchronizedSet(mutableSetOf<String>())
    private val safeTrackId = safeIdentity(trackId)
    private var httpRequestSequence = 0
    private val requestStartedAtElapsedMs = mutableMapOf<Int, Long>()
    private val requestBytesRead = mutableMapOf<Int, Long>()
    private var activeHttpRequest: Int? = null
    private var lastStructureAtom: MediaStructureAtom? = null
    private var lastTopLevelAtom: MediaStructureAtom? = null
    private var lastExtractorInputPosition: Long? = null
    private var startupMetricEmitted = false

    fun mark(
        event: String,
        detail: String? = null,
        deduplicate: Boolean = true,
    ) {
        if (deduplicate && !emittedMilestones.add(event)) return
        emitLine(event, detail)
    }

    @Synchronized
    fun beginHttpRequest(): Int {
        httpRequestSequence += 1
        val requestNumber = httpRequestSequence
        requestStartedAtElapsedMs[requestNumber] = nowElapsedMs()
        activeHttpRequest = requestNumber
        lastStructureAtom = null
        lastTopLevelAtom = null
        lastExtractorInputPosition = null
        return requestNumber
    }

    /** Retained as a small test/diagnostic primitive for callers without a DataSpec. */
    @Synchronized
    fun nextHttpRequest(): Int {
        httpRequestSequence += 1
        requestStartedAtElapsedMs[httpRequestSequence] = nowElapsedMs()
        return httpRequestSequence
    }

    @Synchronized
    fun recordHttpBytes(
        requestNumber: Int,
        bytes: Int,
    ) {
        if (bytes > 0) {
            requestBytesRead[requestNumber] = (requestBytesRead[requestNumber] ?: 0L) + bytes
        }
    }

    @Synchronized
    fun httpBytesRead(requestNumber: Int): Long = requestBytesRead[requestNumber] ?: 0L

    fun markHttp(
        requestNumber: Int,
        event: String,
        detail: String? = null,
        deduplicate: Boolean = true,
    ) {
        val key = "$event#$requestNumber"
        if (deduplicate && !emittedMilestones.add(key)) return
        val requestElapsed = requestElapsedMs(requestNumber)
        emitLine(
            event,
            "request=$requestNumber " +
                "requestElapsedMs=${requestElapsed ?: "unknown"}" +
                "${detail?.let { " $it" } ?: ""}",
        )
    }

    /** Records the most recent atom header observed in the byte-zero structure probe. */
    @Synchronized
    internal fun recordMediaStructureAtom(
        requestNumber: Int,
        atom: MediaStructureAtom,
    ) {
        if (activeHttpRequest == requestNumber) {
            lastStructureAtom = atom
            if (atom.depth == 0) lastTopLevelAtom = atom
        }
    }

    /** Records the extractor's logical input position without exposing media payload. */
    @Synchronized
    fun recordExtractorInputPosition(position: Long) {
        lastExtractorInputPosition = position
    }

    /** Emits extractor events with the byte-transfer and structure context needed by B3.12. */
    fun markExtractor(
        event: String,
        detail: String? = null,
    ) {
        val requestNumber = activeHttpRequest ?: 0
        val atom = lastStructureAtom
        val context =
                "requestBytesRead=${requestNumber.takeIf { it > 0 }?.let(::httpBytesRead) ?: "unknown"} " +
                "extractorInputPosition=${lastExtractorInputPosition ?: "unknown"} " +
                "lastParsedAtom=${atom?.type ?: "unknown"} " +
                "lastParsedAtomStart=${atom?.startOffset ?: "unknown"} " +
                "lastParsedAtomEnd=${atom?.endOffset ?: "unknown"} " +
                "lastTopLevelAtom=${lastTopLevelAtom?.type ?: "unknown"} " +
                "lastTopLevelAtomStart=${lastTopLevelAtom?.startOffset ?: "unknown"} " +
                "lastTopLevelAtomEnd=${lastTopLevelAtom?.endOffset ?: "unknown"}"
        val repeatable = event in REPEATABLE_EXTRACTOR_EVENTS
        markHttp(
            requestNumber = requestNumber,
            event = event,
            detail = "$context${detail?.let { " $it" } ?: ""}",
            deduplicate = !repeatable,
        )
    }

    private fun emitLine(event: String, detail: String?) {
        val suffix = detail?.let { " $it" } ?: ""
        sink(
            "[RemotePlaybackTiming] $event sessionId=$sessionId requestId=$sessionId " +
                "session=$sessionId track=$safeTrackId elapsedMs=${elapsedMs()}$suffix",
        )
    }

    @Synchronized
    fun markPlaybackStarted() {
        if (startupMetricEmitted) return
        startupMetricEmitted = true
        mark("PLAYBACK_STARTED")
        sink(
            "[RemotePlaybackTiming] REMOTE_PLAY_TOTAL_STARTUP_MS " +
                "sessionId=$sessionId requestId=$sessionId session=$sessionId track=$safeTrackId " +
                "elapsedMs=${elapsedMs()}",
        )
    }

    private fun elapsedMs(): Long = nowElapsedMs() - startedAtElapsedMs

    @Synchronized
    fun requestElapsedMs(requestNumber: Int): Long? =
        requestStartedAtElapsedMs[requestNumber]?.let { nowElapsedMs() - it }

    companion object {
        private val REPEATABLE_EXTRACTOR_EVENTS =
            setOf(
                "MEDIA3_SEEK_POINTS",
                "MEDIA3_EXTRACTOR_READ_SEEK",
                "MEDIA3_EXTRACTOR_SEEK",
                "MEDIA3_SEEK_MAP_READ_CONTEXT",
            )

        internal fun safeIdentity(value: String?): String =
            value
                ?.substringAfterLast(':')
                ?.replace(Regex("[^A-Za-z0-9_-]"), "_")
                ?.take(80)
                ?.ifEmpty { "unknown" }
                ?: "unknown"
    }
}
