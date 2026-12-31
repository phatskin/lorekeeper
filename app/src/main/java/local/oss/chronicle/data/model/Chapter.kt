package local.oss.chronicle.data.model

import android.text.format.DateUtils
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.TypeConverter
import local.oss.chronicle.application.MILLIS_PER_SECOND
import local.oss.chronicle.data.local.ITrackRepository.Companion.TRACK_NOT_FOUND

@Entity
data class Chapter(
    @PrimaryKey(autoGenerate = true)
    val uid: Long = 0L,
    val title: String = "",
    val id: Long = 0L,
    val index: Long = 0L,
    val discNumber: Int = 1,
    // The number of milliseconds from the start of the containing track and the start of the chapter
    val startTimeOffset: Long = 0L,
    // The number of milliseconds between the start of the containing track and the end of the chapter
    val endTimeOffset: Long = 0L,
    val downloaded: Boolean = false,
    val trackId: String = TRACK_NOT_FOUND,
    val bookId: String = NO_AUDIOBOOK_FOUND_ID,
) : Comparable<Chapter> {
    val durationStr: String
        get() =
            DateUtils.formatElapsedTime(
                StringBuilder(),
                (endTimeOffset - startTimeOffset) / 1000,
            )

    /** A string representing the index but padded to [length] characters with zeroes */
    fun paddedIndex(length: Int): String {
        return index.toString().padStart(length, '0')
    }

    override fun compareTo(other: Chapter): Int {
        // This legacy comparison has no access to the authoritative track list. All audiobook
        // sequencing must use normalizeCanonical(trackOrder = tracks) below.
        val discCompare = discNumber.compareTo(other.discNumber)
        if (discCompare != 0) {
            return discCompare
        }
        return index.compareTo(other.index)
    }
}

/** Result of reducing a chapter collection to Chronicle's canonical logical sequence. */
data class ChapterNormalizationResult(
    val chapters: List<Chapter>,
    val inputCount: Int,
) {
    val duplicatesRemoved: Int
        get() = (inputCount - chapters.size).coerceAtLeast(0)
}

/**
 * Identity of a logical chapter interval.
 *
 * Plex's chapter id is not part of this identity because it may be reused for every chapter in
 * a track. The title is deliberately excluded so repeated titles remain valid chapters.
 */
data class CanonicalChapterIdentity(
    val bookId: String,
    val trackId: String,
    val discNumber: Int,
    val index: Long,
    val startTimeOffset: Long,
    val endTimeOffset: Long,
)

fun Chapter.canonicalIdentity(): CanonicalChapterIdentity =
    CanonicalChapterIdentity(
        bookId = bookId,
        trackId = trackId,
        discNumber = discNumber,
        index = index,
        startTimeOffset = startTimeOffset,
        endTimeOffset = endTimeOffset,
    )

/**
 * Returns one deterministic chapter sequence without using the display title as identity.
 *
 * Plex can reuse a track-level chapter id for every chapter in a track, so the source identity
 * includes the containing book/track, disc/index, and both track-relative boundaries. This keeps
 * two legitimately repeated titles at different offsets as separate chapters while collapsing an
 * exact logical chapter repeated by a response, refresh, or legacy local snapshot.
 */
fun List<Chapter>.normalizeCanonical(
    trackOrder: List<MediaItemTrack> = emptyList(),
): ChapterNormalizationResult {
    val seen = LinkedHashSet<CanonicalChapterIdentity>()
    val canonical =
        sortedWith(canonicalChapterComparator(trackOrder)).filter { chapter ->
            seen.add(chapter.canonicalIdentity())
        }
    return ChapterNormalizationResult(
        chapters = canonical,
        inputCount = size,
    )
}

