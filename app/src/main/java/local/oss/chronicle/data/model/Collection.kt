package local.oss.chronicle.data.model

import androidx.room.Entity
import androidx.room.Index
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import com.squareup.moshi.Types
import local.oss.chronicle.application.Injector
import local.oss.chronicle.data.sources.MediaSource
import local.oss.chronicle.data.sources.SourceManager
import local.oss.chronicle.data.sources.plex.PlexMediaSource
import local.oss.chronicle.data.sources.plex.model.PlexDirectory

@TypeConverters(CollectionIdConverter::class)
@Entity(
    primaryKeys = ["scopeKey", "id"],
    indices = [Index(value = ["accountId", "serverId", "libraryId"])],
)
data class Collection(
    val id: Int,
    /** Stable account/server/library scope for this Plex collection. */
    val scopeKey: String = LEGACY_SCOPE,
    val accountId: String = LEGACY_SCOPE,
    val serverId: String = LEGACY_SCOPE,
    val libraryId: String = LEGACY_SCOPE,
    /** Unique long representing a [MediaSource] in [SourceManager] */
    val source: Long,
    val title: String,
    val childCount: Long = 0L,
    val sortType: SortType = SortType.RELEASE_DATE,
    val isCached: Boolean = false,
    val thumb: String = "",
    val childIds: List<Long> = emptyList(),
    /** RESOLVED, EMPTY, or UNRESOLVED when Plex did not provide trustworthy children. */
    val membershipState: String = MEMBERSHIP_UNRESOLVED,
    val membershipUpdatedAt: Long = 0L,
) {
    companion object {
        const val LEGACY_SCOPE = "legacy:unscoped"
        const val MEMBERSHIP_RESOLVED = "RESOLVED"
        const val MEMBERSHIP_EMPTY = "EMPTY"
        const val MEMBERSHIP_UNRESOLVED = "UNRESOLVED"
        const val MEMBERSHIP_STALE = "STALE"

        /** Length-prefixing prevents collisions if an identity contains the separator. */
        fun scopeKeyFor(
            accountId: String,
            serverId: String,
            libraryId: String,
        ): String = listOf(accountId, serverId, libraryId).joinToString("") { "${it.length}:$it" }

        fun from(
            dir: PlexDirectory,
            accountId: String = LEGACY_SCOPE,
            serverId: String = LEGACY_SCOPE,
            libraryId: String = LEGACY_SCOPE,
        ) =
            Collection(
                id = dir.ratingKey.toInt(),
                scopeKey = scopeKeyFor(accountId, serverId, libraryId),
                accountId = accountId,
                serverId = serverId,
                libraryId = libraryId,
                source = PlexMediaSource.MEDIA_SOURCE_ID_PLEX,
                title = dir.title,
                childCount = dir.childCount,
                sortType = SortType.fromPlexCode(dir.collectionSort.toInt()),
                thumb = dir.thumb,
            )

        val PLEX_COLLECTION_SORT_TYPE_RELEASE_DATE = 0
        val PLEX_COLLECTION_SORT_TYPE_ALPHABETICAL = 1
        val PLEX_COLLECTION_SORT_TYPE_CUSTOM = 2
    }

    enum class SortType {
        RELEASE_DATE,
        ALPHABETICAL,
        CUSTOM,
        ;

        companion object {
            fun fromPlexCode(plexCode: Int?): SortType {
                return when (plexCode) {
                    PLEX_COLLECTION_SORT_TYPE_RELEASE_DATE -> RELEASE_DATE
                    PLEX_COLLECTION_SORT_TYPE_ALPHABETICAL -> ALPHABETICAL
                    PLEX_COLLECTION_SORT_TYPE_CUSTOM -> CUSTOM
                    else -> RELEASE_DATE
                }
            }
        }
    }
}

class CollectionIdConverter {
    private val stringType = Types.newParameterizedType(List::class.java, String::class.java)
    private val stringsAdapter = Injector.get().moshi().adapter<List<String>>(stringType)

    @TypeConverter
    fun fromList(value: List<Long>): String {
        return stringsAdapter.toJson(value.map { it.toString() })
    }

    @TypeConverter
    fun toList(value: String): List<Long> {
        if (value.isEmpty()) {
            return emptyList()
        }
        return stringsAdapter.fromJson(value)
            ?.map { it.toLong() }
            ?: emptyList()
    }
}
