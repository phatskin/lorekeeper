package local.oss.chronicle.features.download

import com.tonyodev.fetch2.Download
import com.tonyodev.fetch2.Error
import com.tonyodev.fetch2.FetchConfiguration
import java.io.File

/** Safe Fetch lifecycle diagnostics. Never include URLs, headers, request objects, or file paths. */
internal object DownloadDiagnostics {
    fun startRequest(bookId: String): String =
        "[Download] START_REQUEST book=${safeId(bookId)} authority=PLEX_REQUEST_CONTEXT_PROVIDER " +
            "reason=DOWNLOAD_ACQUISITION"

    fun retryInspection(
        bookId: String,
        canonicalState: DownloadState?,
        downloads: List<Download>?,
        selectedAction: String,
        executedAction: String,
    ): String {
        val records = downloads?.joinToString(separator = ",") { download ->
            "${download.status.name}:${download.error.name}:" +
                "${download.downloaded.coerceAtLeast(0L)}/${download.total.coerceAtLeast(0L)}"
        } ?: "unqueried"
        return "[Download] RETRY_INSPECTION book=${safeId(bookId)} " +
            "canonical=${canonicalState?.status?.name ?: "NONE"} " +
            "fetchPresent=${downloads?.isNotEmpty() ?: false} fetchRecords=$records " +
            "selectedAction=$selectedAction executedAction=$executedAction"
    }

    fun fetchConfiguration(
        configuration: FetchConfiguration,
        fetchClosed: Boolean,
    ): String =
        "[Download] FETCH_CONFIG " +
            "namespace=${safeId(configuration.namespace)} " +
            "autoStart=${configuration.autoStart} " +
            "concurrentLimit=${configuration.concurrentLimit} " +
            "prioritySort=${configuration.prioritySort.name} " +
            "progressIntervalMs=${configuration.progressReportingIntervalMillis} " +
            "activeDownloadsCheckIntervalMs=${configuration.activeDownloadsCheckInterval} " +
            "backgroundHandlerConfigured=${configuration.backgroundHandler != null} " +
            "globalNetwork=${configuration.globalNetworkType.name} " +
            "retryOnNetworkGain=${configuration.retryOnNetworkGain} " +
            "maxAutoRetry=${configuration.maxAutoRetryAttempts} " +
            "createFileOnEnqueue=${configuration.createFileOnEnqueue} " +
            "preAllocate=${configuration.preAllocateFileOnCreation} " +
            "fetchClosed=$fetchClosed"

    fun retryDispatch(
        bookId: String,
        downloads: List<Download>,
        activeCount: Int,
        concurrentLimit: Int,
        fetchClosed: Boolean,
        decision: String,
    ): String {
        val records = downloads.joinToString(separator = ",") { download ->
            "${download.id}:${download.status.name}:${download.error.name}:" +
                "${download.downloaded.coerceAtLeast(0L)}/${download.total.coerceAtLeast(0L)}:" +
                "priority=${download.priority.name}:network=${download.networkType.name}:" +
                "onEnqueue=${download.downloadOnEnqueue}:autoRetry=${download.autoRetryAttempts}/" +
                download.autoRetryMaxAttempts
        }.ifBlank { "none" }
        return "[Download] RETRY_DISPATCH book=${safeId(bookId)} decision=$decision " +
            "active=$activeCount limit=$concurrentLimit fetchClosed=$fetchClosed records=$records"
    }

    fun timing(
        stage: String,
        bookId: String,
        elapsedMs: Long,
    ): String = "[Download] $stage book=${safeId(bookId)} elapsedMs=${elapsedMs.coerceAtLeast(0L)}"

    fun completionTiming(
        stage: String,
        bookId: String,
        elapsedMs: Long,
        trackId: String? = null,
    ): String =
        "[Download] COMPLETION_TIMING stage=$stage book=${safeId(bookId)} " +
            "${trackId?.let { "track=${safeId(it)} " } ?: ""}" +
            "elapsedMs=${elapsedMs.coerceAtLeast(0L)}"

    fun dispatch(
        stage: String,
        bookId: String,
        elapsedMs: Long,
        status: String,
        networkUsable: Boolean,
        activeCount: Int,
        queuedCount: Int,
    ): String =
        "[DownloadDispatch] $stage book=${safeId(bookId)} elapsedMs=${elapsedMs.coerceAtLeast(0L)} " +
            "status=$status networkUsable=$networkUsable active=$activeCount queued=$queuedCount"

    fun prepared(
        bookId: String,
        trackCount: Int,
        requestCount: Int,
        waitingForNetwork: Boolean,
    ): String =
        "[Download] REQUEST_PREPARED book=${safeId(bookId)} tracks=$trackCount " +
            "requests=$requestCount waitingForNetwork=$waitingForNetwork"

