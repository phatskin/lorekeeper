package local.oss.chronicle.features.player

import local.oss.chronicle.BuildConfig
import local.oss.chronicle.data.model.Chapter
import local.oss.chronicle.data.model.MediaItemTrack
import local.oss.chronicle.data.sources.plex.model.PlexChapter
import timber.log.Timber
import java.util.Collections

/**
 * Bounded, debug-only observations of the chapter pipeline.
 *
 * This object deliberately has no return values and never supplies data to playback. It only
 * formats sanitized records for the B3.15 physical audit. Snapshot fingerprints suppress repeat
 * dumps from LiveData/recomposition and the per-snapshot cap prevents a pathological response
 * from flooding logcat.
 */
object ChapterTimelineDiagnostics {
    private const val TAG = "ChapterTimeline"
    private const val MAX_RECORDS_PER_SNAPSHOT = 512
    private const val MAX_SNAPSHOT_FINGERPRINTS = 96
    private const val MAX_NAVIGATION_RECORDS_PER_BOOK = 128
    private const val MAX_TEXT_LENGTH = 120

    private val snapshotFingerprints =
        Collections.synchronizedSet(linkedSetOf<String>())
    private val navigationCounts =
        Collections.synchronizedMap(mutableMapOf<String, Int>())

    fun trackOrder(
        bookId: String,
        tracks: List<MediaItemTrack>,
    ) {
        snapshot(
            stage = "TRACK",
            bookId = bookId,
            fingerprint = tracks.joinToString("|") { "${it.id}:${it.index}:${it.discNumber}:${it.duration}" },
        ) {
            tracks.forEachIndexed { position, track ->
                record(
                    "TRACK " +
                        "bookId=${safeId(bookId)} " +
                        "trackId=${safeId(track.id)} " +
                        "trackListPosition=$position " +
                        "trackIndex=${track.index} " +
                        "discNumber=${track.discNumber} " +
                        "durationMs=${track.duration} " +
                        "title=${safeText(track.title)}",
                )
            }
        }
    }

    fun raw(
        bookId: String,
        track: MediaItemTrack,
        trackListPosition: Int,
        chapters: List<PlexChapter>?,
    ) {
        val records = chapters.orEmpty()
        snapshot(
            stage = "RAW",
            bookId = bookId,
            fingerprint = "${track.id}:${records.joinToString("|") { "${it.id}:${it.index}:${it.discNumber}:${it.startTimeOffset}:${it.endTimeOffset}" }}",
        ) {
            if (records.isEmpty()) {
                record(
                    "RAW bookId=${safeId(bookId)} trackId=${safeId(track.id)} " +
                        "trackListPosition=$trackListPosition trackIndex=${track.index} count=0",
                )
            } else {
                records.forEach { chapter ->
                    record(
                        "RAW bookId=${safeId(bookId)} " +
                            "trackId=${safeId(track.id)} " +
                            "trackListPosition=$trackListPosition " +
                            "trackIndex=${track.index} " +
                            "trackDisc=${track.discNumber} " +
                            "plexChapterId=${chapter.id} " +
                            "chapterIndex=${chapter.index} " +
                            "chapterDisc=${chapter.discNumber} " +
                            "title=${safeText(chapter.tag)} " +
                            "startMs=${chapter.startTimeOffset} " +
                            "endMs=${chapter.endTimeOffset} " +
                            "durationMs=${safeDuration(chapter.startTimeOffset, chapter.endTimeOffset)}",
                    )
                }
            }
        }
    }

    fun fallback(
        bookId: String,
        tracks: List<MediaItemTrack>,
        chapters: List<Chapter>,
        offsetSpace: String = "TRACK_RELATIVE",
    ) {
        snapshot(
            stage = "FALLBACK",
            bookId = bookId,
            fingerprint = chapters.joinToString("|") { "${it.trackId}:${it.index}:${it.startTimeOffset}:${it.endTimeOffset}" },
        ) {
            val trackPositions = tracks.mapIndexed { index, track -> track.id to index }.toMap()
            chapters.forEachIndexed { chapterIndex, chapter ->
                record(
                    "FALLBACK bookId=${safeId(bookId)} " +
                        "trackId=${safeId(chapter.trackId)} " +
                        "trackListPosition=${trackPositions[chapter.trackId] ?: -1} " +
                        "trackIndex=${tracks.firstOrNull { it.id == chapter.trackId }?.index ?: -1} " +
                        "chapterIndex=$chapterIndex " +
                        "startMs=${chapter.startTimeOffset} " +
                        "endMs=${chapter.endTimeOffset} " +
                        "durationMs=${safeDuration(chapter.startTimeOffset, chapter.endTimeOffset)} " +
                        "offsetSpace=$offsetSpace",
                )
            }
        }
    }

