package local.oss.chronicle.features.storycompletion

import android.content.SharedPreferences
import org.json.JSONObject
import java.security.MessageDigest
import local.oss.chronicle.data.model.Audiobook
import local.oss.chronicle.data.model.Chapter
import local.oss.chronicle.data.model.MediaItemTrack

enum class StoryCompletionMode {
    FULL_AUDIOBOOK,
    CHAPTER,
    TIMESTAMP,
}

data class StoryCompletionPreference(
    val mode: StoryCompletionMode,
    val chapterIdentity: String? = null,
    val targetPositionMs: Long? = null,
    val sourceDurationMs: Long = 0L,
    val metadataVersion: String = "",
)

data class StoryProgress(
    val percentage: Int?,
    val storyComplete: Boolean,
    val completionPointMs: Long?,
    val fullDurationMs: Long?,
)

/** A logical chapter may be represented by more than one physical track segment. */
data class LogicalStoryChapter(
    val identity: String,
    val title: String,
    val discNumber: Int,
    val index: Long,
    val representative: Chapter,
    val endpointMs: Long?,
)

/** Presentation-only calculations. This class never writes playback or Plex progress. */
object StoryCompletionCalculator {
    fun fullDurationMs(tracks: List<MediaItemTrack>): Long? {
        if (tracks.isEmpty() || tracks.any { it.duration <= 0L }) return null
        val total = tracks.fold(0L) { sum, track -> sum + track.duration }
        return total.takeIf { it > 0L }
    }

    fun overallPositionMs(
        tracks: List<MediaItemTrack>,
        trackId: String,
        trackPositionMs: Long,
    ): Long? {
        if (trackPositionMs < 0L) return null
        val trackIndex = tracks.indexOfFirst { it.id == trackId }
        if (trackIndex < 0 || tracks.any { it.duration <= 0L }) return null
        val track = tracks[trackIndex]
        if (trackPositionMs > track.duration) return null
        return tracks.take(trackIndex).sumOf { it.duration } + trackPositionMs
    }

    fun resolveCompletionPointMs(
        preference: StoryCompletionPreference?,
        tracks: List<MediaItemTrack>,
        chapters: List<Chapter>,
        currentMetadataVersion: String? = null,
    ): Long? {
        val full = fullDurationMs(tracks) ?: return null
        if (preference == null || preference.mode == StoryCompletionMode.FULL_AUDIOBOOK) return full
        if (preference.sourceDurationMs > 0L && preference.sourceDurationMs != full) return full
        if (preference.metadataVersion.isNotBlank() &&
            currentMetadataVersion != null &&
            preference.metadataVersion != currentMetadataVersion
        ) {
            return full
        }
        return when (preference.mode) {
            StoryCompletionMode.FULL_AUDIOBOOK -> full
            StoryCompletionMode.TIMESTAMP -> preference.targetPositionMs
                ?.takeIf { it > 0L && it <= full }
                ?: full
            StoryCompletionMode.CHAPTER -> {
                val matching = chapters.filter { chapterIdentity(it) == preference.chapterIdentity }
                val target = matching.maxOfOrNull { chapterEndOverallMs(it, tracks) ?: 0L }
                target?.takeIf { it > 0L && it <= full } ?: full
            }
        }
    }

    fun calculate(
        currentOverallPositionMs: Long?,
        tracks: List<MediaItemTrack>,
        preference: StoryCompletionPreference?,
        chapters: List<Chapter> = emptyList(),
        currentMetadataVersion: String? = null,
    ): StoryProgress {
        val full = fullDurationMs(tracks)
        val completion = resolveCompletionPointMs(preference, tracks, chapters, currentMetadataVersion)
        val current = currentOverallPositionMs?.takeIf { full != null && it in 0L..full }
        if (full == null || completion == null || current == null || completion <= 0L) {
            return StoryProgress(null, false, completion, full)
        }
        val percentage = ((current.toDouble() / completion.toDouble()) * 100.0)
            .coerceIn(0.0, 100.0)
            .toInt()
        return StoryProgress(percentage, current >= completion, completion, full)
    }

    /** Stable logical identity: chapter index/title may span multiple physical tracks. */
    fun chapterIdentity(chapter: Chapter): String = listOf(
        chapter.bookId,
        chapter.discNumber,
        chapter.index,
        chapter.title.trim(),
    ).joinToString("|")

    fun metadataVersion(
        book: Audiobook,
        tracks: List<MediaItemTrack>,
        chapters: List<Chapter> = emptyList(),
    ): String = buildString {
        append(book.updatedAt)
        append(':')
        tracks.joinTo(this, separator = ",") { "${it.id}:${it.duration}" }
        append(':')
        chapters.joinTo(this, separator = ",") {
            "${chapterIdentity(it)}:${it.trackId}:${it.startTimeOffset}:${it.endTimeOffset}"
        }
    }

