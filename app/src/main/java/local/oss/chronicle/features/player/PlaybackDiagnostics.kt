package local.oss.chronicle.features.player

import androidx.media3.common.PlaybackException
import local.oss.chronicle.data.sources.plex.DownloadedMediaIntegrity

/** Bounded, path-free diagnostics for Media3 playback failures. */
object PlaybackDiagnostics {
    fun format(
        error: PlaybackException,
        trackId: String?,
        source: PlaybackSource?,
        integrity: DownloadedMediaIntegrity.Inspection? = null,
    ): String {
        val local = source is PlaybackSource.LocalFile || source is PlaybackSource.IncompleteLocal
        val file = (source as? PlaybackSource.LocalFile)?.file
        val filePresent =
            integrity?.status?.let { it != DownloadedMediaIntegrity.Status.MISSING } ?: (file?.exists() == true)
        val fileReadable =
            integrity?.status?.let {
                it != DownloadedMediaIntegrity.Status.MISSING && it != DownloadedMediaIntegrity.Status.UNREADABLE
            } ?: (file?.canRead() == true)
        val actualBytes = integrity?.actualBytes ?: file?.takeIf { it.exists() }?.length()
        val expectedBytesKnown = integrity?.expectedBytesKnown ?: false
        val sizeMatches = integrity?.sizeMatches?.toString() ?: "unknown"
        val dataSourceType =
            when (source) {
                is PlaybackSource.LocalFile -> "LOCAL_FILE"
                is PlaybackSource.RemoteUrl -> "REMOTE_URL"
                is PlaybackSource.IncompleteLocal -> "INCOMPLETE_LOCAL"
                is PlaybackSource.UnavailableOffline -> "UNAVAILABLE_OFFLINE"
                null -> "UNKNOWN"
            }
        return "[PlaybackDiagnostics] " +
            "trackId=${safeId(trackId)} " +
            "errorCode=${error.errorCode} " +
            "errorCodeName=${error.errorCodeName} " +
            "exceptionClass=${error::class.java.simpleName} " +
            "causeClass=${error.cause?.javaClass?.simpleName ?: "none"} " +
            "rendererIndex=unknown " +
            "dataSourceType=$dataSourceType " +
            "localOrRemote=${if (local) "LOCAL" else "REMOTE"} " +
            "filePresent=$filePresent " +
            "fileReadable=$fileReadable " +
            "actualBytes=${actualBytes ?: "unknown"} " +
            "expectedBytesKnown=$expectedBytesKnown " +
            "sizeMatches=$sizeMatches " +
            "integrity=${integrity?.status ?: "unknown"}"
    }

    private fun safeId(trackId: String?): String =
        trackId?.substringAfterLast(':')?.take(80) ?: "unknown"
}