    fun canonical(
        bookId: String,
        chapters: List<Chapter>,
        tracks: List<MediaItemTrack> = emptyList(),
    ) = chapterSnapshot("CANONICAL", bookId, chapters, tracks)

    fun room(
        bookId: String,
        chapters: List<Chapter>,
        tracks: List<MediaItemTrack> = emptyList(),
    ) = chapterSnapshot("ROOM", bookId, chapters, tracks)

    fun roomSummary(
        bookId: String,
        inputCount: Int,
        canonicalCount: Int,
        duplicateCount: Int,
        repairedCount: Int,
    ) {
        snapshot(
            stage = "ROOM_SUMMARY",
            bookId = bookId,
            fingerprint = "$inputCount:$canonicalCount:$duplicateCount:$repairedCount",
        ) {
            record(
                "ROOM_SUMMARY bookId=${safeId(bookId)} inputCount=$inputCount " +
                    "canonicalCount=$canonicalCount duplicateCount=$duplicateCount " +
                    "repairedCount=$repairedCount",
            )
        }
    }

    fun display(chapters: List<Chapter>?) {
        val records = chapters.orEmpty()
        snapshot(
            stage = "DISPLAY",
            bookId = records.firstOrNull()?.bookId ?: "unknown",
            fingerprint = records.joinToString("|") { "${it.trackId}:${it.id}:${it.index}:${it.startTimeOffset}:${it.endTimeOffset}" },
        ) {
            records.forEachIndexed { displayPosition, chapter ->
                record(
                    "DISPLAY displayPosition=$displayPosition " +
                        "trackId=${safeId(chapter.trackId)} " +
                        "plexChapterId=${chapter.id} " +
                        "chapterIndex=${chapter.index} " +
                        "title=${safeText(chapter.title)} " +
                        "startMs=${chapter.startTimeOffset} " +
                        "endMs=${chapter.endTimeOffset} " +
                        "durationMs=${safeDuration(chapter.startTimeOffset, chapter.endTimeOffset)} " +
                        "recyclerViewIdentity=${canonicalIdentity(chapter)}",
                )
            }
        }
    }

    fun chapterTap(
        bookId: String,
        chapters: List<Chapter>,
        tracks: List<MediaItemTrack> = emptyList(),
        currentTrackId: String?,
        currentPositionMs: Long?,
        targetTrackId: String,
        targetStartMs: Long,
    ) {
        val canonical = CanonicalChapterNavigator.canonicalSequence(chapters, tracks)
        val targetPosition = canonical.indexOfFirst {
            it.trackId == targetTrackId && it.startTimeOffset == targetStartMs
        }
        val currentPosition = currentPositionMs ?: 0L
        val currentCanonicalPosition = canonical.indexOfFirst {
            it.trackId == currentTrackId &&
                currentPosition >= it.startTimeOffset && currentPosition < it.endTimeOffset
        }
        navigate(
            bookId = bookId,
            action = "CHAPTER_TAP",
            currentTrackId = currentTrackId,
            currentPositionMs = currentPositionMs,
            currentCanonicalPosition = currentCanonicalPosition,
            targetCanonicalPosition = targetPosition,
            targetTrackId = targetTrackId,
            targetChapterIndex = canonical.getOrNull(targetPosition)?.index ?: -1L,
            targetStartMs = targetStartMs,
            targetEndMs = canonical.getOrNull(targetPosition)?.endTimeOffset ?: 0L,
        )
    }

    fun navigationDecision(
        bookId: String,
        action: String,
        currentPositionMs: Long,
        decision: ChapterNavigationDecision,
    ) {
        navigate(
            bookId = bookId,
            action = action,
            currentTrackId = decision.currentTrackId,
            currentPositionMs = currentPositionMs,
            currentCanonicalPosition = decision.currentOrdinal,
            targetCanonicalPosition = decision.targetOrdinal,
            targetTrackId = decision.targetTrackId,
            targetChapterIndex = decision.targetChapter.index,
            targetStartMs = decision.targetChapter.startTimeOffset,
            targetEndMs = decision.targetChapter.endTimeOffset,
        )
    }

