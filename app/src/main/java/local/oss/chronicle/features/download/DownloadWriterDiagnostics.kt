package local.oss.chronicle.features.download

import com.tonyodev.fetch2.Download
import com.tonyodev.fetch2.Request
import local.oss.chronicle.BuildConfig
import local.oss.chronicle.data.model.MediaItemTrack
import local.oss.chronicle.data.sources.plex.FetchDownloadTrackMatcher
import local.oss.chronicle.data.sources.plex.DownloadedMediaIntegrity
import local.oss.chronicle.features.player.LocalPlaybackCandidate
import local.oss.chronicle.features.player.PlaybackSource
import timber.log.Timber
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Debug-only, observation-only diagnostics for the Fetch writer and download destinations. */
internal object DownloadWriterDiagnostics {
    private const val TAG = "[DownloadWriter]"
    private const val PROGRESS_STEP_PERCENT = 5
    private val requestStartElapsed = ConcurrentHashMap<Int, Long>()
    private val lastProgressPercent = ConcurrentHashMap<Int, Int>()

    fun requestCreated(
        bookId: String,
        track: MediaItemTrack,
        request: Request,
        destination: File,
        classification: String,
        existingEvidence: DownloadFileEvidence,
    ) {
        if (!BuildConfig.DEBUG) return
        requestStartElapsed[request.id] = monotonicMillis()
        lastProgressPercent.remove(request.id)
        emit(formatRequestCreated(
            bookId = bookId,
            track = track,
            request = request,
            destination = destination,
            existingEvidence = existingEvidence,
            classification = classification,
        ))
    }

    internal fun formatRequestCreated(
        bookId: String,
        track: MediaItemTrack,
        request: Request,
        destination: File,
        existingEvidence: DownloadFileEvidence,
        classification: String,
    ): String =
            "$TAG REQUEST_CREATED book=${safeId(bookId)} track=${safeId(track.id)} " +
                "fetchRequestId=${request.id} destinationIdentity=${existingEvidence.destinationIdentity ?: destination.name} " +
                "expectedBytes=${track.size.coerceAtLeast(0L)} expectedBytesSource=PLEX_MEDIA_PART_SIZE " +
                "destinationExists=${existingEvidence.state == DownloadFileEvidence.State.OBSERVED} " +
                "existingLogicalBytes=${existingEvidence.logicalBytes ?: "unknown"} " +
                "existingAllocatedBytes=${existingEvidence.allocatedBytes ?: "unknown"} " +
                "existingFetchState=UNAVAILABLE_BEFORE_ENQUEUE classification=$classification"
            

    fun lifecycle(stage: String, bookId: String, download: Download, sample: Boolean = false) {
        if (!BuildConfig.DEBUG) return
        val evidence = DownloadFileEvidenceProbe.inspect(
            file = destination(download),
            expectedBytes = download.total.takeIf { it > 0L },
            sample = sample,
        )
        val elapsed = requestStartElapsed[download.id]?.let { (monotonicMillis() - it).coerceAtLeast(0L) }
        emit(formatLifecycle(download, stage, bookId, evidence, elapsed))
    }

    fun resumeDecision(
        bookId: String,
        track: MediaItemTrack,
        download: Download?,
        decision: DownloadResumePlanner.Decision,
        destinationBytes: Long?,
    ) {
        if (!BuildConfig.DEBUG) return
        emit(
            "$TAG RESUME_DECISION book=${safeId(bookId)} track=${safeId(track.id)} " +
                "fetchRequestId=${download?.id ?: "none"} fetchDownloaded=${download?.downloaded ?: 0L} " +
                "destinationBytes=${destinationBytes ?: "missing"} decision=${decision.name}",
        )
    }

    fun rowRetired(bookId: String, track: MediaItemTrack?, requestId: Int, reason: String) {
        if (!BuildConfig.DEBUG) return
        emit(
            "$TAG ROW_RETIRED book=${safeId(bookId)} track=${track?.let { safeId(it.id) } ?: "unknown"} " +
                "fetchRequestId=$requestId reason=${reason.take(48)}",
        )
    }

    fun stagingCreated(bookId: String, track: MediaItemTrack, destination: File) {
        if (!BuildConfig.DEBUG) return
        emit(
            "$TAG STAGING_CREATED book=${safeId(bookId)} track=${safeId(track.id)} " +
                "destinationIdentity=${destination.name}",
        )
    }

    internal fun formatLifecycle(
        download: Download,
        stage: String,
        bookId: String,
        evidence: DownloadFileEvidence,
        elapsedMs: Long?,
    ): String =
            "$TAG LIFECYCLE stage=$stage book=${safeId(bookId)} track=${trackIdentity(download)} " +
                "fetchRequestId=${download.id} status=${download.status.name} " +
                "downloaded=${download.downloaded.coerceAtLeast(0L)} total=${download.total.coerceAtLeast(0L)} " +
                "logicalBytes=${evidence.logicalBytes ?: "unknown"} allocatedBytes=${evidence.allocatedBytes ?: "unknown"} " +
                "errorCategory=${download.error.name.ifBlank { "NONE" }} " +
                "transitionElapsedMs=${elapsedMs ?: "unknown"} destinationIdentity=${evidence.destinationIdentity ?: "unknown"}"

    fun shouldLogProgress(download: Download): Boolean {
        if (!BuildConfig.DEBUG) return false
        val current = download.progress.coerceIn(0, 100)
        val previous = lastProgressPercent[download.id]
        val shouldLog = previous == null || current == 100 || current - previous >= PROGRESS_STEP_PERCENT
        if (shouldLog) lastProgressPercent[download.id] = current
        return shouldLog
    }

