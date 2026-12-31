package local.oss.chronicle.data.sources.plex

import com.tonyodev.fetch2.Request
import local.oss.chronicle.architecture.PlexRequestContext
import local.oss.chronicle.data.model.MediaItemTrack
import local.oss.chronicle.features.download.DownloadFileEvidence
import local.oss.chronicle.features.download.DownloadFileEvidenceProbe
import local.oss.chronicle.features.download.DownloadWriterDiagnostics
import java.io.File

/** Builds authenticated Fetch requests without exposing their credentials to diagnostics. */
internal object DownloadRequestFactory {
    fun create(
        context: PlexRequestContext,
        track: MediaItemTrack,
        bookId: Int,
        bookTitle: String,
        destination: String,
        requestClassification: String = "NEW_OR_RETRY",
        existingEvidence: DownloadFileEvidence = DownloadFileEvidenceProbe.inspect(
            file = File(destination.removePrefix("file://")),
            expectedBytes = track.size.takeIf { it > 0L },
            sample = false,
        ),
    ): Request {
        val base = context.route.uri.trimEnd('/')
        val path = track.media.trimStart('/')
        val querySeparator = if ('?' in path) '&' else '?'
        val request = Request("$base/$path${querySeparator}download=1", destination).apply {
            tag = bookTitle
            groupId = bookId
            // Make the normal Fetch execution path explicit. Fetch 3.4.x owns scheduler wakeup.
            downloadOnEnqueue = true
            // This header is intentionally real; only logging of the request is disabled/redacted.
            addHeader("X-Plex-Token", context.credential.value())
        }
        DownloadWriterDiagnostics.requestCreated(
            bookId = "plex:$bookId",
            track = track,
            request = request,
            destination = File(destination.removePrefix("file://")),
            classification = requestClassification,
            existingEvidence = existingEvidence,
        )
        return request
    }
}
