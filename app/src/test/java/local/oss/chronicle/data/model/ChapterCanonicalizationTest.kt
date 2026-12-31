package local.oss.chronicle.data.model

import local.oss.chronicle.features.player.PlaybackState
import org.junit.Assert.assertEquals
import org.junit.Test

class ChapterCanonicalizationTest {
    @Test
    fun `canonical order is physical track major when chapter indexes restart`() {
        val tracks =
            listOf(
                MediaItemTrack(id = "plex:166552", index = 1, discNumber = 1),
                MediaItemTrack(id = "plex:166553", index = 2, discNumber = 1),
                MediaItemTrack(id = "plex:166554", index = 3, discNumber = 1),
            )
        val chapters =
            listOf(
                physicalChapter("plex:166552", 1L, 0L, 100L, "Chapter 1"),
                physicalChapter("plex:166553", 1L, 0L, 100L, "Chapter 1"),
                physicalChapter("plex:166554", 1L, 0L, 100L, "Chapter 1"),
                physicalChapter("plex:166552", 2L, 100L, 200L, "Chapter 2"),
                physicalChapter("plex:166553", 2L, 100L, 200L, "Chapter 2"),
                physicalChapter("plex:166554", 2L, 100L, 200L, "Chapter 2"),
            )

        val canonical = chapters.normalizeCanonical(trackOrder = tracks).chapters

        assertEquals(
            listOf("plex:166552", "plex:166552", "plex:166553", "plex:166553", "plex:166554", "plex:166554"),
            canonical.map { it.trackId },
        )
        assertEquals(listOf(1L, 2L, 1L, 2L, 1L, 2L), canonical.map { it.index })
    }

    @Test
    fun `reused Plex ids and repeated titles remain distinct by interval`() {
        val tracks = listOf(
            MediaItemTrack(id = "plex:track-1", index = 1, duration = 1_000L),
            MediaItemTrack(id = "plex:track-2", index = 2, duration = 1_000L),
        )
        val chapters = listOf(
            physicalChapter("plex:track-2", 1L, 0L, 400L, "Chapter 1"),
            physicalChapter("plex:track-1", 1L, 0L, 300L, "Chapter 1"),
            physicalChapter("plex:track-1", 2L, 300L, 700L, "Chapter 1"),
        )

        val canonical = chapters.normalizeCanonical(trackOrder = tracks).chapters

        assertEquals(3, canonical.size)
        assertEquals(listOf("plex:track-1", "plex:track-1", "plex:track-2"), canonical.map { it.trackId })
        assertEquals(listOf(0L, 300L, 0L), canonical.map { it.startTimeOffset })
        assertEquals(3, canonical.map { it.canonicalIdentity() }.toSet().size)
    }

    @Test
    fun `multiple discs order by disc then track index`() {
        val tracks = listOf(
            MediaItemTrack(id = "plex:d2", index = 1, discNumber = 2),
            MediaItemTrack(id = "plex:d1t2", index = 2, discNumber = 1),
            MediaItemTrack(id = "plex:d1t1", index = 1, discNumber = 1),
        )
        val chapters = tracks.map { physicalChapter(it.id, 1L, 0L, 100L, "Chapter 1", it.discNumber) }

        val canonical = chapters.normalizeCanonical(trackOrder = tracks).chapters

        assertEquals(listOf("plex:d1t1", "plex:d1t2", "plex:d2"), canonical.map { it.trackId })
    }

    @Test
    fun `missing or duplicate track indexes use deterministic physical list fallback`() {
        val tracks = listOf(
            MediaItemTrack(id = "plex:a", index = 0, discNumber = 1),
            MediaItemTrack(id = "plex:b", index = 1, discNumber = 1),
            MediaItemTrack(id = "plex:c", index = 1, discNumber = 1),
        )
        val chapters = tracks.map { physicalChapter(it.id, 1L, 0L, 100L, "Chapter 1") }

        val first = chapters.normalizeCanonical(trackOrder = tracks).chapters
        val second = chapters.reversed().normalizeCanonical(trackOrder = tracks).chapters

        assertEquals(listOf("plex:a", "plex:b", "plex:c"), first.map { it.trackId })
        assertEquals(first.map { it.canonicalIdentity() }, second.map { it.canonicalIdentity() })
    }

    @Test
    fun `fallback chapters use track relative coordinates`() {
        val tracks = listOf(
            MediaItemTrack(id = "plex:first", index = 1, duration = 10_000L),
            MediaItemTrack(id = "plex:second", index = 2, duration = 20_000L),
        )

        val fallback = tracks.asChapterList("plex:book")

        assertEquals(listOf(0L, 0L), fallback.map { it.startTimeOffset })
        assertEquals(listOf(10_000L, 20_000L), fallback.map { it.endTimeOffset })
        assertEquals(listOf("plex:first", "plex:second"), fallback.map { it.trackId })
    }

