package local.oss.chronicle.data.local

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import junit.framework.TestCase.assertEquals
import org.junit.After
import org.junit.Before
import org.junit.Test
import local.oss.chronicle.data.model.Bookmark
import local.oss.chronicle.getOrAwaitValue

class BookmarkDatabaseTest {
    private lateinit var database: BookmarkDatabase

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            BookmarkDatabase::class.java,
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun bookmarkCrudPersistsTrackRelativePosition() {
        val dao = database.bookmarkDao
        val id = kotlinx.coroutines.runBlocking {
            dao.insert(Bookmark(bookId = "plex:book", trackId = "plex:track-2", positionMs = 42_000L))
        }
        val inserted = kotlinx.coroutines.runBlocking {
            dao.getForBook("plex:book").getOrAwaitValue().single()
        }
        assertEquals(id, inserted.id)
        assertEquals("plex:track-2", inserted.trackId)
        assertEquals(42_000L, inserted.positionMs)

        kotlinx.coroutines.runBlocking {
            dao.update(inserted.copy(title = "Edited", note = "Remember this"))
            dao.delete(inserted)
        }
    }
}