    fun completion(
        bookId: String,
        track: MediaItemTrack,
        download: Download?,
        file: File?,
        persistedReference: Boolean,
        transferEvidence: DownloadedMediaIntegrity.TransferEvidence? = null,
    ) {
        if (!BuildConfig.DEBUG) return
        val evidence = DownloadFileEvidenceProbe.inspect(file, track.size.takeIf { it > 0L }, sample = true)
        val integrity = DownloadedMediaIntegrity.inspect(
            file,
            track.size,
            formatHint = track.getCachedFileName(),
            transferEvidence = transferEvidence,
        )
        emit(formatCompletion(
            bookId = bookId,
            track = track,
            download = download,
            evidence = evidence,
            integrity = integrity,
            persistedReference = persistedReference,
        ))
        lastProgressPercent.remove(download?.id)
    }

    internal fun formatCompletion(
        bookId: String,
        track: MediaItemTrack,
        download: Download?,
        evidence: DownloadFileEvidence,
        integrity: DownloadedMediaIntegrity.Inspection,
        persistedReference: Boolean,
    ): String =
            completionSizeEvidence(track, download, integrity) +
            " " +
            "$TAG COMPLETION book=${safeId(bookId)} track=${safeId(track.id)} " +
                "fetchRequestId=${download?.id ?: "unknown"} fetchStatus=${download?.status?.name ?: "UNKNOWN"} " +
                "fetchDownloaded=${download?.downloaded?.coerceAtLeast(0L) ?: "unknown"} " +
                "fetchTotal=${download?.total?.coerceAtLeast(0L) ?: "unknown"} " +
                "destinationIdentity=${evidence.destinationIdentity ?: "unknown"} " +
                "persistedReference=$persistedReference cachedAuthoritative=$persistedReference " +
                "integrity=${integrity.status.name} evidence=${evidence.summary()}"

    private fun completionSizeEvidence(
        track: MediaItemTrack,
        download: Download?,
        integrity: DownloadedMediaIntegrity.Inspection,
    ): String {
        val metadataBytes = track.size.takeIf { it > 0L }
        val fetchTotal = download?.total?.takeIf { it > 0L }
        val fetchDownloaded = download?.downloaded?.takeIf { it > 0L }
        val fileBytes = integrity.actualBytes
        val fetchTransferComplete = fetchTotal != null && fetchDownloaded == fetchTotal
        val fileMatchesFetchTransfer = fetchTotal != null && fileBytes == fetchTotal
        val metadataSizeMismatch = metadataBytes != null && fetchTotal != null && metadataBytes != fetchTotal
        return "$TAG SIZE_EVIDENCE track=${safeId(track.id)} " +
            "metadataExpectedBytes=${metadataBytes ?: "unknown"} " +
            "fetchDownloaded=${fetchDownloaded ?: "unknown"} " +
            "fetchTotal=${fetchTotal ?: "unknown"} " +
            "fileBytes=${fileBytes ?: "unknown"} " +
            "fetchTransferComplete=$fetchTransferComplete " +
            "fileMatchesFetchTransfer=$fileMatchesFetchTransfer " +
            "metadataSizeMismatch=$metadataSizeMismatch " +
            "formatChecked=${integrity.formatChecked} formatPlausible=${integrity.formatPlausible ?: "unknown"}"
    }

    fun sourceSelected(
        bookId: String,
        candidate: LocalPlaybackCandidate,
        source: PlaybackSource,
    ) {
        if (!BuildConfig.DEBUG) return
        val evidence = DownloadFileEvidenceProbe.inspect(candidate.localFile, candidate.track.size, sample = false)
        val sourceName = when (source) {
            is PlaybackSource.LocalFile -> "LOCAL_FILE"
            is PlaybackSource.RemoteUrl -> "REMOTE_URL"
            is PlaybackSource.IncompleteLocal -> "INCOMPLETE_LOCAL"
            is PlaybackSource.UnavailableOffline -> "UNAVAILABLE_OFFLINE"
        }
        emit(
            "$TAG SOURCE_SELECTED book=${safeId(bookId)} track=${safeId(candidate.track.id)} " +
                "fetchState=UNAVAILABLE_TO_PLAYBACK_PLANNER persistedReference=${candidate.authoritativeReferencePresent} " +
                "integrity=${candidate.integrity.name} fileEvidence=${evidence.summary()} source=$sourceName"
        )
    }

    /** Read-only entry point for bounded inspection of an existing file; it does not promote it. */
    fun existingFileEvidence(file: File, expectedBytes: Long): String? {
        if (!BuildConfig.DEBUG) return null
        val evidence = DownloadFileEvidenceProbe.inspect(file, expectedBytes, sample = true)
        return "$TAG EXISTING_FILE destinationIdentity=${evidence.destinationIdentity ?: "unknown"} " +
            "expectedBytes=${expectedBytes.coerceAtLeast(0L)} evidence=${evidence.summary()}"
    }

    private fun destination(download: Download): File? =
        FetchDownloadTrackMatcher.destinationFile(download)

    private fun trackIdentity(download: Download): String =
        download.fileUri?.lastPathSegment?.substringBefore('.')
            ?: download.file.substringAfterLast('/').substringBefore('?').substringBefore('.')
                .ifBlank { "unknown" }

    private fun safeId(value: String): String = value.substringAfterLast(':')

    private fun monotonicMillis(): Long = System.nanoTime() / 1_000_000L

    private fun emit(message: String) {
        runCatching { Timber.i(message) }
    }
}