    private fun chapterSnapshot(
        stage: String,
        bookId: String,
        chapters: List<Chapter>,
        tracks: List<MediaItemTrack>,
    ) {
        snapshot(
            stage = stage,
            bookId = bookId,
            fingerprint = chapters.joinToString("|") { "${it.bookId}:${it.trackId}:${it.id}:${it.index}:${it.startTimeOffset}:${it.endTimeOffset}" },
        ) {
            chapters.forEachIndexed { sequencePosition, chapter ->
                record(
                    "$stage sequencePosition=$sequencePosition " +
                        "bookId=${safeId(bookId)} " +
                        "trackId=${safeId(chapter.trackId)} " +
                        "trackListPosition=${tracks.indexOfFirst { it.id == chapter.trackId }} " +
                        "trackIndex=${tracks.firstOrNull { it.id == chapter.trackId }?.index ?: -1} " +
                        "discNumber=${chapter.discNumber} " +
                        "plexChapterId=${chapter.id} " +
                        "chapterIndex=${chapter.index} " +
                        "title=${safeText(chapter.title)} " +
                        "startMs=${chapter.startTimeOffset} " +
                        "endMs=${chapter.endTimeOffset} " +
                        "durationMs=${safeDuration(chapter.startTimeOffset, chapter.endTimeOffset)} " +
                        "canonicalIdentity=${canonicalIdentity(chapter)}",
                )
            }
        }
    }

    private fun navigate(
        bookId: String,
        action: String,
        currentTrackId: String?,
        currentPositionMs: Long?,
        currentCanonicalPosition: Int,
        targetCanonicalPosition: Int,
        targetTrackId: String,
        targetChapterIndex: Long,
        targetStartMs: Long,
        targetEndMs: Long,
    ) {
        if (!BuildConfig.DEBUG) return
        val key = safeId(bookId)
        val count = synchronized(navigationCounts) {
            val next = (navigationCounts[key] ?: 0) + 1
            navigationCounts[key] = next
            next
        }
        if (count > MAX_NAVIGATION_RECORDS_PER_BOOK) return
        record(
            "NAVIGATE action=$action " +
                "bookId=$key " +
                "currentTrackId=${safeId(currentTrackId)} " +
                "currentPositionMs=${currentPositionMs ?: -1L} " +
                "currentCanonicalPosition=$currentCanonicalPosition " +
                "targetCanonicalPosition=$targetCanonicalPosition " +
                "targetTrackId=${safeId(targetTrackId)} " +
                "targetChapterIndex=$targetChapterIndex " +
                "targetStartMs=$targetStartMs " +
                "targetEndMs=$targetEndMs",
        )
    }

    private inline fun snapshot(
        stage: String,
        bookId: String,
        fingerprint: String,
        emit: () -> Unit,
    ) {
        if (!BuildConfig.DEBUG) return
        val key = "$stage|${safeId(bookId)}|$fingerprint"
        synchronized(snapshotFingerprints) {
            if (snapshotFingerprints.contains(key)) return
            if (snapshotFingerprints.size >= MAX_SNAPSHOT_FINGERPRINTS) {
                snapshotFingerprints.clear()
            }
            snapshotFingerprints += key
        }
        emitBounded(emit)
    }

    private inline fun emitBounded(emit: () -> Unit) {
        // Each caller emits one record per source element. The Timber tree is the final sink;
        // this local cap is enforced by the record counter below.
        recordBudget.set(MAX_RECORDS_PER_SNAPSHOT)
        emit()
        recordBudget.remove()
    }

    private val recordBudget = ThreadLocal<Int>()

    private fun record(message: String) {
        val remaining = recordBudget.get() ?: return
        if (remaining <= 0) return
        recordBudget.set(remaining - 1)
        Timber.tag(TAG).d("[$TAG] $message")
    }

    private fun canonicalIdentity(chapter: Chapter): String =
        "book=${safeId(chapter.bookId)},track=${safeId(chapter.trackId)}," +
            "disc=${chapter.discNumber},index=${chapter.index}," +
            "start=${chapter.startTimeOffset},end=${chapter.endTimeOffset}"

    private fun safeDuration(startMs: Long, endMs: Long): Long =
        (endMs - startMs).coerceAtLeast(0L)

    private fun safeId(value: String?): String =
        value
            ?.substringAfterLast(':')
            ?.take(MAX_TEXT_LENGTH)
            ?.replace(UNSAFE_TEXT, "_")
            ?: "unknown"

    private fun safeText(value: String?): String =
        value
            ?.replace(CONTROL_TEXT, " ")
            ?.take(MAX_TEXT_LENGTH)
            ?: ""

    private val UNSAFE_TEXT = Regex("[^A-Za-z0-9_.-]")
    private val CONTROL_TEXT = Regex("[\\r\\n\\t\\u0000-\\u001F]")
}
