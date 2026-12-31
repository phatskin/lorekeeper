package local.oss.chronicle.features.player

import local.oss.chronicle.data.model.MediaItemTrack
import local.oss.chronicle.data.sources.plex.DownloadedMediaIntegrity
import java.io.File

/**
 * The concrete source selected for a track before a Media3 source is constructed.
 *
 * Keeping this distinction typed prevents local playback from accidentally flowing through the
 * Plex URL/resolver path merely because a track has a library ID.
 */
sealed interface PlaybackSource {
    val trackId: String
    val uri: String

    data class LocalFile(
        override val trackId: String,
        val file: File,
    ) : PlaybackSource {
        override val uri: String
            get() = file.toURI().toString()
    }

    data class RemoteUrl(
        override val trackId: String,
        override val uri: String,
    ) : PlaybackSource

    /** A missing local track that cannot use a remote fallback in the current network state. */
    data class UnavailableOffline(
        override val trackId: String,
    ) : PlaybackSource {
        // Deliberately non-networkable. Media3 will only open this item if the user reaches it.
        override val uri: String
            get() = "chronicle-unavailable-offline://$trackId"
    }

    /** A local file exists but failed the integrity contract and must not reach Media3. */
    data class IncompleteLocal(
        override val trackId: String,
        val integrity: DownloadedMediaIntegrity.Status,
    ) : PlaybackSource {
        // Deliberately non-networkable. The callback surfaces a repair/retry error before source
        // construction; this URI is only a defensive sentinel for any later queue inspection.
        override val uri: String
            get() = "chronicle-incomplete-download://$trackId"
    }
}

data class CacheReconciliation(
    val trackId: String,
    val cached: Boolean,
)

data class LocalPlaybackCandidate(
    val track: MediaItemTrack,
    val localFile: File?,
    val databaseCached: Boolean,
    val fileExists: Boolean,
    val fileReadable: Boolean,
    val fileNonEmpty: Boolean,
    val integrity: DownloadedMediaIntegrity.Status = DownloadedMediaIntegrity.Status.MISSING,
    val authoritativeReferencePresent: Boolean = false,
    val authoritativeInvalid: Boolean = false,
)

/** Filesystem-backed classification performed before any remote URL work. */
data class LocalPlaybackPlan(
    val candidates: List<LocalPlaybackCandidate>,
    val cacheReconciliations: List<CacheReconciliation>,
) {
    val tracks: List<MediaItemTrack>
        get() = candidates.map { it.track }

    val remoteTracks: List<MediaItemTrack>
        get() = candidates.filter { it.localFile == null }.map { it.track }
}

data class PlannedTrackSource(
    val track: MediaItemTrack,
    val source: PlaybackSource,
)

data class PlaybackSourcePlan(
    val requestId: Long,
    val bookId: String,
    val entries: List<PlannedTrackSource>,
) {
    val localCount: Int
        get() = entries.count { it.source is PlaybackSource.LocalFile }

    val remoteCount: Int
        get() = entries.count { it.source is PlaybackSource.RemoteUrl }

    val unavailableOfflineCount: Int
        get() = entries.count { it.source is PlaybackSource.UnavailableOffline }

    val incompleteLocalCount: Int
        get() = entries.count { it.source is PlaybackSource.IncompleteLocal }

    val isAllLocal: Boolean
        get() = entries.isNotEmpty() && localCount == entries.size

    val isAllRemote: Boolean
        get() = entries.isNotEmpty() && remoteCount == entries.size

    val isMixed: Boolean
        get() = localCount > 0 && (remoteCount > 0 || unavailableOfflineCount > 0 || incompleteLocalCount > 0)
}