    @Test
    fun `canonical order survives serialized Room style reload`() {
        val tracks = listOf(
            MediaItemTrack(id = "plex:first", index = 1),
            MediaItemTrack(id = "plex:second", index = 2),
        )
        val source = listOf(
            physicalChapter("plex:second", 1L, 0L, 100L, "Chapter 1"),
            physicalChapter("plex:first", 1L, 0L, 100L, "Chapter 1"),
        )
        val converter = ChapterListConverter()

        val reloaded = converter.toChapterList(converter.toString(source))

        assertEquals(
            listOf("plex:first", "plex:second"),
            reloaded.normalizeCanonical(trackOrder = tracks).chapters.map { it.trackId },
        )
    }

    @Test
    fun `current chapter detection remains track relative after crossing tracks`() {
        val tracks = listOf(
            MediaItemTrack(id = "plex:first", index = 1, duration = 20_000L),
            MediaItemTrack(id = "plex:second", index = 2, duration = 20_000L),
        )
        val chapters = listOf(
            physicalChapter("plex:second", 1L, 0L, 10_000L, "Chapter 1"),
            physicalChapter("plex:first", 1L, 0L, 10_000L, "Chapter 1"),
        )
        val state = PlaybackState.fromAudiobook(
            audiobook = Audiobook(id = "plex:book", libraryId = "plex:library", source = 1L),
            tracks = tracks,
            chapters = chapters,
            startTrackIndex = 1,
            startPositionMs = 5_000L,
        )

        assertEquals("plex:second", state.currentChapter?.trackId)
        assertEquals(1L, state.currentChapter?.index)
        assertEquals(1, state.currentChapterIndex)
    }

    @Test
    fun `duplicate logical records collapse to one canonical chapter`() {
        val chapters =
            listOf(
                chapter(title = "Chapter 8", index = 8L, start = 100L, end = 200L),
                chapter(title = "Chapter 8", index = 8L, start = 100L, end = 200L),
                chapter(title = "Chapter 9", index = 9L, start = 200L, end = 300L),
            )

        val result = chapters.normalizeCanonical()

        assertEquals(3, result.inputCount)
        assertEquals(2, result.chapters.size)
        assertEquals(1, result.duplicatesRemoved)
        assertEquals(listOf("Chapter 8", "Chapter 9"), result.chapters.map { it.title })
    }

    @Test
    fun `repeated titles at different offsets remain separate`() {
        val result =
            listOf(
                chapter(title = "Interlude", index = 3L, start = 100L, end = 150L),
                chapter(title = "Interlude", index = 4L, start = 250L, end = 300L),
            ).normalizeCanonical()

        assertEquals(2, result.chapters.size)
        assertEquals(listOf(100L, 250L), result.chapters.map { it.startTimeOffset })
    }

    @Test
    fun `legacy embedded duplicate data is normalized by the Room converter`() {
        val converter = ChapterListConverter()
        val duplicate = chapter(title = "Chapter 8", index = 8L, start = 100L, end = 200L)
        val encoded = converter.toString(listOf(duplicate, duplicate))

        val restored = converter.toChapterList(encoded)

        assertEquals(1, restored.size)
        assertEquals("Chapter 8", restored.single().title)
    }

    @Test
    fun `playback receives the same canonical sequence as the book`() {
        val duplicate = chapter(title = "Chapter 8", index = 8L, start = 100L, end = 200L)
        val book =
            Audiobook(
                id = "plex:book",
                libraryId = "plex:library",
                source = 1L,
                chapters = listOf(duplicate, duplicate, chapter(title = "Chapter 9", index = 9L, start = 200L, end = 300L)),
            )

        val state =
            PlaybackState.fromAudiobook(
                audiobook = book,
                tracks = listOf(MediaItemTrack(id = "plex:track", libraryId = "plex:library")),
                chapters = book.chapters,
            )

        assertEquals(book, state.audiobook)
        assertEquals(listOf("Chapter 8", "Chapter 9"), state.chapters.map { it.title })
    }

    @Test
    fun `canonical sequence has one current chapter and advances once`() {
        val duplicate = chapter(title = "Chapter 8", index = 8L, start = 100L, end = 200L)
        val canonical =
            listOf(
                duplicate,
                duplicate,
                chapter(title = "Chapter 9", index = 9L, start = 200L, end = 300L),
            ).normalizeCanonical().chapters

        assertEquals("Chapter 8", canonical.getChapterAt("plex:track", 150L).title)
        assertEquals(1, canonical.count { 150L in it.startTimeOffset until it.endTimeOffset })
        assertEquals(listOf("Chapter 8", "Chapter 9"), canonical.map { it.title })
        assertEquals("Chapter 8", canonical[canonical.indexOfFirst { it.title == "Chapter 9" } - 1].title)
    }

    private fun chapter(
        title: String,
        index: Long,
        start: Long,
        end: Long,
    ) =
        Chapter(
            title = title,
            id = 471L,
            index = index,
            startTimeOffset = start,
            endTimeOffset = end,
            trackId = "plex:track",
            bookId = "plex:book",
        )

    private fun physicalChapter(
        trackId: String,
        index: Long,
        start: Long,
        end: Long,
        title: String,
        discNumber: Int = 1,
    ) =
        Chapter(
            title = title,
            id = 532L,
            index = index,
            discNumber = discNumber,
            startTimeOffset = start,
            endTimeOffset = end,
            trackId = trackId,
            bookId = "plex:book",
        )
}
