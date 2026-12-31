package local.oss.chronicle.features.home

import local.oss.chronicle.data.model.Audiobook
import local.oss.chronicle.features.download.DownloadState
import local.oss.chronicle.features.download.DownloadStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomePresentationTest {
    private val book = Audiobook("plex:1", "library", 1L, title = "Book", isCached = true)

    @Test
    fun `dismissed book is filtered without changing stored book`() {
        assertEquals(emptyList<Audiobook>(), HomePresentation.continueListeningBooks(listOf(book), setOf(book.id), false))
        assertEquals(book, HomePresentation.continueListeningBooks(listOf(book), emptySet(), false).single())
    }

    @Test
    fun `offline continue listening keeps only cached books`() {
        val remote = book.copy(id = "plex:2", isCached = false)
        assertEquals(listOf(book), HomePresentation.continueListeningBooks(listOf(book, remote), emptySet(), true))
    }

    @Test
    fun `chapter one restart remains eligible while completed book remains excluded`() {
        assertTrue(HomePresentation.qualifiesForContinueListening(1L, 0L, 1_000_000L))
        assertFalse(HomePresentation.qualifiesForContinueListening(1L, 900_000L, 1_000_000L))
    }

    @Test
    fun `active downloads include queued paused and waiting books for the downloads section`() {
        val queued = book.copy(id = "plex:queued")
        val paused = book.copy(id = "plex:paused")
        val waiting = book.copy(id = "plex:waiting")
        val states = mapOf(
            queued.id to DownloadState(queued.id, DownloadStatus.QUEUED),
            paused.id to DownloadState(paused.id, DownloadStatus.PAUSED),
            waiting.id to DownloadState(waiting.id, DownloadStatus.WAITING_NETWORK),
        )

        assertEquals(
            listOf(queued, paused, waiting),
            HomePresentation.activeBooks(listOf(queued, paused, waiting), states),
        )
    }
}
