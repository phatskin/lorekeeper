package local.oss.chronicle.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase

/** Durable synchronization metadata. Playback progress itself remains in BookDatabase/TrackDatabase. */
@Entity(
    tableName = "progress_sync_state",
    indices = [
        Index(value = ["serverId", "accountId", "libraryId", "trackId"], unique = true),
        Index(value = ["requestState"]),
    ],
)
data class ProgressSyncStateEntity(
    @PrimaryKey val syncKey: String,
    val serverId: String = "",
    val accountId: String = "",
    val libraryId: String = "",
    val bookId: String = "",
    val trackId: String = "",
    val localPositionMs: Long = 0L,
    val localBookPositionMs: Long = 0L,
    val localActivityAtMs: Long = 0L,
    val intentRevision: Long = 0L,
    val pendingIntentRevision: Long? = null,
    val pendingPositionMs: Long? = null,
    val pendingBookPositionMs: Long? = null,
    val pendingPlaybackState: String? = null,
    val pendingWriteSource: String? = null,
    val verifyAfterWrite: Boolean = false,
    val requestState: String = "PENDING",
    val dispatchedAtMs: Long? = null,
    val acknowledgedAtMs: Long? = null,
    val remotePositionMs: Long? = null,
    val remoteOffsetProvenance: String = "UNAVAILABLE",
    val remoteActivityAtMs: Long? = null,
    val remoteObservedAtMs: Long? = null,
    val lastVerifiedPositionMs: Long? = null,
    val lastVerifiedAtMs: Long? = null,
    val lastVerifiedIntentRevision: Long? = null,
    val lastAttemptAtMs: Long? = null,
    val lastSuccessfulVerificationAtMs: Long? = null,
    val reconciliationStatus: String = "NO_BASELINE",
    val failureCount: Int = 0,
    val recoveryCount: Int = 0,
    val updatedAtMs: Long = 0L,
)

@Entity(
    tableName = "progress_conflict_ledger",
    indices = [Index(value = ["identity"], unique = true)],
)
data class ProgressConflictLedgerEntity(
    @PrimaryKey val identity: String,
    val remotePositionMs: Long,
    val remoteUpdatedAtMs: Long?,
    val fingerprint: String,
    val choice: String,
    val resolvedAtMs: Long,
)

@androidx.room.Dao
interface ProgressSyncStateDao {
    @Query("SELECT * FROM progress_sync_state WHERE syncKey = :syncKey LIMIT 1")
    suspend fun get(syncKey: String): ProgressSyncStateEntity?

    @Query(
        "SELECT * FROM progress_sync_state " +
            "WHERE requestState IN ('PENDING', 'DISPATCHED', 'FAILED', 'VERIFICATION_UNAVAILABLE') " +
            "OR (requestState = 'ACKNOWLEDGED' AND verifyAfterWrite = 1) " +
            "ORDER BY updatedAtMs ASC",
    )
    suspend fun getRecoveryCandidates(): List<ProgressSyncStateEntity>

    @Query(
        "SELECT * FROM progress_sync_state " +
            "WHERE libraryId = :libraryId AND trackId = :trackId " +
            "ORDER BY updatedAtMs DESC LIMIT 1",
    )
    suspend fun getByLibraryAndTrack(
        libraryId: String,
        trackId: String,
    ): ProgressSyncStateEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(state: ProgressSyncStateEntity)
}

@androidx.room.Dao
interface ProgressConflictLedgerDao {
    @Query("SELECT * FROM progress_conflict_ledger WHERE identity = :identity LIMIT 1")
    suspend fun get(identity: String): ProgressConflictLedgerEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: ProgressConflictLedgerEntity)
}

@Database(
    entities = [ProgressSyncStateEntity::class, ProgressConflictLedgerEntity::class],
    version = 1,
    exportSchema = true,
)
abstract class ProgressSyncDatabase : RoomDatabase() {
    abstract fun progressSyncStateDao(): ProgressSyncStateDao

    abstract fun progressConflictLedgerDao(): ProgressConflictLedgerDao

    companion object {
        private const val DATABASE_NAME = "chronicle_progress_sync.db"

        @Volatile
        private var INSTANCE: ProgressSyncDatabase? = null

        fun getInstance(context: Context): ProgressSyncDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    ProgressSyncDatabase::class.java,
                    DATABASE_NAME,
                ).build().also { INSTANCE = it }
            }
    }
}