    fun recoveryEventReceived(
        pendingCount: Int,
        generation: Long,
    ): String =
        "[Download] NETWORK_RECOVERY_EVENT_RECEIVED pendingCount=$pendingCount generation=$generation"

    fun recoveryDiscovery(
        bookId: String,
        pending: Boolean,
        fetchCount: Int,
        canonicalState: DownloadStatus?,
    ): String =
        "[Download] NETWORK_RECOVERY_DISCOVERY book=${safeId(bookId)} pending=$pending " +
            "fetchCount=$fetchCount canonical=${canonicalState?.name ?: "NONE"}"

    fun recoveryEligibility(
        bookId: String,
        decision: String,
        reason: String,
    ): String =
        "[Download] NETWORK_RECOVERY_ELIGIBILITY book=${safeId(bookId)} decision=$decision reason=$reason"

    fun recoveryScheduleAttempt(
        bookId: String,
        attempt: Int,
        reason: String,
    ): String =
        "[Download] NETWORK_RECOVERY_SCHEDULE_ATTEMPT book=${safeId(bookId)} attempt=$attempt reason=$reason"

    fun recoveryScheduleDeferred(
        bookId: String,
        reason: String,
    ): String =
        "[Download] NETWORK_RECOVERY_SCHEDULE_DEFERRED book=${safeId(bookId)} reason=$reason"

    fun recoveryScheduleExhausted(
        bookId: String,
        attempts: Int,
    ): String =
        "[Download] NETWORK_RECOVERY_SCHEDULE_EXHAUSTED book=${safeId(bookId)} attempts=$attempts"

    fun contextReady(
        bookId: String,
        libraryId: String,
        routeType: String,
        protocol: String,
    ): String =
        "[Download] CONTEXT_READY book=${safeId(bookId)} library=${safeId(libraryId)} " +
            "routeType=$routeType protocol=$protocol credentialPresent=true"

    fun enqueueResult(
        bookId: String,
        requested: Int,
        errors: List<Error>,
    ): String =
        "[Download] ENQUEUE_RESULT book=${safeId(bookId)} requested=$requested " +
            "accepted=${requested - errors.size} errors=${errors.joinToString { it.name.ifBlank { "UNKNOWN" } }}"

    fun fetchQueueFinished(
        bookId: String,
        downloads: List<Download>,
    ): String =
        "[Download] FETCH_QUEUE_FINISHED book=${safeId(bookId)} tracks=${downloads.size} " +
            "statuses=${downloads.groupingBy { it.status.name }.eachCount()} " +
            "errors=${downloads.count { it.error != Error.NONE }}"

    fun queueRemoval(
        bookId: String,
        trackId: String?,
        requestId: Int,
        reason: String,
    ): String =
        "[Download] FETCH_QUEUE_REMOVED book=${safeId(bookId)} track=${trackId?.let(::safeId) ?: "unknown"} " +
            "requestId=$requestId reason=${reason.take(48)}"

    fun finalClassification(
        bookId: String,
        status: DownloadStatus,
        validTracks: Int,
        requiredTracks: Int,
        pendingIntentRetained: Boolean,
        reason: String?,
    ): String =
        "[Download] FINAL_CLASSIFICATION book=${safeId(bookId)} status=${status.name} " +
            "validTracks=$validTracks requiredTracks=$requiredTracks " +
            "pendingIntentRetained=$pendingIntentRetained reason=${reason ?: "none"}"

    fun workManagerEnqueued(uniqueWorkName: String, requestId: String, policy: String): String =
        "[Download] WORK_MANAGER_ENQUEUED uniqueWork=$uniqueWorkName requestId=$requestId " +
            "policy=$policy networkConstraint=CONNECTED"

    fun lifecycle(
        stage: String,
        bookId: String,
        download: Download,
    ): String {
        val response = download.error.httpResponse
        val file = download.fileUri?.path?.let(::File)
        return "[Download] $stage book=${safeId(bookId)} status=${download.status.name} " +
            "error=${download.error.name} recoverable=${DownloadErrorClassifier.isRecoverable(download.error)} " +
            "downloaded=${download.downloaded.coerceAtLeast(0L)} " +
            "total=${download.total.coerceAtLeast(0L)} " +
            "destinationExists=${file?.isFile == true} " +
            "destinationBytes=${file?.takeIf { it.isFile }?.length() ?: 0L} " +
            "httpCode=${response?.code ?: 0} " +
            "responseLength=${response?.contentLength?.coerceAtLeast(0L) ?: 0L} " +
            "acceptsRanges=${response?.acceptsRanges ?: false}"
    }

    fun safeId(value: String): String = value.substringAfterLast(':')
}
