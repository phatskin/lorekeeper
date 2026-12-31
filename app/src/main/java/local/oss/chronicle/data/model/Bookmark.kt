package local.oss.chronicle.data.model

import androidx.room.Entity
import androidx.room.PrimaryKey

/** A local, track-relative playback marker for an audiobook. */
@Entity(
    tableName = "Bookmark",
    indices = [
        androidx.room.Index(value = ["bookId"]),
        androidx.room.Index(value = ["trackId"]),
    ],
)
data class Bookmark(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val bookId: String,
    val trackId: String,
    val positionMs: Long,
    val title: String = "",
    val note: String = "",
    val createdAt: Long = System.currentTimeMillis(),
)
