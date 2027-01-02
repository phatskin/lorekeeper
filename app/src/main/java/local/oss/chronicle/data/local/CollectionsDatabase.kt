package local.oss.chronicle.data.local

import android.content.Context
import androidx.lifecycle.LiveData
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import local.oss.chronicle.data.model.Collection

private const val COLLECTIONS_DATABASE_NAME = "collections_db"

private lateinit var INSTANCE: CollectionsDatabase

fun getCollectionsDatabase(context: Context): CollectionsDatabase {
    synchronized(CollectionsDatabase::class.java) {
        if (!::INSTANCE.isInitialized) {
            INSTANCE =
                Room.databaseBuilder(
                    context.applicationContext,
                    CollectionsDatabase::class.java,
                    COLLECTIONS_DATABASE_NAME,
                ).addMigrations(COLLECTIONS_MIGRATION_1_2).build()
        }
    }
    return INSTANCE
}

val COLLECTIONS_MIGRATION_1_2 =
    object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // Legacy rows have no trustworthy account/server/library ownership. Quarantine only
            // this collection cache and rebuild it from the authorized Plex response.
            db.execSQL(
                """
                CREATE TABLE Collection_new (
                    id INTEGER NOT NULL,
                    scopeKey TEXT NOT NULL,
                    accountId TEXT NOT NULL,
                    serverId TEXT NOT NULL,
                    libraryId TEXT NOT NULL,
                    source INTEGER NOT NULL,
                    title TEXT NOT NULL,
                    childCount INTEGER NOT NULL,
                    sortType TEXT NOT NULL,
                    isCached INTEGER NOT NULL,
                    thumb TEXT NOT NULL,
                    childIds TEXT NOT NULL,
                    membershipState TEXT NOT NULL,
                    membershipUpdatedAt INTEGER NOT NULL,
                    PRIMARY KEY(scopeKey, id)
                )
                """.trimIndent(),
            )
            db.execSQL("DROP TABLE Collection")
            db.execSQL("ALTER TABLE Collection_new RENAME TO Collection")
            db.execSQL(
                "CREATE INDEX index_Collection_accountId_serverId_libraryId " +
                    "ON Collection(accountId, serverId, libraryId)",
            )
        }
    }

@Database(entities = [Collection::class], version = 2, exportSchema = true)
abstract class CollectionsDatabase : RoomDatabase() {
    abstract val collectionsDao: CollectionsDao
}

@Dao
interface CollectionsDao {
    @Query("SELECT * FROM Collection WHERE scopeKey IN (:scopeKeys) ORDER BY title")
    fun getAllRows(scopeKeys: List<String>): LiveData<List<Collection>>

    @Query("SELECT * FROM Collection WHERE scopeKey = :scopeKey AND id = :id LIMIT 1")
    fun getCollection(scopeKey: String, id: Int): LiveData<Collection?>

    @Query("SELECT * FROM Collection WHERE scopeKey = :scopeKey AND id = :collectionId LIMIT 1")
    suspend fun getCollectionAsync(scopeKey: String, collectionId: Int): Collection?

    @Query("SELECT * FROM Collection WHERE scopeKey = :scopeKey")
    suspend fun getCollectionsForScope(scopeKey: String): List<Collection>

    @Query("SELECT Count(id) FROM Collection WHERE scopeKey IN (:scopeKeys)")
    fun countCollections(scopeKeys: List<String>): LiveData<Long>

    @Query("DELETE FROM Collection WHERE scopeKey = :scopeKey")
    suspend fun clearScope(scopeKey: String)

    @Query("DELETE FROM Collection")
    suspend fun clearAll()

    @Query("DELETE FROM Collection WHERE scopeKey = :scopeKey AND id NOT IN (:ids)")
    suspend fun deleteMissing(scopeKey: String, ids: List<Int>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertAll(rows: List<Collection>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun update(collection: Collection)

    @Transaction
    suspend fun reconcileScope(scopeKey: String, rows: List<Collection>) {
        if (rows.isEmpty()) {
            clearScope(scopeKey)
        } else {
            deleteMissing(scopeKey, rows.map { it.id })
            insertAll(rows)
        }
    }
}
