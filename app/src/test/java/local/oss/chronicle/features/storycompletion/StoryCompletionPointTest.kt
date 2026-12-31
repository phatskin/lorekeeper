package local.oss.chronicle.features.storycompletion

import com.google.common.truth.Truth.assertThat
import androidx.test.core.app.ApplicationProvider
import android.content.Context
import local.oss.chronicle.data.model.Audiobook
import local.oss.chronicle.data.model.Chapter
import local.oss.chronicle.data.model.MediaItemTrack
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class StoryCompletionPointTest {
    private val tracks = listOf(
        MediaItemTrack(id = "track-1", duration = 100_000L),
        MediaItemTrack(id = "track-2", duration = 100_000L),
        MediaItemTrack(id = "track-3", duration = 100_000L),
    )

    private val chapter = Chapter(
        title = "Main story",
        id = 1L,
        index = 1L,
        trackId = "track-2",
        bookId = "book",
        startTimeOffset = 0L,
        endTimeOffset = 100_000L,
    )

    @Test
    fun `default uses full audiobook and bonus remains 100 percent`() {
        val before = StoryCompletionCalculator.calculate(299_000L, tracks, null)
        val bonus = StoryCompletionCalculator.calculate(250_000L, tracks, null)

        assertThat(before.percentage).isEqualTo(99)
        assertThat(bonus.storyComplete).isFalse()
        assertThat(bonus.percentage).isEqualTo(83)
    }

    @Test
    fun `chapter endpoint is audiobook relative across physical tracks`() {
        val firstPhysicalSegment = chapter.copy(trackId = "track-1", endTimeOffset = 100_000L)
        val preference = StoryCompletionPreference(
            mode = StoryCompletionMode.CHAPTER,
            chapterIdentity = StoryCompletionCalculator.chapterIdentity(chapter),
        )

        val chapters = listOf(firstPhysicalSegment, chapter)
        val atEndpoint = StoryCompletionCalculator.calculate(200_000L, tracks, preference, chapters)
        val before = StoryCompletionCalculator.calculate(199_000L, tracks, preference, chapters)

        assertThat(atEndpoint.completionPointMs).isEqualTo(200_000L)
        assertThat(atEndpoint.percentage).isEqualTo(100)
        assertThat(atEndpoint.storyComplete).isTrue()
        assertThat(before.percentage).isEqualTo(99)
    }

    @Test
    fun `logical picker groups physical segments and resolves the last segment`() {
        val firstSegment = chapter.copy(trackId = "track-1", endTimeOffset = 100_000L)
        val choices = StoryCompletionCalculator.logicalChapterChoices(
            listOf(firstSegment, chapter),
            tracks,
        )

        assertThat(choices).hasSize(1)
        assertThat(choices.single().endpointMs).isEqualTo(200_000L)
        assertThat(choices.single().representative.trackId).isEqualTo("track-1")
    }

    @Test
    fun `contiguous chapter end and next chapter start share one timeline boundary`() {
        val first = chapter.copy(trackId = "track-1", startTimeOffset = 0L, endTimeOffset = 100_000L, index = 1L)
        val next = chapter.copy(trackId = "track-1", startTimeOffset = 100_000L, endTimeOffset = 100_000L, index = 2L)

        assertThat(StoryCompletionCalculator.chapterCompletionPointMs(first, tracks)).isEqualTo(
            StoryCompletionCalculator.chapterStartOverallMs(next, tracks),
        )
    }

    @Test
    fun `last logical chapter reaches the actual audiobook endpoint`() {
        val last = chapter.copy(trackId = "track-3", startTimeOffset = 0L, endTimeOffset = 100_000L, index = 3L)
        val choice = StoryCompletionCalculator.logicalChapterChoices(listOf(last), tracks).single()

        assertThat(choice.endpointMs).isEqualTo(300_000L)
        assertThat(
            StoryCompletionCalculator.calculate(300_000L, tracks, StoryCompletionPreference(
                mode = StoryCompletionMode.CHAPTER,
                chapterIdentity = choice.identity,
            ), listOf(last)).storyComplete,
        ).isTrue()
    }

    @Test
    fun `timestamp endpoint clamps at endpoint and bonus remains playable`() {
        val preference = StoryCompletionPreference(StoryCompletionMode.TIMESTAMP, targetPositionMs = 95_000L)

        assertThat(StoryCompletionCalculator.calculate(90_250L, tracks, preference).percentage).isEqualTo(95)
        assertThat(StoryCompletionCalculator.calculate(95_000L, tracks, preference).storyComplete).isTrue()
        assertThat(StoryCompletionCalculator.calculate(200_000L, tracks, preference).percentage).isEqualTo(100)
    }

    @Test
    fun `invalid positions and unknown durations never report complete`() {
        val preference = StoryCompletionPreference(StoryCompletionMode.TIMESTAMP, targetPositionMs = 50_000L)

        assertThat(StoryCompletionCalculator.calculate(-1L, tracks, preference).percentage).isNull()
        assertThat(StoryCompletionCalculator.calculate(301_000L, tracks, preference).percentage).isNull()
        assertThat(StoryCompletionCalculator.calculate(50_000L, listOf(tracks.first().copy(duration = 0L)), preference).percentage).isNull()
    }

    @Test
    fun `missing chapter or changed duration falls back to full audiobook`() {
        val preference = StoryCompletionPreference(
            mode = StoryCompletionMode.CHAPTER,
            chapterIdentity = StoryCompletionCalculator.chapterIdentity(chapter),
        )
        val changed = chapter.copy(endTimeOffset = 250_000L)
        val result = StoryCompletionCalculator.calculate(200_000L, tracks, preference, listOf(changed))

        assertThat(result.completionPointMs).isEqualTo(300_000L)
        assertThat(result.percentage).isEqualTo(66)
    }

    @Test
    fun `timestamp invalid for shorter audiobook falls back to full duration`() {
        val preference = StoryCompletionPreference(StoryCompletionMode.TIMESTAMP, targetPositionMs = 250_000L)
        val shortTracks = tracks.take(2)

        val result = StoryCompletionCalculator.calculate(200_000L, shortTracks, preference)

        assertThat(result.completionPointMs).isEqualTo(200_000L)
        assertThat(result.percentage).isEqualTo(100)
    }

    @Test
    fun `metadata change invalidates a stale custom endpoint`() {
        val preference = StoryCompletionPreference(
            mode = StoryCompletionMode.TIMESTAMP,
            targetPositionMs = 100_000L,
            sourceDurationMs = 300_000L,
            metadataVersion = "old",
        )

        val result = StoryCompletionCalculator.calculate(
            200_000L,
            tracks,
            preference,
            currentMetadataVersion = "new",
        )

        assertThat(result.completionPointMs).isEqualTo(300_000L)
        assertThat(result.percentage).isEqualTo(66)
    }

    @Test
    fun `distinct books with overlapping ids receive distinct keys`() {
        val store = StoryCompletionPointStore(fakePreferences())
        val first = Audiobook(id = "plex:1", libraryId = "plex:library:1", source = 1L)
        val second = first.copy(libraryId = "plex:library:2")

        assertThat(store.key(first, "server-a")).isNotEqualTo(store.key(second, "server-a"))
        assertThat(store.key(first, "server-a")).isNotEqualTo(store.key(first, "server-b"))
    }

    @Test
    fun `preference round trips without changing playback position data`() {
        val store = StoryCompletionPointStore(fakePreferences())
        val book = Audiobook(id = "plex:round-trip", libraryId = "plex:library:1", source = 1L, progress = 42_000L)
        val preference = StoryCompletionPreference(
            mode = StoryCompletionMode.TIMESTAMP,
            targetPositionMs = 100_000L,
            sourceDurationMs = 300_000L,
            metadataVersion = "v1",
        )

        store.save(book, "server-a", preference)

        assertThat(store.get(book, "server-a")).isEqualTo(preference)
        assertThat(book.progress).isEqualTo(42_000L)

        store.clear(book, "server-a")
        assertThat(store.get(book, "server-a")).isNull()
    }

    private fun fakePreferences(): android.content.SharedPreferences =
        ApplicationProvider.getApplicationContext<Context>()
            .getSharedPreferences("story-completion-tests", Context.MODE_PRIVATE)
}