private fun List<Chapter>.canonicalChapterComparator(
    trackOrder: List<MediaItemTrack>,
): Comparator<Chapter> {
    val inputTrackPositions =
        asSequence()
            .mapIndexed { position, chapter -> chapter.trackId to position }
            .distinctBy { it.first }
            .toMap()
    val usableIndexByDisc =
        trackOrder
            .groupBy { it.discNumber }
            .mapValues { (_, tracks) ->
                tracks.all { it.index > 0 } && tracks.map { it.index }.distinct().size == tracks.size
            }
    val orderedTracks =
        trackOrder
            .withIndex()
            .sortedWith(
                compareBy<IndexedValue<MediaItemTrack>> { it.value.discNumber }
                    .thenBy {
                        if (usableIndexByDisc[it.value.discNumber] == true) {
                            it.value.index.toLong()
                        } else {
                            it.index.toLong()
                        }
                    }
                    .thenBy { it.index }
                    .thenBy { it.value.id },
            )
    val trackPositions =
        orderedTracks
            .mapIndexed { position, indexedTrack -> indexedTrack.value.id to position }
            .toMap()
    val unknownTrackBase = trackPositions.size

    fun trackPosition(chapter: Chapter): Int =
        trackPositions[chapter.trackId]
            ?: (unknownTrackBase + (inputTrackPositions[chapter.trackId] ?: Int.MAX_VALUE / 2))

    return compareBy<Chapter> { trackPosition(it) }
        .thenBy { it.startTimeOffset }
        .thenBy { it.endTimeOffset }
        .thenBy { it.index }
        .thenBy { it.discNumber }
        .thenBy { it.id }
        .thenBy { it.title }
}

val EMPTY_CHAPTER = Chapter(uid = 0L, title = "")

/**
 * Returns the chapter which contains the [timeStamp] (the playback progress of the track containing
 * this chapter), or [EMPTY_TRACK] if there is no chapter
 */
fun List<Chapter>.getChapterAt(
    trackId: String,
    timeStamp: Long,
): Chapter {
    for (chapter in this) {
        if (chapter.trackId == trackId && timeStamp in chapter.startTimeOffset until chapter.endTimeOffset) {
            return chapter
        }
    }
    return EMPTY_CHAPTER
}

fun List<Chapter>.filterTransitionMarkers(minDurationMs: Long = MILLIS_PER_SECOND): List<Chapter> {
    if (isEmpty()) {
        return this
    }

    val trackHasMeaningfulChapter =
        groupBy { it.trackId }
            .mapValues { (_, trackChapters) ->
                trackChapters.any { chapter ->
                    (chapter.endTimeOffset - chapter.startTimeOffset) >= minDurationMs
                }
            }

    return filter { chapter ->
        !trackHasMeaningfulChapter.getValue(chapter.trackId) ||
            (chapter.endTimeOffset - chapter.startTimeOffset) >= minDurationMs
    }
}

class ChapterListConverter {
    @TypeConverter
    fun toChapterList(s: String): List<Chapter> {
        if (s.isEmpty()) {
            return emptyList()
        }
        return s.split("®").map {
            val split = it.split("©")
            val discNumber = if (split.size >= 6) split[5].toInt() else 1
            val downloaded = if (split.size >= 7) split[6].toBoolean() else false
            val trackId = if (split.size >= 8) split[7] else TRACK_NOT_FOUND
            val bookId = if (split.size >= 9) split[8] else NO_AUDIOBOOK_FOUND_ID
            Chapter(
                uid = 0L, // Will be auto-generated on insert
                title = split[0],
                id = split[1].toLong(),
                index = split[2].toLong(),
                startTimeOffset = split[3].toLong(),
                endTimeOffset = split[4].toLong(),
                discNumber = discNumber,
                downloaded = downloaded,
                trackId = trackId,
                bookId = bookId,
            )
        }.normalizeCanonical().chapters
    }

    // A little yikes but funny
    @TypeConverter
    fun toString(chapters: List<Chapter>): String {
        return chapters.normalizeCanonical().chapters.joinToString("®") {
            "${it.title}©${it.id}©${it.index}©${it.startTimeOffset}©${it.endTimeOffset}©${it.discNumber}©${it.downloaded}©${it.trackId}©${it.bookId}"
        }
    }
}
