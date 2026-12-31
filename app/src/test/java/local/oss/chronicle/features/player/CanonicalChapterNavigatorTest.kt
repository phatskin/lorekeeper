package local.oss.chronicle.features.player

import local.oss.chronicle.data.model.Chapter
import local.oss.chronicle.data.model.MediaItemTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CanonicalChapterNavigatorTest {
    private val tracks = listOf(
        MediaItemTrack(id = "plex:t1", parentKey = "plex:b", duration = 30_000L, index = 1),
        MediaItemTrack(id = "plex:t2", parentKey = "plex:b", duration = 30_000L, index = 2),
    )

    private val chapters = listOf(
        chapter("One", 10L, "plex:t1", 0L, 10_000L),
        chapter("Two", 30L, "plex:t1", 10_000L, 20_000L),
        chapter("Two transition", 31L, "plex:t1", 20_000L, 20_044L),
        chapter("Three", 50L, "plex:t1", 20_000L, 30_000L),
        chapter("Four", 90L, "plex:t2", 0L, 10_000L),
    )

    @Test
    fun `physical repeated indexes navigate track major`() {
        val physicalTracks = listOf(
            MediaItemTrack(id = "plex:166552", index = 1, duration = 20_000L),
            MediaItemTrack(id = "plex:166553", index = 2, duration = 20_000L),
            MediaItemTrack(id = "plex:166554", index = 3, duration = 20_000L),
        )
        val physicalChapters = listOf(
            physicalChapter("plex:166553", 1L, 0L, 10_000L),
            physicalChapter("plex:166552", 1L, 0L, 10_000L),
            physicalChapter("plex:166554", 1L, 0L, 10_000L),
            physicalChapter("plex:166553", 2L, 10_000L, 20_000L),
            physicalChapter("plex:166552", 2L, 10_000L, 20_000L),
            physicalChapter("plex:166554", 2L, 10_000L, 20_000L),
        )

        val fromFirst = CanonicalChapterNavigator.decide(
            chapters = physicalChapters,
            tracks = physicalTracks,
            currentTrackId = "plex:166552",
            currentTrackPositionMs = 5_000L,
            direction = ChapterNavigationDirection.NEXT,
        )
        val acrossBoundary = CanonicalChapterNavigator.decide(
            chapters = physicalChapters,
            tracks = physicalTracks,
            currentTrackId = "plex:166552",
            currentTrackPositionMs = 15_000L,
            direction = ChapterNavigationDirection.NEXT,
        )

        assertEquals("plex:166552", fromFirst?.targetTrackId)
        assertEquals(2L, fromFirst?.targetChapter?.index)
        assertEquals("plex:166553", acrossBoundary?.targetTrackId)
        assertEquals(1L, acrossBoundary?.targetChapter?.index)
    }

    @Test
    fun `previous threshold is track aware at a boundary`() {
        val tracks = listOf(
            MediaItemTrack(id = "plex:one", index = 1, duration = 20_000L),
            MediaItemTrack(id = "plex:two", index = 2, duration = 20_000L),
        )
        val chapters = listOf(
            physicalChapter("plex:one", 1L, 0L, 10_000L),
            physicalChapter("plex:one", 2L, 10_000L, 20_000L),
            physicalChapter("plex:two", 1L, 0L, 10_000L),
        )

        val seekToStart = CanonicalChapterNavigator.decide(
            chapters, tracks, "plex:two", 6_000L, ChapterNavigationDirection.PREVIOUS,
        )
        val moveBack = CanonicalChapterNavigator.decide(
            chapters, tracks, "plex:two", 5_000L, ChapterNavigationDirection.PREVIOUS,
        )

        assertEquals("plex:two", seekToStart?.targetTrackId)
        assertEquals(0L, seekToStart?.targetTrackPositionMs)
        assertEquals("plex:one", moveBack?.targetTrackId)
        assertEquals(2L, moveBack?.targetChapter?.index)
    }

    @Test
    fun `next from middle moves exactly to following canonical chapter`() {
        val decision = decide("Two", 15_000L, ChapterNavigationDirection.NEXT)

        assertEquals("Three", decision?.targetChapter?.title)
        assertEquals(20_000L, decision?.targetTrackPositionMs)
    }

    @Test
    fun `next does not use display index and does not skip following chapter`() {
        val decision = decide("One", 5_000L, ChapterNavigationDirection.NEXT)

        assertEquals("Two", decision?.targetChapter?.title)
        assertEquals(1, decision?.targetOrdinal)
    }

    @Test
    fun `previous after five seconds returns to current chapter start`() {
        val decision = decide("Two", 15_001L, ChapterNavigationDirection.PREVIOUS)

        assertEquals("Two", decision?.targetChapter?.title)
        assertEquals(10_000L, decision?.targetTrackPositionMs)
    }

    @Test
    fun `previous at exactly five seconds moves to prior chapter`() {
        val decision = decide("Two", 15_000L, ChapterNavigationDirection.PREVIOUS)

        assertEquals("One", decision?.targetChapter?.title)
        assertEquals(0L, decision?.targetTrackPositionMs)
    }

    @Test
    fun `previous before five seconds moves to prior chapter`() {
        val decision = decide("Two", 10_001L, ChapterNavigationDirection.PREVIOUS)

        assertEquals("One", decision?.targetChapter?.title)
    }

    @Test
    fun `previous twice follows current chapter after first seek`() {
        val first = decide("Two", 16_000L, ChapterNavigationDirection.PREVIOUS)
        val second = decide("Two", 10_000L, ChapterNavigationDirection.PREVIOUS)

        assertEquals("Two", first?.targetChapter?.title)
        assertEquals("One", second?.targetChapter?.title)
    }

    @Test
    fun `first chapter previous stays at first start`() {
        val decision = decide("One", 0L, ChapterNavigationDirection.PREVIOUS)

        assertEquals("One", decision?.targetChapter?.title)
        assertEquals(0, decision?.targetOrdinal)
    }

    @Test
    fun `final chapter next stays at final start`() {
        val decision = decide("Four", 2_000L, ChapterNavigationDirection.NEXT)

        assertEquals("Four", decision?.targetChapter?.title)
        assertEquals(3, decision?.targetOrdinal)
    }

    @Test
    fun `non contiguous Plex indexes do not affect canonical order`() {
        val decision = decide("Three", 25_000L, ChapterNavigationDirection.NEXT)

        assertEquals("Four", decision?.targetChapter?.title)
        assertEquals(3, decision?.targetOrdinal)
    }

    @Test
    fun `duplicate and transition chapters are removed before navigation`() {
        val duplicated = chapters + chapters.first().copy(uid = 999L)
        val sequence = CanonicalChapterNavigator.canonicalSequence(duplicated)

        assertEquals(listOf("One", "Two", "Three", "Four"), sequence.map { it.title })
    }

    @Test
    fun `same track navigation is explicitly marked in place`() {
        val decision = decide("Two", 15_000L, ChapterNavigationDirection.NEXT)

        assertTrue(decision?.sameTrack == true)
        assertEquals("plex:t1", decision?.targetTrackId)
        assertEquals(0, decision?.targetTrackIndex)
    }

    @Test
    fun `cross track navigation selects canonical target track without playBook semantics`() {
        val decision = decide("Three", 25_000L, ChapterNavigationDirection.NEXT)

        assertFalse(decision?.sameTrack == true)
        assertEquals("plex:t2", decision?.targetTrackId)
        assertEquals(1, decision?.targetTrackIndex)
        assertEquals(30_000L, decision?.targetBookPositionMs)
    }

    private fun decide(
        chapterTitle: String,
        positionMs: Long,
        direction: ChapterNavigationDirection,
    ): ChapterNavigationDecision? {
        val current = chapters.first { it.title == chapterTitle }
        return CanonicalChapterNavigator.decide(
            chapters = chapters,
            tracks = tracks,
            currentTrackId = current.trackId,
            currentTrackPositionMs = positionMs,
            direction = direction,
            currentChapter = current,
        )
    }

    private fun chapter(
        title: String,
        index: Long,
        trackId: String,
        start: Long,
        end: Long,
    ) = Chapter(
        title = title,
        id = index,
        index = index,
        discNumber = 1,
        startTimeOffset = start,
        endTimeOffset = end,
        trackId = trackId,
        bookId = "plex:b",
    )

    private fun physicalChapter(
        trackId: String,
        index: Long,
        start: Long,
        end: Long,
    ) = Chapter(
        title = "Chapter $index",
        id = 532L,
        index = index,
        startTimeOffset = start,
        endTimeOffset = end,
        trackId = trackId,
        bookId = "plex:physical-book",
    )
}
