package local.oss.chronicle.data.sources.plex

import com.tonyodev.fetch2.Download
import local.oss.chronicle.data.model.MediaItemTrack
import java.io.File
import java.net.URI

/**
 * Resolves the relationship between a Fetch row and a persisted Chronicle track.
 *
 * Fetch writes new requests to Chronicle's same-directory staging name. That name intentionally
 * differs from the permanent cached filename, so matching only the latter loses completed rows
 * during verification and can cause a second request for the same track.
 */
internal object FetchDownloadTrackMatcher {
    enum class MatchReason { STAGING_DESTINATION, CANONICAL_DESTINATION, MEDIA_PATH, NONE }

    fun matchReason(
        download: Download,
        track: MediaItemTrack,
        canonical: File,
    ): MatchReason {
        val destinations = destinationCandidates(download)
        if (destinations.any { it.absolutePath == canonical.absolutePath }) {
            return MatchReason.CANONICAL_DESTINATION
        }
        val stagingPrefix = ".${canonical.name}.chronicle-part-"
        if (destinations.any {
                it.parentFile?.absolutePath == canonical.parentFile?.absolutePath &&
                    it.name.startsWith(stagingPrefix)
            }
        ) {
            return MatchReason.STAGING_DESTINATION
        }

        val trackPath = normalizedPath(track.media)
        val downloadPath = normalizedPath(download.url)
        if (trackPath.isNotEmpty() &&
            (downloadPath == trackPath || downloadPath.endsWith("/$trackPath"))
        ) {
            return MatchReason.MEDIA_PATH
        }
        return MatchReason.NONE
    }

    fun matches(
        download: Download,
        track: MediaItemTrack,
        canonical: File,
    ): Boolean = matchReason(download, track, canonical) != MatchReason.NONE

    /** Returns the real file when it exists, while retaining the Fetch destination as a fallback. */
    fun destinationFile(download: Download): File? {
        val candidates = destinationCandidates(download)
        return candidates.firstOrNull(File::isFile) ?: candidates.firstOrNull()
    }

    private fun destinationCandidates(download: Download): List<File> = buildList {
        fileFromString(download.file)?.let(::add)
        download.fileUri
            ?.takeIf { it.scheme.equals("file", ignoreCase = true) }
            ?.path
            ?.takeIf { it.isNotBlank() }
            ?.let { add(File(it)) }
    }.distinctBy(File::getAbsolutePath)

    private fun fileFromString(value: String?): File? {
        val raw = value?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return if (raw.startsWith("file://", ignoreCase = true)) {
            runCatching { URI(raw).path }.getOrNull()?.takeIf { it.isNotBlank() }?.let(::File)
        } else {
            raw.takeIf { it.startsWith('/') }?.let(::File)
        }
    }

    private fun normalizedPath(value: String): String {
        val withoutQuery = value.substringBefore('?').substringBefore('#')
        val parsedPath = runCatching {
            URI(withoutQuery).path
        }.getOrNull()
        // URI.path decodes percent escapes while preserving literal '+' characters in Plex paths.
        return (parsedPath ?: withoutQuery).trim('/')
    }
}
