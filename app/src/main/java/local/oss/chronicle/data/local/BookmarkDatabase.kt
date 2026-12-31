package local.oss.chronicle.data.local

import android.content.Context
import androidx.lifecycle.LiveData
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import local.oss.chronicle.data.model.Bookmark

private const val BOOKMARK_DATABASE_NAME = "bookmark_db"

private lateinit var INSTANCE: BookmarkDatabase

fun getBookmarkDatabase(context: Context): BookmarkDatabase {
    synchronized(BookmarkDatabase::class.java) {
        if (!::INSTANCE.isInitialized) {
            INSTANCE = Room.databaseBuilder(
                context.applicationContext,
                BookmarkDatabase::class.java,
                BOOKMARK_DATABASE_NAME,
            ).build()
        }
    }
    return INSTANCE
}

@Database(entities = [Bookmark::class], version = 1, exportSchema = true)
abstract class BookmarkDatabase : RoomDatabase() {
    abstract val bookmarkDao: BookmarkDao
}

@Dao
interface BookmarkDao {
    @Query("SELECT * FROM Bookmark WHERE bookId = :bookId ORDER BY createdAt DESC, id DESC")
    fun getForBook(bookId: String): LiveData<List<Bookmark>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(bookmark: Bookmark): Long

    @Update
    suspend fun update(bookmark: Bookmark)

    @Delete
    suspend fun delete(bookmark: Bookmark)
}