    fun chapterCompletionPointMs(
        chapter: Chapter,
        tracks: List<MediaItemTrack>,
        logicalChapters: List<Chapter> = emptyList(),
    ): Long? {
        val candidates = logicalChapters
            .filter { chapterIdentity(it) == chapterIdentity(chapter) }
            .ifEmpty { listOf(chapter) }
        return candidates.mapNotNull { chapterEndOverallMs(it, tracks) }.maxOrNull()
    }

    fun logicalChapterChoices(
        chapters: List<Chapter>,
        tracks: List<MediaItemTrack>,
    ): List<LogicalStoryChapter> = chapters
        .groupBy(::chapterIdentity)
        .values
        .map { segments ->
            val first = segments.first()
            LogicalStoryChapter(
                identity = chapterIdentity(first),
                title = first.title,
                discNumber = first.discNumber,
                index = first.index,
                representative = first,
                endpointMs = chapterCompletionPointMs(first, tracks, segments),
            )
        }

    fun chapterStartOverallMs(
        chapter: Chapter,
        tracks: List<MediaItemTrack>,
    ): Long? {
        if (chapter.startTimeOffset < 0L) return null
        val trackIndex = tracks.indexOfFirst { it.id == chapter.trackId }
        if (trackIndex < 0 || tracks.any { it.duration <= 0L }) return null
        if (chapter.startTimeOffset > tracks[trackIndex].duration) return null
        return tracks.take(trackIndex).sumOf { it.duration } + chapter.startTimeOffset
    }

    fun parseTimestampMs(value: String): Long? {
        val input = value.trim()
        if (input.isEmpty()) return null
        return runCatching {
            if (input.contains(':')) {
                val parts = input.split(':')
                if (parts.size !in 2..3 || parts.any { it.toLongOrNull() == null }) return null
                if (parts.drop(1).any { it.toLong() !in 0L..59L }) return null
                parts.fold(0L) { total, part -> total * 60L + part.toLong() } * 1000L
            } else {
                input.toLong() * 1000L
            }
        }.getOrNull()?.takeIf { it > 0L }
    }

    private fun chapterEndOverallMs(chapter: Chapter, tracks: List<MediaItemTrack>): Long? {
        if (chapter.endTimeOffset <= chapter.startTimeOffset) return null
        val trackIndex = tracks.indexOfFirst { it.id == chapter.trackId }
        if (trackIndex < 0 || tracks.any { it.duration <= 0L }) return null
        if (chapter.endTimeOffset > tracks[trackIndex].duration) return null
        return tracks.take(trackIndex).sumOf { it.duration } + chapter.endTimeOffset
    }
}

/** SharedPreferences-backed, non-destructive per-library/server/audiobook preference store. */
class StoryCompletionPointStore(private val preferences: SharedPreferences) {
    fun get(book: Audiobook, serverId: String = book.libraryId): StoryCompletionPreference? = get(key(book, serverId))

    fun get(key: String): StoryCompletionPreference? = runCatching {
        preferences.getString(key, null)?.let { json ->
            val value = JSONObject(json)
            StoryCompletionPreference(
                mode = StoryCompletionMode.valueOf(value.getString("mode")),
                chapterIdentity = value.optString("chapterIdentity").ifBlank { null },
                targetPositionMs = value.optLong("targetPositionMs").takeIf {
                    value.has("targetPositionMs") && !value.isNull("targetPositionMs")
                },
                sourceDurationMs = value.optLong("sourceDurationMs"),
                metadataVersion = value.optString("metadataVersion"),
            )
        }
    }.getOrNull()

    fun save(
        book: Audiobook,
        serverId: String = book.libraryId,
        preference: StoryCompletionPreference,
    ) {
        preferences.edit().putString(key(book, serverId), encode(preference)).apply()
    }

    fun clear(book: Audiobook, serverId: String = book.libraryId) {
        preferences.edit().remove(key(book, serverId)).apply()
    }

    fun key(book: Audiobook, serverId: String = book.libraryId): String =
        "story_completion_${sha256("${book.source}|$serverId|${book.libraryId}|${book.id}")}"

    private fun encode(preference: StoryCompletionPreference): String = JSONObject().apply {
        put("mode", preference.mode.name)
        put("chapterIdentity", preference.chapterIdentity)
        put("targetPositionMs", preference.targetPositionMs)
        put("sourceDurationMs", preference.sourceDurationMs)
        put("metadataVersion", preference.metadataVersion)
    }.toString()

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray())
        .joinToString("") { "%02x".format(it) }
}
