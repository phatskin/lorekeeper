package local.oss.chronicle.features.library

import local.oss.chronicle.data.model.Audiobook
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AudiobookDiffCallbackTest {
    private val callback = AudiobookDiffCallback()
    private val book = Audiobook(
        id = "plex:book:1",
        libraryId = "plex:library:1",
        source = 1L,
        title = "Book",
        thumb = "/library/metadata/1/thumb",
        duration = 60_000L,
    )

    @Test
    fun `progress-only changes use a payload instead of rebinding artwork`() {
        val updated = book.copy(progress = 12_000L)

        assertEquals(AudiobookAdapter.PROGRESS_PAYLOAD, callback.getChangePayload(book, updated))
    }

    @Test
    fun `artwork changes request a normal item rebind`() {
        val updated = book.copy(thumb = "/library/metadata/2/thumb")

        assertNull(callback.getChangePayload(book, updated))
    }
}
