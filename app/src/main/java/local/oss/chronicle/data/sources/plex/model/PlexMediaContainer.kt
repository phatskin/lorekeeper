package local.oss.chronicle.data.sources.plex.model

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import local.oss.chronicle.data.model.Audiobook
import local.oss.chronicle.data.model.Collection
import local.oss.chronicle.data.model.MediaItemTrack

@JsonClass(generateAdapter = true)
data class PlexMediaContainerWrapper(
    @Json(name = "MediaContainer") val plexMediaContainer: PlexMediaContainer,
)

@JsonClass(generateAdapter = true)
data class PlexMediaContainer(
    val playQueueSelectedItemID: Long = -1,
    @Json(name = "Directory")
    val plexDirectories: List<PlexDirectory> = emptyList(),
    @Json(name = "Metadata")
    val metadata: List<PlexDirectory> = emptyList(),
    val mediaProvider: MediaProvider? = null,
    val devices: List<PlexServer> = emptyList(),
    val size: Long = 0,
    val totalSize: Long = 0,
    val offset: Long = 0,
)

@JsonClass(generateAdapter = true)
data class PlexGenre(val tag: String = "")

fun PlexMediaContainer.asAudiobooks(libraryId: String): List<Audiobook> {
    return metadata.map { Audiobook.from(it, libraryId) }
}

fun PlexMediaContainer.asTrackList(libraryId: String): List<MediaItemTrack> {
    return metadata.asMediaItemTracks(libraryId)
}

fun PlexMediaContainer.asCollections(
    accountId: String = Collection.LEGACY_SCOPE,
    serverId: String = Collection.LEGACY_SCOPE,
    libraryId: String = Collection.LEGACY_SCOPE,
): List<Collection> {
    // Some Plex versions use Directory for collection responses. Prefer Metadata, but accept the
    // equivalent shape without weakening the normal audiobook parser.
    val entries = metadata.ifEmpty { plexDirectories }
    return entries.mapNotNull { directory ->
        runCatching { Collection.from(directory, accountId, serverId, libraryId) }.getOrNull()
    }
}
