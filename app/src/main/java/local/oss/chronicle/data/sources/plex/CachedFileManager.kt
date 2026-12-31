package local.oss.chronicle.data.sources.plex

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.SystemClock
import android.widget.Toast
import android.widget.Toast.LENGTH_SHORT
import androidx.core.content.ContextCompat
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.work.*
import com.tonyodev.fetch2.*
import com.tonyodev.fetch2core.DownloadBlock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
import local.oss.chronicle.BuildConfig
import local.oss.chronicle.application.Injector
import local.oss.chronicle.data.local.IBookRepository
import local.oss.chronicle.data.local.ITrackRepository
import local.oss.chronicle.data.local.LibraryRepository
import local.oss.chronicle.data.local.ChapterDao
import local.oss.chronicle.data.local.PrefsRepo
import local.oss.chronicle.data.model.Audiobook
import local.oss.chronicle.data.model.MediaItemTrack
import local.oss.chronicle.data.model.NO_AUDIOBOOK_FOUND_ID
import local.oss.chronicle.features.download.DownloadNotificationWorker
import local.oss.chronicle.features.download.DownloadDiagnostics
import local.oss.chronicle.features.download.DownloadDispatchAction
import local.oss.chronicle.features.download.DownloadErrorClassifier
import local.oss.chronicle.features.download.DownloadRetryPlanner
import local.oss.chronicle.features.download.DownloadRetryGate
import local.oss.chronicle.features.download.DownloadRetryDispatchPlanner
import local.oss.chronicle.features.download.FetchRetryOperation
import local.oss.chronicle.features.download.FetchRetryDispatchAction
import local.oss.chronicle.features.download.DownloadState
import local.oss.chronicle.features.download.DownloadStateMapper
import local.oss.chronicle.features.feedback.FeedbackDiagnosticsRegistry
import local.oss.chronicle.features.download.DownloadStatus
import local.oss.chronicle.features.download.DownloadDispatchPlanner
import local.oss.chronicle.features.download.DownloadFileEvidence
import local.oss.chronicle.features.download.DownloadFileEvidenceProbe
import local.oss.chronicle.features.download.DownloadFetchRowPolicy
import local.oss.chronicle.features.download.DownloadResumePlanner
import local.oss.chronicle.features.download.FetchGroupStartFinishListener
import local.oss.chronicle.features.download.DownloadWriterDiagnostics
import local.oss.chronicle.features.download.DownloadZeroRequestDecision
import local.oss.chronicle.features.download.DownloadZeroRequestOutcome
import local.oss.chronicle.features.download.DownloadReconciliationDecision
import local.oss.chronicle.features.download.DownloadRecoveryIntentDecision
import local.oss.chronicle.architecture.PlexConnectionRequestReason
import local.oss.chronicle.architecture.PlexRequestContext
import local.oss.chronicle.architecture.PlexRequestContextProvider
import local.oss.chronicle.architecture.PlexRequestContextResult
import local.oss.chronicle.util.ScopedCoroutineManager
import local.oss.chronicle.util.NetworkMonitor
import timber.log.Timber
import java.io.File
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import javax.inject.Inject

interface ICachedFileManager {
    enum class CacheStatus { CACHED, CACHING, NOT_CACHED }

    val activeBookDownloads: LiveData<Set<String>>

    val downloadStates: StateFlow<Map<String, DownloadState>>

    fun cancelCaching()

    fun cancelGroup(id: String)

    fun pauseGroup(id: String)

    fun resumeGroup(id: String)

    /** Retry/resume a recoverable state, reconciling it against Fetch before enqueueing anything. */
    fun retryDownload(
        bookId: String,
        bookTitle: String,
    )

    /** True only while a retry decision is being applied for this book. */
    fun isRetryInProgress(bookId: String): Boolean

    fun downloadTracks(
        bookId: String,
        bookTitle: String,
    )

    suspend fun uncacheAllInLibrary(): Int

    suspend fun deleteCachedBook(bookId: String)

    suspend fun hasUserCachedTracks(): Boolean

    suspend fun refreshTrackDownloadedStatus()
}

interface SimpleSet<T> {
    fun add(elem: T): Boolean

    fun remove(elem: T): Boolean

    operator fun contains(elem: T): Boolean

    val size: Int
}

class CachedFileManager
    @Inject
    constructor(
        private val fetch: Fetch,
        private val prefsRepo: PrefsRepo,
        private val trackRepository: ITrackRepository,
        private val bookRepository: IBookRepository,
        private val plexRequestContextProvider: PlexRequestContextProvider,
        private val libraryRepository: LibraryRepository,
        private val downloadedMediaLocator: DownloadedMediaLocator,
        private val applicationContext: Context,
        private val chapterDao: ChapterDao,
        private val sharedPreferences: SharedPreferences,
        private val networkMonitor: NetworkMonitor,
    ) : ICachedFileManager {
        private val scopeManager = ScopedCoroutineManager()
        private val stateLock = Any()
        private val _downloadStates = MutableStateFlow<Map<String, DownloadState>>(emptyMap())
        override val downloadStates: StateFlow<Map<String, DownloadState>> = _downloadStates.asStateFlow()
        private val waitingNetworkBooks = mutableSetOf<String>()
        private val contextWaitingNetworkBooks = mutableSetOf<String>()
        private val lastLoggedProgress = mutableMapOf<String, Int?>()
        private val lastLoggedProgressDiagnostic = mutableMapOf<String, Int?>()
        private val requestStartedAt = mutableMapOf<String, Long>()
        private val enqueueStartedAt = mutableMapOf<String, Long>()
        private val fetchStartedAt = mutableMapOf<String, Long>()
        private val firstByteLogged = mutableSetOf<String>()
        private val cancellationInFlight = mutableSetOf<String>()
        private val replacementInFlight = mutableSetOf<String>()
        private val retryingBooks = DownloadRetryGate()
        private val pendingDownloadRecoveryKey = "chronicle.pending_download_recovery"

        private data class RequestPreparation(
            val requests: List<Request>,
            val waitingForNetwork: Boolean,
            val requiredTrackCount: Int,
            val validTrackCount: Int,
            val metadataAvailable: Boolean,
            val fetchWorkPresent: Boolean,
        )

        private val downloadListener =
            object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context?,
                    intent: Intent?,
                ) {
                    when (intent?.action) {
                        DownloadNotificationWorker.ACTION_CANCEL_ALL_DOWNLOADS ->
                            Injector.get().fetch()
                                .cancelAll()
                        DownloadNotificationWorker.ACTION_CANCEL_BOOK_DOWNLOAD -> {
                            val bookId =
                                intent.getStringExtra(DownloadNotificationWorker.KEY_BOOK_ID)
                            if (bookId != null) {
                                Timber.i("Cancelling book: $bookId")
                                // Extract numeric ID for Fetch group
                                val numericId = bookId.removePrefix("plex:").toIntOrNull() ?: return
                                Injector.get().fetch().cancelGroup(numericId)
                            }
                        }
                    }
                }
            }

        override fun cancelGroup(id: String) {
            finishRetry(id)
            val numericId = id.removePrefix("plex:").toIntOrNull() ?: return
            if (scopeManager.isActive("cancel-download-$id")) return
            synchronized(stateLock) { cancellationInFlight.add(id) }
            removePendingDownload(id)
            scopeManager.cancel("download-book-$id")
            scopeManager.launchSafe(
                tag = "cancel-download-$id",
                onError = { error ->
                    synchronized(stateLock) { cancellationInFlight.remove(id) }
                    publishState(
                        DownloadState(
                            bookId = id,
                            status = DownloadStatus.FAILED,
                            failureReason = "CANCEL_CLEANUP_FAILED",
                        ),
                        "CANCEL_FAILED",
                    )
                    Timber.e(error.cause, "[Download] CANCEL_FAILED book=${safeBookId(id)} reason=${error.message}")
                },
            ) {
                val downloads = fetchDownloadsInGroup(id)
                fetch.cancelGroup(numericId)
                withContext(Dispatchers.IO) {
                    cleanupIncompleteFiles(id, downloads)
                }
                synchronized(stateLock) { cancellationInFlight.remove(id) }
                clearState(id)
                publishState(DownloadState.cancelled(id), "CANCELLED")
                Timber.i("[Download] CANCEL_COMPLETE book=${safeBookId(id)}")
            }
        }

        override fun pauseGroup(id: String) {
            val numericId = id.removePrefix("plex:").toIntOrNull() ?: return
            fetch.pauseGroup(numericId)
        }

        override fun resumeGroup(id: String) {
            val numericId = id.removePrefix("plex:").toIntOrNull() ?: return
            fetch.resumeGroup(numericId)
        }

        override fun isRetryInProgress(bookId: String): Boolean = bookId in retryingBooks

        override fun cancelCaching() {
            fetch.cancelAll()
        }

        override suspend fun hasUserCachedTracks(): Boolean {
            return withContext(Dispatchers.IO) {
                trackRepository.getCachedTracks().isNotEmpty()
            }
        }

        override fun downloadTracks(
            bookId: String,
            bookTitle: String,
        ) {
            rememberPendingDownload(bookId)
            startDownload(bookId, bookTitle, allowWaitingNetworkRetry = false)
        }

        override fun retryDownload(
            bookId: String,
            bookTitle: String,
        ) {
            val numericBookId = bookId.removePrefix("plex:").toIntOrNull()
            if (numericBookId == null) {
                Timber.w("[Download] RETRY_IGNORED book=${safeBookId(bookId)} reason=invalid_id")
                return
            }
            if (!retryingBooks.begin(bookId)) {
                Timber.d("[Download] RETRY_IGNORED book=${safeBookId(bookId)} reason=already_in_progress")
                return
            }
            val repairRequested = downloadStates.value[bookId]?.status == DownloadStatus.REPAIRABLE
            publishState(DownloadState.queued(bookId), "RETRY_REQUEST")
            Timber.i(
                DownloadDiagnostics.retryInspection(
                    bookId = bookId,
                    canonicalState = downloadStates.value[bookId],
                    downloads = null,
                    selectedAction = "RETRY",
                    executedAction = "STARTED",
                ),
            )
            try {
                fetch.getDownloadsInGroup(numericBookId) { downloads ->
                val operation = if (repairRequested && downloads.all { it.status == Status.COMPLETED }) {
                    FetchRetryOperation.RECONSTRUCT_GROUP
                } else {
                    DownloadRetryPlanner.plan(downloads)
                }
                Timber.i(
                    DownloadDiagnostics.retryInspection(
                        bookId = bookId,
                        canonicalState = downloadStates.value[bookId],
                        downloads = downloads,
                        selectedAction = "RETRY",
                        executedAction = operation.name,
                    ),
                )
                when (operation) {
                    FetchRetryOperation.RETRY_GROUP -> {
                        waitingNetworkBooks.remove(bookId)
                        contextWaitingNetworkBooks.remove(bookId)
                        publishState(DownloadState.queued(bookId), "RETRY_FETCH")
                        reconcileAndResumeFetch(
                            bookId = bookId,
                            bookTitle = bookTitle,
                            numericBookId = numericBookId,
                            downloads = downloads,
                            operation = FetchRetryOperation.RETRY_GROUP,
                            requestIds = downloads.filter {
                                (it.status == Status.FAILED || it.error != Error.NONE) &&
                                    DownloadErrorClassifier.isRecoverable(it.error)
                            }.map { it.id },
                            onAccepted = { retried ->
                                Timber.i(
                                    DownloadDiagnostics.retryDispatch(
                                        bookId = bookId,
                                        downloads = retried,
                                        activeCount = 0,
                                        concurrentLimit = fetch.fetchConfiguration.concurrentLimit,
                                        fetchClosed = fetch.isClosed,
                                        decision = "RETRY_ACCEPTED_QUEUED",
                                    ),
                                )
                                scheduleRetryDispatchProbe(bookId, bookTitle, numericBookId)
                            },
                            onError = { error ->
                                finishRetry(bookId)
                                publishState(
                                    DownloadState(
                                        bookId = bookId,
                                        status = if (DownloadErrorClassifier.isRecoverable(error)) {
                                            DownloadStatus.WAITING_NETWORK
                                        } else {
                                            DownloadStatus.FAILED
                                        },
                                        failureReason = error.name,
                                    ),
                                    if (DownloadErrorClassifier.isRecoverable(error)) {
                                        "WAITING_NETWORK"
                                    } else {
                                        "FAILED"
                                    },
                                )
                            },
                        )
                    }
                    FetchRetryOperation.RESUME_GROUP -> {
                        waitingNetworkBooks.remove(bookId)
                        contextWaitingNetworkBooks.remove(bookId)
                        publishState(DownloadState.queued(bookId), "RESUME_FETCH")
                        reconcileAndResumeFetch(
                            bookId = bookId,
                            bookTitle = bookTitle,
                            numericBookId = numericBookId,
                            downloads = downloads,
                            operation = FetchRetryOperation.RESUME_GROUP,
                            requestIds = emptyList(),
                            onAccepted = { resumed ->
                                Timber.i(
                                    DownloadDiagnostics.retryDispatch(
                                        bookId = bookId,
                                        downloads = resumed,
                                        activeCount = 0,
                                        concurrentLimit = fetch.fetchConfiguration.concurrentLimit,
                                        fetchClosed = fetch.isClosed,
                                        decision = "RESUME_ACCEPTED_QUEUED",
                                    ),
                                )
                                scheduleRetryDispatchProbe(bookId, bookTitle, numericBookId)
                            },
                            onError = { error ->
                                finishRetry(bookId)
                                publishState(
                                    DownloadState(
                                        bookId = bookId,
                                        status = if (DownloadErrorClassifier.isRecoverable(error)) {
                                            DownloadStatus.WAITING_NETWORK
                                        } else {
                                            DownloadStatus.FAILED
                                        },
                                        failureReason = error.name,
                                    ),
                                    if (DownloadErrorClassifier.isRecoverable(error)) {
                                        "WAITING_NETWORK"
                                    } else {
                                        "FAILED"
                                    },
                                )
                            },
                        )
                    }
                    FetchRetryOperation.RECONCILE_COMPLETION -> {
                        waitingNetworkBooks.remove(bookId)
                        reconcileHydratedCompletion(
                            bookId = bookId,
                            downloads = downloads,
                            fetchState = DownloadStateMapper.fromDownloads(bookId, downloads),
                        )
                        finishRetry(bookId)
                    }
                    FetchRetryOperation.RECONSTRUCT_GROUP -> {
                        if (repairRequested) {
                            Timber.i("[Download] DOWNLOAD_REPAIR_STARTED book=${safeBookId(bookId)}")
                            publishState(DownloadState.repairing(bookId), "REPAIR_STARTED")
                        }
                        // Remove terminal Fetch rows before rebuilding requests. This prevents a
                        // second row for the same track when the Chronicle marker outlives Fetch.
                        replaceFetchGroup(
                            bookId = bookId,
                            bookTitle = bookTitle,
                            numericBookId = numericBookId,
                        )
                    }
                    FetchRetryOperation.NO_OP -> {
                        publishState(DownloadStateMapper.fromDownloads(bookId, downloads), null)
                        finishRetry(bookId)
                    }
                }
                }
            } catch (error: Throwable) {
                finishRetry(bookId)
                publishState(
                    DownloadState(
                        bookId = bookId,
                        status = DownloadStatus.WAITING_NETWORK,
                        failureReason = "FETCH_INSPECTION_FAILED",
                    ),
                    "WAITING_NETWORK",
                )
                Timber.w(error, "[Download] RETRY_INSPECTION_FAILED book=${safeBookId(bookId)}")
            }
        }

        private fun startDownload(
            bookId: String,
            bookTitle: String,
            allowWaitingNetworkRetry: Boolean,
            onRetryEnqueueSettled: (() -> Unit)? = null,
        ) {
            val currentState = downloadStates.value[bookId]
            if (shouldIgnoreDownloadRequest(
                    currentState,
                    contextWaitingForNetwork = bookId in contextWaitingNetworkBooks,
                    allowWaitingNetworkRetry = allowWaitingNetworkRetry,
                )
            ) {
                Timber.d("[Download] REQUEST_IGNORED book=${safeBookId(bookId)} reason=already_active")
                if (allowWaitingNetworkRetry) finishRetry(bookId)
                return
            }
            contextWaitingNetworkBooks.remove(bookId)
            synchronized(stateLock) {
                requestStartedAt[bookId] = System.currentTimeMillis()
                firstByteLogged.remove(bookId)
            }
            publishState(
                if (currentState?.status == DownloadStatus.REPAIRING) {
                    DownloadState.repairing(bookId)
                } else {
                    DownloadState.queued(bookId)
                },
                "REQUEST",
            )
            // Add downloads to Fetch
            scopeManager.launchSafe(
                tag = "download-book-$bookId",
                onError = { error ->
                    val repairFailed = downloadStates.value[bookId]?.status == DownloadStatus.REPAIRING
                    publishState(
                        if (repairFailed) DownloadState.repairable(bookId, "REPAIR_ENQUEUE_FAILED") else DownloadState(
                            bookId = bookId,
                            status = DownloadStatus.FAILED,
                            failureReason = error::class.simpleName ?: "ENQUEUE_ERROR",
                        ),
                        if (repairFailed) "REPAIRABLE" else "FAILED",
                    )
                    finishRetry(bookId)
                    Timber.e("[Download] FAILED book=${safeBookId(bookId)} reason=${error::class.simpleName}")
                },
            ) {
                val preparation = makeRequests(
                    bookId = bookId,
                    bookTitle = bookTitle,
                    existingFetchDownloads = fetchDownloadsInGroup(bookId),
                    requestClassification = if (allowWaitingNetworkRetry) {
                        "REPLACEMENT_AFTER_FETCH_GROUP_DELETE"
                    } else {
                        "NEW_OR_RETRY"
                    },
                )
                Timber.i(
                    "[Download] REQUEST_PREPARED book=${safeBookId(bookId)} " +
                        "tracks=${preparation.requiredTrackCount} validTracks=${preparation.validTrackCount} " +
                        "requests=${preparation.requests.size} fetchWorkPresent=${preparation.fetchWorkPresent} " +
                        "waitingForNetwork=${preparation.waitingForNetwork} metadataAvailable=${preparation.metadataAvailable}",
                )
                if (preparation.requests.isEmpty()) {
                    if (preparation.fetchWorkPresent) {
                        val retainedFetchWork = fetchDownloadsInGroup(bookId)
                            .filter { DownloadFetchRowPolicy.isSchedulerOwned(it.status) }
                        if (retainedFetchWork.isNotEmpty()) {
                            Timber.i(
                                "[Download] FETCH_WORK_RETAINED book=${safeBookId(bookId)} " +
                                    "rows=${retainedFetchWork.size} reason=NO_DUPLICATE_REQUESTS",
                            )
                            publishState(
                                DownloadStateMapper.fromDownloads(bookId, retainedFetchWork),
                                "FETCH_WORK_RETAINED",
                            )
                            finishRetry(bookId)
                            return@launchSafe
                        }
                    }
                    val repairState = downloadStates.value[bookId]?.status == DownloadStatus.REPAIRING
                    when (DownloadZeroRequestDecision.decide(
                        requiredTrackCount = preparation.requiredTrackCount,
                        validTrackCount = preparation.validTrackCount,
                        waitingForNetwork = preparation.waitingForNetwork,
                        metadataAvailable = preparation.metadataAvailable,
                        repairing = repairState,
                    )) {
                        DownloadZeroRequestOutcome.COMPLETE -> {
                            if (withContext(Dispatchers.IO) {
                                reconcileValidatedLocalCompletion(bookId, "ZERO_REQUEST")
                            }) {
                                removePendingDownload(bookId)
                                finishRetry(bookId)
                                return@launchSafe
                            }
                            publishState(
                                if (repairState && preparation.metadataAvailable) {
                                    DownloadState.repairable(bookId, "LOCAL_RECONCILE_RACE")
                                } else {
                                    preparationFailureState(bookId, waitingForNetwork = false)
                                },
                                if (repairState && preparation.metadataAvailable) "REPAIRABLE" else "FAILED",
                            )
                        }
                        DownloadZeroRequestOutcome.WAITING_NETWORK -> {
                            contextWaitingNetworkBooks.add(bookId)
                            rememberPendingDownload(bookId)
                            publishState(preparationFailureState(bookId, waitingForNetwork = true), "WAITING_NETWORK")
                        }
                        DownloadZeroRequestOutcome.REPAIRABLE -> {
                            publishState(DownloadState.repairable(bookId, "REPAIR_NO_REQUESTS_CREATED"), "REPAIRABLE")
                        }
                        DownloadZeroRequestOutcome.FAILED -> {
                            publishState(preparationFailureState(bookId, waitingForNetwork = false), "FAILED")
                        }
                    }
                    finishRetry(bookId)
                    return@launchSafe
                }
                val enqueueAt = System.currentTimeMillis()
                synchronized(stateLock) {
                    enqueueStartedAt[bookId] = enqueueAt
                }
                val requestAt = synchronized(stateLock) { requestStartedAt[bookId] ?: enqueueAt }
                Timber.i(DownloadDiagnostics.timing("DOWNLOAD_ENQUEUE", bookId, enqueueAt - requestAt))
                fetch.enqueue(preparation.requests) {
                    val errors =
                        it.mapNotNull { (_, error) ->
                            if (error == Error.NONE) null else error
                        }
                    if (BuildConfig.DEBUG && errors.isNotEmpty()) {
                        Toast.makeText(
                            applicationContext,
                            "Error enqueuing download: ${errors.joinToString { it.name }}",
                            LENGTH_SHORT,
                        ).show()
                    }
                    Timber.i(DownloadDiagnostics.enqueueResult(bookId, preparation.requests.size, errors))
                    if (errors.isNotEmpty()) {
                        val error = errors.first()
                        val recoverable = DownloadErrorClassifier.isRecoverable(error)
                        if (recoverable) {
                            contextWaitingNetworkBooks.add(bookId)
                            rememberPendingDownload(bookId)
                        } else {
                            removePendingDownload(bookId)
                        }
                        publishState(
                            DownloadState(
                                bookId = bookId,
                                status = if (recoverable) DownloadStatus.WAITING_NETWORK else DownloadStatus.FAILED,
                                failureReason = error.name,
                            ),
                            if (recoverable) "WAITING_NETWORK" else "FAILED",
                        )
                    } else {
                        // Fetch acceptance only proves that rows were written to Fetch. Keep the
                        // Chronicle intent until local verification succeeds so a later network
                        // transition can reconstruct work if Fetch drops the rows before start.
                        rememberPendingDownload(bookId)
                        val enqueueAt = synchronized(stateLock) { enqueueStartedAt[bookId] ?: System.currentTimeMillis() }
                        Timber.i(
                            DownloadDiagnostics.dispatch(
                                stage = "FETCH_ENQUEUED",
                                bookId = bookId,
                                elapsedMs = System.currentTimeMillis() - enqueueAt,
                                status = Status.QUEUED.name,
                                networkUsable = true,
                                activeCount = 0,
                                queuedCount = preparation.requests.size,
                            ),
                        )
                        Timber.i(
                            "[Download] DOWNLOAD_ENQUEUED book=${safeBookId(bookId)} " +
                                "tracks=${preparation.requests.size}",
                        )
                        Timber.i("[Download] PENDING_INTENT_RETAINED book=${safeBookId(bookId)} reason=FETCH_ACCEPTED_NOT_VERIFIED")
                        Timber.i("[Download] QUEUED book=${safeBookId(bookId)} tracks=${preparation.requests.size}")
                        logFetchSchedulerEligibility(bookId, enqueueAt)
                    }
                    if (errors.isEmpty()) {
                        onRetryEnqueueSettled?.invoke()
                        DownloadNotificationWorker.start()
                    } else {
                        finishRetry(bookId)
                    }
                }
            }
        }

        /**
         * Report Fetch's truthful post-enqueue eligibility without attempting to drive its
         * scheduler. Fetch 3.4.x owns the immediate reset path.
         */
        private fun logFetchSchedulerEligibility(
            bookId: String,
            enqueueAt: Long,
        ) {
            fetch.getDownloads { allDownloads ->
                val numericBookId = bookId.removePrefix("plex:").toIntOrNull()
                if (numericBookId == null) return@getDownloads
                fetch.getDownloadsInGroup(numericBookId) { groupDownloads ->
                    val decision = DownloadDispatchPlanner.plan(
                        groupStatuses = groupDownloads.map { it.status },
                        activeCount = allDownloads.count { it.status == Status.DOWNLOADING },
                        concurrentLimit = fetch.fetchConfiguration.concurrentLimit,
                        networkUsable = bookId !in waitingNetworkBooks && bookId !in contextWaitingNetworkBooks,
                        fetchClosed = fetch.isClosed,
                    )
                    val activeCount = allDownloads.count { it.status == Status.DOWNLOADING }
                    val queuedCount = groupDownloads.count { it.status == Status.QUEUED }
                    Timber.i(
                        DownloadDiagnostics.dispatch(
                            stage = if (decision == DownloadDispatchAction.ELIGIBLE) {
                                "FETCH_SCHEDULER_ELIGIBLE"
                            } else {
                                "FETCH_SCHEDULER_${decision.name}"
                            },
                            bookId = bookId,
                            elapsedMs = System.currentTimeMillis() - enqueueAt,
                            status = groupDownloads.firstOrNull()?.status?.name ?: decision.name,
                            networkUsable = bookId !in waitingNetworkBooks && bookId !in contextWaitingNetworkBooks,
                            activeCount = activeCount,
                            queuedCount = queuedCount,
                        ),
                    )
                }
            }
        }

        /**
         * Creates [Request]s for all missing files associated with [bookId]
         *
         * @return the number of files to be downloaded
         */
        private suspend fun makeRequests(
            bookId: String,
            bookTitle: String,
            existingFetchDownloads: List<Download>,
            requestClassification: String,
        ): RequestPreparation {
            // Gets all tracks for album id
            // Validation and request planning must include every persisted track. The regular
            // query intentionally hides uncached tracks in offline mode, which is correct for
            // playback but would make a partial book look complete to the downloader.
            val tracks = trackRepository.getPersistedTracksForAudiobookAsync(bookId)
            // Extract numeric ID for Fetch group
            val numericBookId = bookId.removePrefix("plex:").toIntOrNull()
                ?: return RequestPreparation(
                    requests = emptyList(),
                    waitingForNetwork = false,
                    requiredTrackCount = 0,
                    validTrackCount = 0,
                    metadataAvailable = false,
                    fetchWorkPresent = false,
                )

            val validTrackCount = tracks.count { track ->
                downloadedMediaLocator.locate(track).localFile != null
            }

            Timber.i("Caching tracks to Chronicle-managed storage")

            val contextCache = mutableMapOf<String, PlexRequestContext?>()
            val waitingLibraries = mutableSetOf<String>()
            var fetchWorkPresent = false
            val requests = buildList {
                for (track in tracks) {
                    // File exists but is not marked as cached in the database- more likely than not
                    // this means that it has failed to fully download
                    val destFile = downloadedMediaLocator.destinationFor(track)
                    val inspection = downloadedMediaLocator.locate(track)
                    val locatedFile = inspection.localFile
                    val existingEvidence = DownloadFileEvidenceProbe.inspect(
                        file = inspection.fileForCleanup ?: destFile,
                        expectedBytes = track.size.takeIf { it > 0L },
                        sample = false,
                    )

                    // A valid file in any authoritative or known legacy location is already
                    // downloaded, regardless of the stale Room cache bit.
                    if (locatedFile != null) {
                        if (!track.cached) trackRepository.updateCachedStatus(track.id, true)
                        continue
                    }

                    // Fetch owns active and queued rows. Reconstructing them here creates a
                    // second request for the same track and can fill the global concurrency
                    // limit with competing 0%-offset rows.
                    val existingFetch = existingFetchDownloads.firstOrNull { download ->
                        matchesTrack(download, track)
                    }
                    if (existingFetch != null && DownloadFetchRowPolicy.isSchedulerOwned(existingFetch.status)) {
                        fetchWorkPresent = true
                        Timber.i(
                            "[Download] FETCH_ROW_RETAINED book=${safeBookId(bookId)} " +
                                "track=${safeTrackId(track.id)} requestId=${existingFetch.id} " +
                                "status=${existingFetch.status.name} reason=FETCH_OWNS_SCHEDULER",
                        )
                        continue
                    }

                    val context = contextCache.getOrPut(track.libraryId) {
                        val library = try {
                            libraryRepository.getLibraryById(track.libraryId)
                        } catch (error: Throwable) {
                            Timber.w(error, "Cannot load library for download: ${track.libraryId}")
                            null
                        }
                        if (library == null) {
                            Timber.w("Cannot prepare download context; library not found: ${track.libraryId}")
                            null
                        } else {
                            when (val result = try {
                                plexRequestContextProvider.getContext(
                                    library.serverId,
                                    track.libraryId,
                                    PlexConnectionRequestReason.DOWNLOAD_ACQUISITION,
                                )
                            } catch (error: Throwable) {
                                Timber.w(error, "Cannot prepare download context for ${track.id}")
                                null
                            }) {
                                is PlexRequestContextResult.Success -> result.context
                                    .also { context ->
                                        Timber.d(
                                            DownloadDiagnostics.contextReady(
                                                bookId = bookId,
                                                libraryId = track.libraryId,
                                                routeType = context.route.candidateType,
                                                protocol = context.route.protocol,
                                            ),
                                        )
                                    }
                                is PlexRequestContextResult.Failure -> {
                                    Timber.w("Cannot prepare download context for ${track.id}: ${result.reason}")
                                    if (result.reason == local.oss.chronicle.architecture.PlexRequestFailureReason.OFFLINE ||
                                        result.reason == local.oss.chronicle.architecture.PlexRequestFailureReason.CONNECTION_FAILED
                                    ) {
                                        waitingLibraries += track.libraryId
                                    }
                                    null
                                }
                                null -> null
                            }
                        }
                    } ?: continue

                    val existingFetchFile = existingFetch?.let(::downloadFile)
                    if (existingFetch != null &&
                        existingFetch.status == Status.COMPLETED &&
                        existingFetch.error == Error.NONE &&
                        existingFetchFile != null &&
                        withContext(Dispatchers.IO) {
                            downloadedMediaLocator.persistCompleted(
                                track,
                                existingFetchFile,
                                transferEvidence = transferEvidence(existingFetch),
                            )
                        }
                    ) {
                        trackRepository.updateCachedStatus(track.id, true)
                        chapterDao.updateCachedStatusForTrack(bookId, track.id, true)
                        Timber.i(
                            "[Download] FETCH_COMPLETED_RECOVERED book=${safeBookId(bookId)} " +
                                "track=${safeTrackId(track.id)} requestId=${existingFetch.id} reason=TRANSFER_AND_MP3_VALIDATED",
                        )
                        continue
                    }
                    val expected = track.size.takeIf { it > 0L }
                    val completedIntegrity = existingFetchFile?.let {
                        DownloadedMediaIntegrity.inspect(
                            it,
                            track.size,
                            formatHint = track.getCachedFileName(),
                        )
                    }
                    val resumeCheck = existingFetch?.let { download ->
                        DownloadResumePlanner.inspect(
                            downloadedBytes = download.downloaded,
                            fetchTotalBytes = download.total,
                            expectedBytes = expected,
                            destinationExists = existingFetchFile?.isFile == true,
                            destinationBytes = existingFetchFile?.length(),
                            requestIdentityMatches = existingFetchFile != null,
                            destinationPlausible = if (
                                download.status == Status.COMPLETED ||
                                    (expected != null && download.downloaded >= expected)
                            ) {
                                completedIntegrity?.authoritative == true
                            } else {
                                true
                            },
                        )
                    }
                    DownloadWriterDiagnostics.resumeDecision(
                        bookId = bookId,
                        track = track,
                        download = existingFetch,
                        decision = resumeCheck?.decision ?: DownloadResumePlanner.Decision.ACCEPT,
                        destinationBytes = existingFetchFile?.length(),
                    )
                    var destination = if (resumeCheck?.accepted == true) {
                        existingFetchFile!!
                    } else {
                        downloadedMediaLocator.stagingFor(track)
                    }
                    if (resumeCheck?.accepted != true) {
                        DownloadWriterDiagnostics.stagingCreated(bookId, track, destination)
                    }
                    var classification = when {
                        resumeCheck?.accepted == true -> "RESUME_CONSISTENT"
                        existingFetch != null -> "FRESH_AFTER_RESUME_REJECTED"
                        else -> requestClassification
                    }

                    if (existingFetch != null && resumeCheck?.accepted != true) {
                        if (!retireFetchRow(
                                requestId = existingFetch.id,
                                bookId = bookId,
                                trackId = track.id,
                                reason = resumeCheck?.decision?.name ?: "NO_SAFE_RESUME",
                            )) {
                            throw IllegalStateException("Unable to retire inconsistent Fetch row ${existingFetch.id}")
                        }
                        Timber.i(
                            "[Download] FETCH_ROW_RETIRED track=${safeTrackId(track.id)} " +
                                "requestId=${existingFetch.id} reason=${resumeCheck?.decision?.name ?: "NO_SAFE_RESUME"}",
                        )
                        DownloadWriterDiagnostics.rowRetired(
                            bookId,
                            track,
                            existingFetch.id,
                            resumeCheck?.decision?.name ?: "NO_SAFE_RESUME",
                        )
                    }

                    var request = makeTrackDownloadRequest(
                        context,
                        track,
                        numericBookId,
                        bookTitle,
                        "file://${destination.absolutePath}",
                        requestClassification = classification,
                        existingEvidence = existingEvidence,
                    )

                    // Fetch's request identity includes URL and destination. If a row was found
                    // but the reconstructed identity differs, never let UPDATE_ACCORDINGLY apply
                    // its old offset to this request. Retire the row and create a fresh staging ID.
                    if (existingFetch != null && resumeCheck?.accepted == true && request.id != existingFetch.id) {
                        if (!retireFetchRow(
                                requestId = existingFetch.id,
                                bookId = bookId,
                                trackId = track.id,
                                reason = "IDENTITY_MISMATCH",
                            )) {
                            throw IllegalStateException("Unable to retire identity-mismatched Fetch row ${existingFetch.id}")
                        }
                        destination = downloadedMediaLocator.stagingFor(track)
                        classification = "FRESH_AFTER_IDENTITY_REJECTED"
                        request = makeTrackDownloadRequest(
                            context,
                            track,
                            numericBookId,
                            bookTitle,
                            "file://${destination.absolutePath}",
                            requestClassification = classification,
                            existingEvidence = existingEvidence,
                        )
                    }
                    add(request)
                }
            }
            Timber.i(DownloadDiagnostics.prepared(bookId, tracks.size, requests.size, waitingLibraries.isNotEmpty()))
            return RequestPreparation(
                requests = requests,
                waitingForNetwork = waitingLibraries.isNotEmpty(),
                requiredTrackCount = tracks.size,
                validTrackCount = validTrackCount,
                metadataAvailable = tracks.isNotEmpty(),
                fetchWorkPresent = fetchWorkPresent,
            )
        }

        /** Create a [Request] for a track download with the proper metadata */
        private fun makeTrackDownloadRequest(
            context: PlexRequestContext,
            track: MediaItemTrack,
            bookId: Int,
            bookTitle: String,
            dest: String,
            requestClassification: String,
            existingEvidence: DownloadFileEvidence,
        ): Request = DownloadRequestFactory.create(
            context = context,
            track = track,
            bookId = bookId,
            bookTitle = bookTitle,
            destination = dest,
            requestClassification = requestClassification,
            existingEvidence = existingEvidence,
        )

        override suspend fun uncacheAllInLibrary(): Int {
            Timber.i("Removing books from library")
            val cachedTracks = trackRepository.getCachedTracks()
            cachedTracks.forEach { track ->
                downloadedMediaLocator.delete(track)
            }
            trackRepository.uncacheAll()
            bookRepository.uncacheAll()
            return cachedTracks.size
        }

        /**
         * Deletes cached tracks from the filesystem corresponding to [tracks]. Assume all tracks have
         * the correct [MediaItemTrack.parentKey] set
         *
         * Return [Result.success] on successful deletion of all files or [Result.failure] if the
         * deletion of any files fail
         */
        override suspend fun deleteCachedBook(bookId: String) {
            Timber.i("[DOWNLOAD_DELETE] DELETE_DOWNLOAD_START book=${safeBookId(bookId)}")
            try {
                // Extract numeric ID for Fetch group
                val numericBookId = bookId.removePrefix("plex:").toIntOrNull()
                if (numericBookId != null) {
                    fetch.deleteGroup(numericBookId)
                }
                withContext(Dispatchers.IO) {
                    val tracks = trackRepository.getPersistedTracksForAudiobookAsync(bookId)
                    tracks.forEach {
                        if (!downloadedMediaLocator.delete(it)) {
                            throw IllegalStateException(
                                "Unable to remove downloaded file for track ${it.id.substringAfterLast(':')}",
                            )
                        }
                        trackRepository.updateCachedStatus(it.id, false)
                    }
                    bookRepository.updateCachedStatus(bookId, false)
                    Timber.i(
                        "[DOWNLOAD_DELETE] DELETE_DOWNLOAD_COMPLETE book=${safeBookId(bookId)} " +
                            "tracks=${tracks.size} metadataRetained=true",
                    )
                }
                clearState(bookId)
            } catch (error: Throwable) {
                Timber.e(error, "[DOWNLOAD_DELETE] DELETE_DOWNLOAD_FAILED book=${safeBookId(bookId)}")
                throw error
            }
        }

        /** Set of [Audiobook.id] representing all books being actively downloaded */
        private var activeDownloads =
            object : SimpleSet<String> {
                private val internalSet = mutableSetOf<String>()
                override val size: Int
                    get() = internalSet.size

                override fun add(elem: String): Boolean {
                    val changed = internalSet.add(elem)
                    if (changed) _activeBookDownloads.postValue(internalSet.toSet())
                    return changed
                }

                override fun remove(elem: String): Boolean {
                    val changed = internalSet.remove(elem)
                    if (changed) _activeBookDownloads.postValue(internalSet.toSet())
                    return changed
                }

                override fun toString() = internalSet.toString()

                override operator fun contains(elem: String) = internalSet.contains(elem)
            }

        private val _activeBookDownloads = MutableLiveData<Set<String>>()
        override val activeBookDownloads: LiveData<Set<String>>
            get() = _activeBookDownloads

        init {
            Timber.i("[Download] OBSERVER_REGISTERED source=FETCH")
            Timber.i(
                DownloadDiagnostics.fetchConfiguration(
                    configuration = fetch.fetchConfiguration,
                    fetchClosed = fetch.isClosed,
                ),
            )
            ContextCompat.registerReceiver(
                applicationContext,
                downloadListener,
                IntentFilter().apply {
                    addAction(DownloadNotificationWorker.ACTION_CANCEL_BOOK_DOWNLOAD)
                    addAction(DownloadNotificationWorker.ACTION_CANCEL_ALL_DOWNLOADS)
                },
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )

            // singleton so we can observe downloads always
            fetch.addListener(
                object : FetchGroupStartFinishListener() {
                    override fun onStarted(
                        groupId: Int,
                        fetchGroup: FetchGroup,
                    ) {
                        // Convert numeric group ID to String format
                        val bookId = "plex:$groupId"
                        synchronized(stateLock) { replacementInFlight.remove(bookId) }
                        finishRetry(bookId)
                        if (bookId !in activeDownloads) {
                            Timber.i("[Download] START book=${safeBookId(bookId)}")
                        }
                        activeDownloads.add(bookId)
                        publishGroupState(bookId, fetchGroup)
                    }

                    override fun onQueued(
                        groupId: Int,
                        download: Download,
                        waitingNetwork: Boolean,
                        fetchGroup: FetchGroup,
                    ) {
                        Timber.d(DownloadDiagnostics.lifecycle("QUEUED", "plex:$groupId", download))
                        DownloadWriterDiagnostics.lifecycle("QUEUED", "plex:$groupId", download)
                        publishGroupState("plex:$groupId", fetchGroup)
                        super.onQueued(groupId, download, waitingNetwork, fetchGroup)
                    }

                    override fun onStarted(
                        download: Download,
                        downloadBlocks: List<DownloadBlock>,
                        totalBlocks: Int,
                    ) {
                        val bookId = "plex:${download.group}"
                        waitingNetworkBooks.remove(bookId)
                        val startedAt = System.currentTimeMillis()
                        val enqueueAt = synchronized(stateLock) {
                            fetchStartedAt[bookId] = startedAt
                            enqueueStartedAt[bookId]
                        }
                        Timber.i(DownloadDiagnostics.lifecycle("DOWNLOAD_STARTED", bookId, download))
                        DownloadWriterDiagnostics.lifecycle("DOWNLOADING", bookId, download)
                        if (enqueueAt != null) {
                            Timber.i(DownloadDiagnostics.timing("DOWNLOAD_FETCH_STARTED", bookId, startedAt - enqueueAt))
                        }
                        // Fetch emits this callback per track and does not provide the group
                        // snapshot here. Preserve the last aggregate until onProgress supplies
                        // the authoritative group snapshot; never reset a recovered book to 0%.
                        val currentState = downloadStates.value[bookId]
                        publishState(
                            currentState?.copy(
                                status = DownloadStatus.DOWNLOADING,
                                failureReason = null,
                            ) ?: DownloadStateMapper.fromDownloads(
                                bookId = bookId,
                                downloads = listOf(download),
                            ),
                            "DOWNLOADING",
                        )
                        DownloadNotificationWorker.start()
                        super.onStarted(download, downloadBlocks, totalBlocks)
                    }

                    override fun onCompleted(
                        groupId: Int,
                        download: Download,
                        fetchGroup: FetchGroup,
                    ) {
                        DownloadWriterDiagnostics.lifecycle("COMPLETED", "plex:$groupId", download)
                        super.onCompleted(groupId, download, fetchGroup)
                    }

                    override fun onCancelled(
                        groupId: Int,
                        download: Download,
                        fetchGroup: FetchGroup,
                    ) {
                        DownloadWriterDiagnostics.lifecycle("CANCELLED", "plex:$groupId", download)
                        super.onCancelled(groupId, download, fetchGroup)
                    }

                    override fun onError(
                        groupId: Int,
                        download: Download,
                        error: Error,
                        throwable: Throwable?,
                        fetchGroup: FetchGroup,
                    ) {
                        val lifecycle = if (DownloadErrorClassifier.isRecoverable(error)) {
                            "DOWNLOAD_WAITING_NETWORK"
                        } else {
                            "DOWNLOAD_FAILED"
                        }
                        Timber.w(DownloadDiagnostics.lifecycle(lifecycle, "plex:$groupId", download))
                        DownloadWriterDiagnostics.lifecycle("FAILED", "plex:$groupId", download)
                        finishRetry("plex:$groupId")
                        super.onError(groupId, download, error, throwable, fetchGroup)
                    }

                    override fun onPaused(
                        groupId: Int,
                        download: Download,
                        fetchGroup: FetchGroup,
                    ) {
                        val bookId = "plex:$groupId"
                        waitingNetworkBooks.remove(bookId)
                        Timber.i(DownloadDiagnostics.lifecycle("DOWNLOAD_PAUSED", bookId, download))
                        DownloadWriterDiagnostics.lifecycle("PAUSED", bookId, download)
                        publishGroupState(bookId, fetchGroup, authoritativeDownload = download)
                        super.onPaused(groupId, download, fetchGroup)
                    }

                    override fun onFinished(
                        groupId: Int,
                        fetchGroup: FetchGroup,
                    ) {
                        // Convert numeric group ID to String format
                        val bookId = "plex:$groupId"
                        // Handle the various downloaded statuses
                        Timber.i("[Download] FINISHED book=${safeBookId(bookId)} tracks=${fetchGroup.downloads.size}")
                        val downloads = fetchGroup.downloads
                        Timber.i(DownloadDiagnostics.fetchQueueFinished(bookId, downloads))
                        synchronized(stateLock) {
                            if (bookId in cancellationInFlight) {
                                Timber.i(
                                    "[Download] FETCH_FINISH_IGNORED book=${safeBookId(bookId)} " +
                                        "reason=CANCELLATION_IN_FLIGHT",
                                )
                                return
                            }
                            if (bookId in replacementInFlight) {
                                Timber.i(
                                    "[Download] FETCH_FINISH_IGNORED book=${safeBookId(bookId)} " +
                                        "reason=FETCH_GENERATION_REPLACEMENT_IN_FLIGHT",
                                )
                                return
                            }
                        }
                        if (DownloadFetchRowPolicy.isIntentionalRemovalOnly(downloads.map { it.status })) {
                            // remove()/removeGroup() is used to replace only stale Fetch rows.
                            // Its completion callback must not overwrite the state of the fresh
                            // replacement group or remove the durable Chronicle intent.
                            Timber.i(
                                "[Download] FETCH_FINISH_IGNORED book=${safeBookId(bookId)} " +
                                    "reason=INTENTIONAL_ROW_REMOVAL",
                            )
                            return
                        }
                        downloads.forEach { download ->
                            Timber.d(DownloadDiagnostics.lifecycle("FINISHED_ITEM", bookId, download))
                        }
                        val hasRecoverableFailure = downloads.any {
                            (it.status == Status.FAILED || it.error != Error.NONE) &&
                                DownloadErrorClassifier.isRecoverable(it.error)
                        }
                        val hasTerminalFailure = downloads.any {
                            (it.status == Status.FAILED || it.error != Error.NONE) &&
                                !DownloadErrorClassifier.isRecoverable(it.error)
                        }
                        if (hasRecoverableFailure && !hasTerminalFailure) {
                            waitingNetworkBooks.add(bookId)
                        } else {
                            waitingNetworkBooks.remove(bookId)
                        }
                        if (downloads.any { it.status == Status.FAILED || it.error != Error.NONE }) {
                            publishGroupState(bookId, fetchGroup)
                        }
                        if (downloads.isNotEmpty()) {
                            scopeManager.launchSafe(
                                tag = "update-cache-status-$bookId",
                                onError = { error ->
                                    Timber.e("Failed to update cache status for book $bookId: ${error.message}")
                                },
                            ) {
                                withContext(Dispatchers.IO) {
                                    val completionStartedAt = SystemClock.elapsedRealtime()
                                    Timber.i("[Download] COMPLETE_CHECK book=${safeBookId(bookId)}")
                                    val tracksForBook =
                                        trackRepository.getPersistedTracksForAudiobookAsync(bookId)
                                    if (tracksForBook.isEmpty()) {
                                        // Do not turn a Fetch-complete group into either
                                        // Downloaded or Repair Available until Chronicle has the
                                        // authoritative expected-track set.
                                        publishState(
                                            DownloadState.queued(bookId).copy(
                                                bytesDownloaded = downloads.sumOf { it.downloaded.coerceAtLeast(0L) },
                                                totalBytes = downloads.sumOf { it.total.coerceAtLeast(0L) }
                                                    .takeIf { it > 0L },
                                                progressPercent = 99,
                                                failureReason = "WAITING_FOR_TRACK_METADATA",
                                            ),
                                            "VERIFY_DEFERRED",
                                        )
                                        scheduleHydratedVerification(bookId, downloads)
                                        return@withContext
                                    }
                                    val verificationStartedAt = SystemClock.elapsedRealtime()
                                    val validTracks =
                                        tracksForBook.filter { track ->
                                            val trackVerificationStartedAt = SystemClock.elapsedRealtime()
                                            val download = matchDownload(track, downloads)
                                            val file = download?.let(::downloadFile)
                                            val persisted = file != null &&
                                                download.error == Error.NONE &&
                                                downloadedMediaLocator.persistCompleted(
                                                    track,
                                                    file,
                                                    transferEvidence = transferEvidence(download),
                                                )
                                            Timber.i(
                                                DownloadDiagnostics.completionTiming(
                                                    stage = "TRACK_VERIFICATION",
                                                    bookId = bookId,
                                                    trackId = track.id,
                                                    elapsedMs = SystemClock.elapsedRealtime() - trackVerificationStartedAt,
                                                ),
                                            )
                                            if (download != null) {
                                                val evidence = transferEvidence(download)
                                                DownloadWriterDiagnostics.completion(
                                                    bookId = bookId,
                                                    track = track,
                                                    download = download,
                                                    file = file,
                                                    persistedReference = persisted,
                                                    transferEvidence = evidence,
                                                )
                                            }
                                            persisted
                                        }
                                    Timber.i(
                                        DownloadDiagnostics.completionTiming(
                                            stage = "TOTAL_VERIFICATION",
                                            bookId = bookId,
                                            elapsedMs = SystemClock.elapsedRealtime() - verificationStartedAt,
                                        ),
                                    )
                                    val metadataPersistenceStartedAt = SystemClock.elapsedRealtime()
                                    tracksForBook.forEach { track ->
                                        val valid = validTracks.any { it.id == track.id }
                                        trackRepository.updateCachedStatus(track.id, valid)
                                        chapterDao.updateCachedStatusForTrack(bookId, track.id, valid)
                                    }
                                    val bookDownloaded = validTracks.size == tracksForBook.size && tracksForBook.isNotEmpty()
                                    Timber.i("Marked ${validTracks.size}/${tracksForBook.size} tracks as cached for ($bookId)")
                                    bookRepository.updateCachedStatus(bookId, bookDownloaded)
                                    Timber.i(
                                        DownloadDiagnostics.completionTiming(
                                            stage = "METADATA_PERSISTENCE",
                                            bookId = bookId,
                                            elapsedMs = SystemClock.elapsedRealtime() - metadataPersistenceStartedAt,
                                        ),
                                    )
                                    val allCompleted = downloads.all { it.status == Status.COMPLETED }
                                    val aggregateState = DownloadStateMapper.fromDownloads(
                                        bookId = bookId,
                                        downloads = downloads,
                                    )
                                    val wasRepairing = downloadStates.value[bookId]?.status == DownloadStatus.REPAIRING
                                    val finalState = when {
                                        allCompleted && bookDownloaded -> DownloadState(
                                            bookId = bookId,
                                            status = DownloadStatus.COMPLETED,
                                            bytesDownloaded = aggregateState.bytesDownloaded,
                                            totalBytes = aggregateState.totalBytes,
                                            progressPercent = 100,
                                        )
                                        hasTerminalFailure -> DownloadState(
                                            bookId = bookId,
                                            status = DownloadStatus.FAILED,
                                            failureReason = downloads.firstOrNull {
                                                (it.status == Status.FAILED || it.error != Error.NONE) &&
                                                    !DownloadErrorClassifier.isRecoverable(it.error)
                                            }?.let { download ->
                                                if (download.error == Error.NONE) "FETCH_${download.status.name}" else download.error.name
                                            },
                                        )
                                        hasRecoverableFailure -> DownloadStateMapper.fromDownloads(
                                            bookId = bookId,
                                            downloads = downloads,
                                            waitingForNetwork = true,
                                        )
                                        downloads.all { it.status == Status.CANCELLED } -> DownloadState.cancelled(bookId)
                                        else -> DownloadState.repairable(
                                            bookId = bookId,
                                            reason = "LOCAL_FILE_UNAVAILABLE",
                                        ).copy(
                                            bytesDownloaded = aggregateState.bytesDownloaded,
                                            totalBytes = aggregateState.totalBytes,
                                            progressPercent = aggregateState.progressPercent,
                                        )
                                    }
                                    publishState(
                                        finalState,
                                        when (finalState.status) {
                                            DownloadStatus.COMPLETED -> "COMPLETE"
                                            DownloadStatus.WAITING_NETWORK -> "WAITING_NETWORK"
                                            DownloadStatus.REPAIRABLE -> "REPAIRABLE"
                                            else -> "FAILED"
                                        },
                                    )
                                    val pendingIntentRetained = DownloadRecoveryIntentDecision.retainAfterFetchFinished(
                                        fetchStatuses = downloads.map { it.status },
                                        finalStatus = finalState.status,
                                    )
                                    if (pendingIntentRetained) {
                                        rememberPendingDownload(bookId)
                                    } else if (finalState.status in setOf(
                                            DownloadStatus.COMPLETED,
                                            DownloadStatus.CANCELLED,
                                            DownloadStatus.FAILED,
                                        ) || finalState.status == DownloadStatus.REPAIRABLE) {
                                        removePendingDownload(bookId)
                                    }
                                    Timber.i(
                                        DownloadDiagnostics.finalClassification(
                                            bookId = bookId,
                                            status = finalState.status,
                                            validTracks = validTracks.size,
                                            requiredTracks = tracksForBook.size,
                                            pendingIntentRetained = pendingIntentRetained,
                                            reason = finalState.failureReason,
                                        ),
                                    )
                                    activeDownloads.remove(bookId)
                                    if (finalState.status == DownloadStatus.COMPLETED) {
                                        removePendingDownload(bookId)
                                        // Remove only Fetch rows; Chronicle owns the verified files.
                                        fetch.removeGroup(groupId)
                                    }
                                    if (wasRepairing) {
                                        if (finalState.status == DownloadStatus.COMPLETED) {
                                            Timber.i("[Download] DOWNLOAD_REPAIR_COMPLETED book=${safeBookId(bookId)}")
                                        } else {
                                            Timber.w(
                                                "[Download] DOWNLOAD_REPAIR_FAILED book=${safeBookId(bookId)} " +
                                                    "status=${finalState.status} reason=${finalState.failureReason ?: "UNKNOWN"}",
                                            )
                                        }
                                    }
                                    when (finalState.status) {
                                        DownloadStatus.COMPLETED ->
                                            Timber.i("[Download] DOWNLOAD_COMPLETED book=${safeBookId(bookId)}")
                                        DownloadStatus.WAITING_NETWORK,
                                        DownloadStatus.FAILED,
                                        DownloadStatus.REPAIRABLE -> Timber.w(
                                            "[Download] DOWNLOAD_FAILED book=${safeBookId(bookId)} " +
                                                "reason=${finalState.failureReason ?: "UNKNOWN"}",
                                        )
                                        DownloadStatus.CANCELLED ->
                                            Timber.i("[Download] DOWNLOAD_CANCELLED book=${safeBookId(bookId)}")
                                        else -> Unit
                                    }
                                    Timber.i(
                                        DownloadDiagnostics.completionTiming(
                                            stage = "TOTAL_COMPLETION",
                                            bookId = bookId,
                                            elapsedMs = SystemClock.elapsedRealtime() - completionStartedAt,
                                        ),
                                    )
                                }
                            }
                        }
                    }

                    override fun onWaitingNetwork(
                        groupId: Int,
                        download: Download,
                        fetchGroup: FetchGroup,
                    ) {
                        val bookId = "plex:$groupId"
                        Timber.i(DownloadDiagnostics.lifecycle("DOWNLOAD_WAITING_NETWORK", bookId, download))
                        DownloadWriterDiagnostics.lifecycle("PAUSED", bookId, download)
                        waitingNetworkBooks.add(bookId)
                        publishGroupState(bookId, fetchGroup)
                        super.onWaitingNetwork(groupId, download, fetchGroup)
                    }

                    override fun onResumed(
                        groupId: Int,
                        download: Download,
                        fetchGroup: FetchGroup,
                    ) {
                        val bookId = "plex:$groupId"
                        finishRetry(bookId)
                        Timber.i(DownloadDiagnostics.lifecycle("DOWNLOAD_RESUMED", bookId, download))
                        DownloadWriterDiagnostics.lifecycle("DOWNLOADING", bookId, download)
                        waitingNetworkBooks.remove(bookId)
                        publishGroupState(bookId, fetchGroup, authoritativeDownload = download)
                        super.onResumed(groupId, download, fetchGroup)
                    }

                    override fun onProgress(
                        groupId: Int,
                        download: Download,
                        etaInMilliSeconds: Long,
                        downloadedBytesPerSecond: Long,
                        fetchGroup: FetchGroup,
                    ) {
                        val bookId = "plex:$groupId"
                        if (download.downloaded > 0L) {
                            val shouldLogFirstByte = synchronized(stateLock) { firstByteLogged.add(bookId) }
                            if (shouldLogFirstByte) {
                                val startedAt = synchronized(stateLock) { fetchStartedAt[bookId] }
                                if (startedAt != null) {
                                    Timber.i(
                                        DownloadDiagnostics.timing(
                                            "DOWNLOAD_FIRST_BYTE",
                                            bookId,
                                            System.currentTimeMillis() - startedAt,
                                        ),
                                    )
                                }
                            }
                        }
                        waitingNetworkBooks.remove(bookId)
                        val shouldLogProgress = synchronized(stateLock) {
                            val previous = lastLoggedProgressDiagnostic[bookId]
                            val current = download.progress.coerceIn(0, 100)
                            val due = previous == null || kotlin.math.abs(current - previous) >= 5
                            if (due) lastLoggedProgressDiagnostic[bookId] = current
                            due
                        }
                        if (shouldLogProgress) {
                            Timber.i(DownloadDiagnostics.lifecycle("DOWNLOAD_PROGRESS", bookId, download))
                        }
                        if (DownloadWriterDiagnostics.shouldLogProgress(download)) {
                            DownloadWriterDiagnostics.lifecycle("DOWNLOADING", bookId, download)
                        }
                        publishGroupState(bookId, fetchGroup, authoritativeDownload = download)
                        super.onProgress(groupId, download, etaInMilliSeconds, downloadedBytesPerSecond, fetchGroup)
                    }
                },
            )
            Timber.i("[Download] RECONCILE_START source=FETCH")
            fetch.getDownloads { downloads ->
                Timber.i(
                    "[Download] RECONCILE_RESULT source=FETCH downloads=${downloads.size} " +
                        "groups=${downloads.map { it.group }.distinct().size}",
                )
                downloads.groupBy { it.group }.forEach { (groupId, groupDownloads) ->
                    val bookId = "plex:$groupId"
                    val state = DownloadStateMapper.fromDownloads(
                        bookId = bookId,
                        downloads = groupDownloads,
                        waitingForNetwork = bookId in waitingNetworkBooks,
                    )
                    if (state.status == DownloadStatus.COMPLETED) {
                        reconcileHydratedCompletion(bookId, groupDownloads, state)
                    } else {
                        publishState(state, "HYDRATE")
                    }
                }
                Timber.i("[Download] RECONCILE_COMPLETE source=FETCH")
            }

            // A request started while Plex was unreachable never creates a Fetch row, so Fetch
            // cannot observe a later network gain for it. Keep that intent durable and replay it
            // when the shared network monitor reports connectivity again.
            scopeManager.launchSafe(
                tag = "download-network-recovery",
                onError = { error -> Timber.e(error.cause, "[Download] NETWORK_RECOVERY_OBSERVER_FAILED reason=${error.message}") },
            ) {
                networkMonitor.awaitNetworkAvailable().collect {
                    recoverPendingDownloads()
                }
            }
        }

        private suspend fun recoverPendingDownloads() {
            val pendingIds = pendingDownloadIds()
            Timber.i(
                DownloadDiagnostics.recoveryEventReceived(
                    pendingCount = pendingIds.size,
                    generation = networkMonitor.networkGeneration,
                ),
            )
            pendingIds.forEach { bookId ->
                val existingFetchDownloads = fetchDownloadsInGroup(bookId)
                Timber.i(
                    DownloadDiagnostics.recoveryDiscovery(
                        bookId = bookId,
                        pending = bookId in pendingDownloadIds(),
                        fetchCount = existingFetchDownloads.size,
                        canonicalState = downloadStates.value[bookId]?.status,
                    ),
                )
                val audiobook = withContext(Dispatchers.IO) {
                    bookRepository.getAudiobookAsync(bookId)
                }
                if (audiobook == null) {
                    // Keep the durable intent. A process recreation can observe the network gain
                    // before Room has finished hydrating the audiobook row.
                    Timber.w(
                        DownloadDiagnostics.recoveryEligibility(
                            bookId = bookId,
                            decision = "DEFER",
                            reason = "AUDIOBOOK_NOT_FOUND",
                        ),
                    )
                    return@forEach
                }
                val recoveryOperation = DownloadRetryPlanner.plan(existingFetchDownloads)
                when (recoveryOperation) {
                    FetchRetryOperation.NO_OP -> {
                        // An active Fetch row is now the transfer owner, but the Chronicle intent
                        // remains until local verification succeeds. This covers Fetch rows that
                        // are later removed without a terminal callback.
                        Timber.i(
                            DownloadDiagnostics.recoveryEligibility(
                                bookId = bookId,
                                decision = "KEEP_FETCH_WORK",
                                reason = "FETCH_ACTIVE",
                            ),
                        )
                    }
                    FetchRetryOperation.RETRY_GROUP,
                    FetchRetryOperation.RESUME_GROUP,
                    FetchRetryOperation.RECONCILE_COMPLETION,
                    -> {
                        // Do not discard the pending marker until Fetch has accepted durable
                        // work. This repairs queued/failed rows left by an earlier offline gain.
                        Timber.i(
                            DownloadDiagnostics.recoveryEligibility(
                                bookId = bookId,
                                decision = recoveryOperation.name,
                                reason = "FETCH_ROW_PRESENT",
                            ),
                        )
                        retryDownload(bookId, audiobook.title)
                    }
                    FetchRetryOperation.RECONSTRUCT_GROUP -> {
                        Timber.i(
                            DownloadDiagnostics.recoveryEligibility(
                                bookId = bookId,
                                decision = "RECONSTRUCT_GROUP",
                                reason = if (existingFetchDownloads.isEmpty()) "NO_FETCH_ROW" else "NO_REUSABLE_FETCH_ROW",
                            ),
                        )
                        startDownload(
                            bookId = bookId,
                            bookTitle = audiobook.title,
                            allowWaitingNetworkRetry = true,
                        )
                        schedulePendingDownloadRecovery(bookId, audiobook.title)
                    }
                }
            }
        }

        /** Give Plex connection re-resolution a bounded opportunity after Android reports gain. */
        private fun schedulePendingDownloadRecovery(bookId: String, bookTitle: String) {
            scopeManager.launchSafe(
                tag = "download-network-retry-$bookId",
                onError = { error ->
                    Timber.w(error.cause, "[Download] NETWORK_RECOVERY_RETRY_FAILED book=${safeBookId(bookId)} reason=${error.message}")
                },
            ) {
                val deadline = System.currentTimeMillis() + NETWORK_RECOVERY_WINDOW_MS
                var attempts = 0
                while (System.currentTimeMillis() < deadline) {
                    delay(NETWORK_RECOVERY_RETRY_DELAY_MS)
                    if (bookId !in pendingDownloadIds()) return@launchSafe
                    val existingFetchDownloads = fetchDownloadsInGroup(bookId)
                    if (DownloadRetryPlanner.plan(existingFetchDownloads) == FetchRetryOperation.NO_OP) {
                        Timber.i(
                            DownloadDiagnostics.recoveryEligibility(
                                bookId = bookId,
                                decision = "KEEP_FETCH_WORK",
                                reason = "FETCH_BECAME_ACTIVE",
                            ),
                        )
                        return@launchSafe
                    }
                    if (existingFetchDownloads.isNotEmpty()) {
                        // A queued/paused Fetch group is already durable work. Rebuilding it on
                        // every probe would race Fetch's scheduler and produce repeated 0% starts.
                        Timber.i(
                            DownloadDiagnostics.recoveryScheduleDeferred(
                                bookId = bookId,
                                reason = "FETCH_ROW_PRESENT_${DownloadRetryPlanner.plan(existingFetchDownloads).name}",
                            ),
                        )
                        return@launchSafe
                    }
                    if (scopeManager.isActive("download-book-$bookId")) {
                        Timber.i(
                            DownloadDiagnostics.recoveryScheduleDeferred(
                                bookId = bookId,
                                reason = "REQUEST_PREPARATION_ACTIVE",
                            ),
                        )
                        continue
                    }
                    attempts += 1
                    Timber.i(
                        DownloadDiagnostics.recoveryScheduleAttempt(
                            bookId = bookId,
                            attempt = attempts,
                            reason = "NO_FETCH_WORK",
                        ),
                    )
                    startDownload(
                        bookId = bookId,
                        bookTitle = bookTitle,
                        allowWaitingNetworkRetry = true,
                    )
                }
                Timber.w(DownloadDiagnostics.recoveryScheduleExhausted(bookId, attempts))
            }
        }

        private fun reconcileHydratedCompletion(
            bookId: String,
            downloads: List<Download>,
            fetchState: DownloadState,
        ) {
            scopeManager.launchSafe(tag = "verify-download-state-$bookId") {
                withContext(Dispatchers.IO) {
                    val tracks = trackRepository.getPersistedTracksForAudiobookAsync(bookId)
                    if (tracks.isEmpty()) {
                        publishState(
                            fetchState.copy(
                                status = DownloadStatus.QUEUED,
                                progressPercent = fetchState.progressPercent?.coerceAtMost(99),
                                failureReason = "WAITING_FOR_TRACK_METADATA",
                            ),
                            "VERIFY_DEFERRED",
                        )
                        return@withContext
                    }
                    val validTracks = tracks.filter { track ->
                        val download = matchDownload(track, downloads)
                        val file = download?.let(::downloadFile)
                        file != null &&
                            download.status == Status.COMPLETED &&
                            downloadedMediaLocator.persistCompleted(
                                track,
                                file,
                                transferEvidence = transferEvidence(download),
                            )
                    }
                    val localComplete = tracks.isNotEmpty() && validTracks.size == tracks.size
                    tracks.forEach { track ->
                        val valid = validTracks.any { it.id == track.id }
                        trackRepository.updateCachedStatus(track.id, valid)
                        chapterDao.updateCachedStatusForTrack(bookId, track.id, valid)
                    }
                    bookRepository.updateCachedStatus(bookId, localComplete)
                    publishState(
                        if (localComplete) {
                            fetchState
                        } else {
                            DownloadState.repairable(bookId, "LOCAL_FILE_UNAVAILABLE").copy(
                                bytesDownloaded = fetchState.bytesDownloaded,
                                totalBytes = fetchState.totalBytes,
                                progressPercent = fetchState.progressPercent,
                            )
                        },
                        "HYDRATE",
                    )
                    activeDownloads.remove(bookId)
                }
            }
        }

        private fun scheduleHydratedVerification(
            bookId: String,
            downloads: List<Download>,
            attempt: Int = 0,
        ) {
            if (attempt >= MAX_METADATA_VERIFICATION_ATTEMPTS) return
            scopeManager.launchSafe(
                tag = "verify-download-state-retry-$bookId",
                onError = { error -> Timber.w(error.cause, "[Download] VERIFY_RETRY_FAILED book=${safeBookId(bookId)} reason=${error.message}") },
            ) {
                delay(METADATA_VERIFICATION_RETRY_DELAY_MS * (attempt + 1))
                val tracks = withContext(Dispatchers.IO) {
                    trackRepository.getPersistedTracksForAudiobookAsync(bookId)
                }
                if (tracks.isEmpty()) {
                    publishState(
                        DownloadState.queued(bookId).copy(failureReason = "WAITING_FOR_TRACK_METADATA"),
                        "VERIFY_DEFERRED",
                    )
                    scheduleHydratedVerification(bookId, downloads, attempt + 1)
                } else {
                    reconcileHydratedCompletion(
                        bookId = bookId,
                        downloads = downloads,
                        fetchState = DownloadStateMapper.fromDownloads(bookId, downloads),
                    )
                }
            }
        }

        /** Reconciles a book whose required files are already valid without touching Fetch. */
        private suspend fun reconcileValidatedLocalCompletion(
            bookId: String,
            source: String,
        ): Boolean {
            val tracks = trackRepository.getPersistedTracksForAudiobookAsync(bookId)
            if (tracks.isEmpty()) {
                Timber.w("[Download] LOCAL_RECONCILE_FAILED book=${safeBookId(bookId)} reason=NO_TRACK_METADATA")
                return false
            }
            val validTrackIds = tracks.filter { track ->
                downloadedMediaLocator.locate(track).localFile != null
            }.map { it.id }.toSet()
            val allValid = validTrackIds.size == tracks.size
            tracks.forEach { track ->
                val valid = track.id in validTrackIds
                trackRepository.updateCachedStatus(track.id, valid)
                chapterDao.updateCachedStatusForTrack(bookId, track.id, valid)
            }
            bookRepository.updateCachedStatus(bookId, allValid)
            if (allValid) {
                val totalBytes = tracks.sumOf { it.size.coerceAtLeast(0L) }.takeIf { it > 0L }
                publishState(
                    DownloadState(
                        bookId = bookId,
                        status = DownloadStatus.COMPLETED,
                        bytesDownloaded = totalBytes ?: 0L,
                        totalBytes = totalBytes,
                        progressPercent = 100,
                    ),
                    "LOCAL_RECONCILE_COMPLETED",
                )
                Timber.i("[Download] LOCAL_RECONCILE_COMPLETED book=${safeBookId(bookId)} source=$source")
            }
            return allValid
        }

        /**
         * Update [trackRepository] and [bookRepository] to reflect downloaded files
         *
         * Deletes files for [Audiobook]s no longer in the database and updates [Audiobook.isCached]
         * for downloaded files which no longer exist on the file system
         */
        override suspend fun refreshTrackDownloadedStatus() {
            val reportedCachedKeys = trackRepository.getCachedTracks().map { it.id }
            val alteredTracks = mutableListOf<String>()
            val candidateTrackIds = boundedReconciliationTrackIds(
                trackRepository.getCachedTracks().map { it.id },
                downloadedMediaLocator.referencedTrackIds(),
            )
            val candidateTracks =
                candidateTrackIds
                    .mapNotNull { trackRepository.getTrackAsync(it) }
            Timber.i(
                "[LocalMedia] BACKGROUND_RECONCILE candidates=${candidateTrackIds.size} " +
                    "inspected=${candidateTracks.size}",
            )
            candidateTracks.forEach { track ->
                val inspection = downloadedMediaLocator.locate(track)
                val localFile = inspection.localFile
                val shouldBeCached = localFile != null
                if (track.cached != shouldBeCached) {
                    Timber.i("[LocalMedia] CACHE_REPAIRED track=${track.id.substringAfterLast(':')} cached=$shouldBeCached")
                    alteredTracks.add(track.id)
                    trackRepository.updateCachedStatus(track.id, shouldBeCached)
                }
                if (localFile != null) downloadedMediaLocator.persistCompleted(track, localFile)
                if (track.cached && localFile == null && !inspection.fileExists && track.id in reportedCachedKeys) {
                    downloadedMediaLocator.clear(track.id)
                }
            }

            // Reconcile every candidate book, not only tracks whose Room bit changed. This is
            // important after a restart: a valid file may already have cached=true while the
            // book-level state is still stale FAILED/REPAIRABLE.
            val booksToReconcile = (
                candidateTracks.map { it.parentKey } +
                    alteredTracks.map { trackRepository.getBookIdForTrack(it) }
                ).filter { it != NO_AUDIOBOOK_FOUND_ID }.distinct()
            booksToReconcile.forEach { bookId: String ->
                Timber.i("Book: $bookId")
                if (bookId == NO_AUDIOBOOK_FOUND_ID) {
                    return@forEach
                }
                val bookTracks = trackRepository.getPersistedTracksForAudiobookAsync(bookId)
                val validByTrack = bookTracks.associate { track ->
                    track.id to (downloadedMediaLocator.locate(track).localFile != null)
                }
                bookTracks.forEach { track ->
                    val valid = validByTrack[track.id] == true
                    if (track.cached != valid) trackRepository.updateCachedStatus(track.id, valid)
                    chapterDao.updateCachedStatusForTrack(bookId, track.id, valid)
                }
                val isBookCached = bookTracks.isNotEmpty() && validByTrack.values.all { it }
                val book = bookRepository.getAudiobookAsync(bookId)
                if (book != null) {
                    bookRepository.update(
                        book.copy(
                            isCached = isBookCached,
                            chapters = book.chapters.map { chapter ->
                                chapter.copy(downloaded = validByTrack[chapter.trackId] == true)
                            },
                        ),
                    )
                }
                when (
                    DownloadReconciliationDecision.decide(
                        hasTracks = bookTracks.isNotEmpty(),
                        allTracksValid = isBookCached,
                        hasCachedEvidence = bookTracks.any { it.cached },
                        previousStatus = downloadStates.value[bookId]?.status,
                    )
                ) {
                    DownloadStatus.COMPLETED -> {
                    publishState(
                        DownloadState(
                            bookId = bookId,
                            status = DownloadStatus.COMPLETED,
                            progressPercent = 100,
                        ),
                        "BACKGROUND_RECONCILE_COMPLETED",
                    )
                    }
                    DownloadStatus.REPAIRABLE -> {
                    // A repair warning is valid only after the authoritative local inspection
                    // above has found at least one missing/invalid required track. Conversely,
                    // a stale completed/repairable state must not survive a successful scan.
                    publishState(
                        DownloadState.repairable(bookId, "LOCAL_FILE_UNAVAILABLE"),
                        "BACKGROUND_RECONCILE_REPAIRABLE",
                    )
                    }
                    null -> Unit
                    else -> Unit
                }
            }
        }

        /**
         * Cancels all pending download operations.
         * Call this when the manager is no longer needed to prevent leaks.
         */
        fun cancelAllDownloads() {
            scopeManager.cancelAll()
        }

        private fun safeBookId(bookId: String): String = bookId.substringAfterLast(':')

        private fun transferEvidence(download: Download): DownloadedMediaIntegrity.TransferEvidence =
            DownloadedMediaIntegrity.TransferEvidence(
                completed = download.status == Status.COMPLETED && download.error == Error.NONE,
                downloadedBytes = download.downloaded,
                totalBytes = download.total,
            )

        private fun finishRetry(bookId: String) {
            retryingBooks.finish(bookId)
        }

        /**
         * Fetch's retry/resume callback reports a database transition to QUEUED. Give its
         * priority processor one bounded scheduling interval to produce a real transfer event;
         * if it does not, replace only this stale group once. This prevents the per-book gate from
         * becoming permanent while preserving legitimate queue back-pressure.
         */
        private fun scheduleRetryDispatchProbe(
            bookId: String,
            bookTitle: String,
            numericBookId: Int,
        ) {
            scopeManager.launchSafe(
                tag = "retry-dispatch-$bookId",
                onError = { error ->
                    finishRetry(bookId)
                    publishState(
                        DownloadState(
                            bookId = bookId,
                            status = DownloadStatus.WAITING_NETWORK,
                            failureReason = "FETCH_DISPATCH_CHECK_FAILED",
                        ),
                        "WAITING_NETWORK",
                    )
                    Timber.w(
                        "[Download] RETRY_DISPATCH_CHECK_FAILED book=${safeBookId(bookId)} reason=${error.message}",
                    )
                },
            ) {
                delay(RETRY_DISPATCH_PROBE_DELAY_MS)
                fetch.getDownloads { allDownloads ->
                    fetch.getDownloadsInGroup(numericBookId) { groupDownloads ->
                        val configuration = fetch.fetchConfiguration
                        val activeCount = allDownloads.count { it.status == Status.DOWNLOADING }
                        val decision = DownloadRetryDispatchPlanner.plan(
                            groupDownloads = groupDownloads,
                            allDownloads = allDownloads,
                            concurrentLimit = configuration.concurrentLimit,
                            fetchClosed = fetch.isClosed,
                        )
                        Timber.i(
                            DownloadDiagnostics.retryDispatch(
                                bookId = bookId,
                                downloads = groupDownloads,
                                activeCount = activeCount,
                                concurrentLimit = configuration.concurrentLimit,
                                fetchClosed = fetch.isClosed,
                                decision = decision.name,
                            ),
                        )
                        when (decision) {
                            FetchRetryDispatchAction.ACTIVE -> {
                                finishRetry(bookId)
                                publishState(
                                    DownloadStateMapper.fromDownloads(bookId, groupDownloads),
                                    "DOWNLOADING",
                                )
                            }
                            FetchRetryDispatchAction.WAITING_FOR_CAPACITY -> {
                                finishRetry(bookId)
                                publishState(
                                    DownloadStateMapper.fromDownloads(bookId, groupDownloads),
                                    "QUEUED_CAPACITY",
                                )
                            }
                            FetchRetryDispatchAction.RECONSTRUCT -> {
                                Timber.w(
                                    "[Download] RETRY_RECONSTRUCT_STALLED book=${safeBookId(bookId)} " +
                                        "reason=queued_without_dispatch",
                                )
                                replaceFetchGroup(
                                    bookId = bookId,
                                    bookTitle = bookTitle,
                                    numericBookId = numericBookId,
                                )
                            }
                            FetchRetryDispatchAction.FETCH_CLOSED -> {
                                finishRetry(bookId)
                                publishState(
                                    DownloadState(
                                        bookId = bookId,
                                        status = DownloadStatus.WAITING_NETWORK,
                                        failureReason = "FETCH_CLOSED",
                                    ),
                                    "WAITING_NETWORK",
                                )
                            }
                            FetchRetryDispatchAction.NO_GROUP -> {
                                finishRetry(bookId)
                                publishState(
                                    DownloadState(
                                        bookId = bookId,
                                        status = DownloadStatus.WAITING_NETWORK,
                                        failureReason = "FETCH_DISPATCH_NOT_OBSERVED",
                                    ),
                                    "WAITING_NETWORK",
                                )
                            }
                        }
                    }
                }
            }
        }

        /**
         * A retry/resume callback is allowed to reach Fetch only after its persisted offsets have
         * been reconciled with the files currently on disk. Unsafe rows are removed first, then a
         * new staging request is created so UPDATE_ACCORDINGLY cannot reuse the stale offset.
         */
        private fun reconcileAndResumeFetch(
            bookId: String,
            bookTitle: String,
            numericBookId: Int,
            downloads: List<Download>,
            operation: FetchRetryOperation,
            requestIds: List<Int>,
            onAccepted: (List<Download>) -> Unit,
            onError: (Error) -> Unit,
        ) {
            scopeManager.launchSafe(
                tag = "reconcile-fetch-resume-$bookId",
                onError = { error ->
                    finishRetry(bookId)
                    Timber.e(
                        "[Download] RESUME_RECONCILIATION_FAILED book=${safeBookId(bookId)} " +
                            "reason=${error::class.simpleName}",
                    )
                    startDownload(
                        bookId = bookId,
                        bookTitle = bookTitle,
                        allowWaitingNetworkRetry = true,
                        onRetryEnqueueSettled = { finishRetry(bookId) },
                    )
                },
            ) {
                val tracks = trackRepository.getPersistedTracksForAudiobookAsync(bookId)
                val unsafe = downloads.filter { download ->
                    if (DownloadFetchRowPolicy.isSchedulerOwned(download.status)) {
                        Timber.i(
                            "[Download] FETCH_ROW_RETAINED book=${safeBookId(bookId)} " +
                                "requestId=${download.id} status=${download.status.name} " +
                                "reason=ACTIVE_RECONCILIATION_GUARD",
                        )
                        return@filter false
                    }
                    val track = tracks.firstOrNull { matchesTrack(download, it) }
                    val file = downloadFile(download)
                    track == null || !DownloadResumePlanner.inspect(
                        downloadedBytes = download.downloaded,
                        fetchTotalBytes = download.total,
                        expectedBytes = track.size.takeIf { it > 0L },
                        destinationExists = file?.isFile == true,
                        destinationBytes = file?.length(),
                        requestIdentityMatches = file != null,
                    ).accepted
                }
                if (unsafe.isNotEmpty()) {
                    unsafe.forEach { download ->
                        val track = tracks.firstOrNull { matchesTrack(download, it) }
                        if (!retireFetchRow(
                                requestId = download.id,
                                bookId = bookId,
                                trackId = track?.id,
                                reason = "RESUME_FILE_MISMATCH",
                            )) {
                            throw IllegalStateException("Unable to retire inconsistent Fetch row ${download.id}")
                        }
                        Timber.i(
                            "[Download] FETCH_ROW_RETIRED book=${safeBookId(bookId)} " +
                                "requestId=${download.id} reason=RESUME_FILE_MISMATCH",
                        )
                        DownloadWriterDiagnostics.rowRetired(
                            bookId,
                            track,
                            download.id,
                            "RESUME_FILE_MISMATCH",
                        )
                    }
                    startDownload(
                        bookId = bookId,
                        bookTitle = bookTitle,
                        allowWaitingNetworkRetry = true,
                        onRetryEnqueueSettled = { finishRetry(bookId) },
                    )
                    return@launchSafe
                }
                when (operation) {
                    FetchRetryOperation.RETRY_GROUP -> fetch.retry(requestIds, onAccepted, onError)
                    FetchRetryOperation.RESUME_GROUP -> fetch.resumeGroup(numericBookId, onAccepted, onError)
                    else -> error("Unexpected resume operation: $operation")
                }
            }
        }

        private fun replaceFetchGroup(
            bookId: String,
            bookTitle: String,
            numericBookId: Int,
        ) {
            // Remove only the Fetch rows. Fetch.deleteGroup also deletes destination files, which
            // can leave UPDATE_ACCORDINGLY's persisted offset pointing at a newly empty file.
            synchronized(stateLock) { replacementInFlight.add(bookId) }
            fetch.removeGroup(
                numericBookId,
                {
                    synchronized(stateLock) { replacementInFlight.remove(bookId) }
                    publishState(DownloadState.repairing(bookId), "REPAIR_ENQUEUE")
                    startDownload(
                        bookId = bookId,
                        bookTitle = bookTitle,
                        allowWaitingNetworkRetry = true,
                        onRetryEnqueueSettled = { settleReconstructedRetry(bookId) },
                    )
                },
                { error ->
                    synchronized(stateLock) { replacementInFlight.remove(bookId) }
                    finishRetry(bookId)
                    Timber.w("[Download] DOWNLOAD_REPAIR_FAILED book=${safeBookId(bookId)} reason=${error.name}")
                    val recoverable = DownloadErrorClassifier.isRecoverable(error)
                    publishState(
                        DownloadState(
                            bookId = bookId,
                            status = if (recoverable) DownloadStatus.WAITING_NETWORK else DownloadStatus.FAILED,
                            failureReason = error.name,
                        ),
                        if (recoverable) "WAITING_NETWORK" else "FAILED",
                    )
                },
            )
        }

        private fun settleReconstructedRetry(bookId: String) {
            finishRetry(bookId)
            // If no lifecycle callback superseded the transitional marker, make the
            // recovery actionable instead of leaving the UI in an indefinite spinner.
            if (downloadStates.value[bookId]?.status in setOf(DownloadStatus.QUEUED, DownloadStatus.REPAIRING)) {
                publishState(
                    DownloadState(
                        bookId = bookId,
                        status = DownloadStatus.WAITING_NETWORK,
                        failureReason = "FETCH_DISPATCH_PENDING",
                    ),
                    "WAITING_NETWORK",
                )
            }
        }

        private fun publishGroupState(
            bookId: String,
            fetchGroup: FetchGroup,
            authoritativeDownload: Download? = null,
        ) {
            val state = authoritativeDownload?.let { download ->
                DownloadStateMapper.fromGroupEvent(
                    bookId = bookId,
                    groupDownloads = fetchGroup.downloads,
                    authoritativeDownload = download,
                    waitingForNetwork = bookId in waitingNetworkBooks,
                )
            } ?: DownloadStateMapper.fromDownloads(
                bookId = bookId,
                downloads = fetchGroup.downloads,
                waitingForNetwork = bookId in waitingNetworkBooks,
            )
            // COMPLETED is published only after local-file reconciliation in onFinished.
            if (state.status != DownloadStatus.COMPLETED) publishState(state, null)
        }

        private fun publishState(
            state: DownloadState,
            event: String?,
        ) {
            synchronized(stateLock) {
                if (_downloadStates.value[state.bookId] == state) return
                _downloadStates.value = _downloadStates.value + (state.bookId to state)
                val active = _downloadStates.value
                    .filterValues {
                        it.status in setOf(
                            DownloadStatus.QUEUED,
                            DownloadStatus.CONNECTING,
                            DownloadStatus.DOWNLOADING,
                            DownloadStatus.REPAIRING,
                            DownloadStatus.PAUSED,
                            DownloadStatus.WAITING_NETWORK,
                        )
                    }
                    .keys
                _activeBookDownloads.postValue(active)
                val previousProgress = lastLoggedProgress[state.bookId]
                val progressChanged = state.progressPercent != null &&
                    (previousProgress == null || kotlin.math.abs(state.progressPercent - previousProgress) >= 5)
                if (event != null || progressChanged) {
                    val suffix = state.progressPercent?.let { " percent=$it" } ?: ""
                    Timber.i("[Download] ${event ?: "PROGRESS"} book=${safeBookId(state.bookId)} status=${state.status}$suffix")
                    lastLoggedProgress[state.bookId] = state.progressPercent
                    FeedbackDiagnosticsRegistry.record(
                        "DOWNLOAD",
                        event ?: "PROGRESS",
                        mapOf("status" to state.status.name, "progress_bucket" to ((state.progressPercent ?: -1) / 5 * 5).toString()),
                    )
                }
            }
        }

        private fun clearState(bookId: String) {
            synchronized(stateLock) {
                retryingBooks.finish(bookId)
                _downloadStates.value = _downloadStates.value - bookId
                waitingNetworkBooks.remove(bookId)
                contextWaitingNetworkBooks.remove(bookId)
                lastLoggedProgress.remove(bookId)
                lastLoggedProgressDiagnostic.remove(bookId)
                requestStartedAt.remove(bookId)
                enqueueStartedAt.remove(bookId)
                fetchStartedAt.remove(bookId)
                firstByteLogged.remove(bookId)
                _activeBookDownloads.postValue(
                    _downloadStates.value
                        .filterValues { it.status in setOf(
                            DownloadStatus.QUEUED,
                            DownloadStatus.CONNECTING,
                            DownloadStatus.DOWNLOADING,
                            DownloadStatus.REPAIRING,
                            DownloadStatus.PAUSED,
                            DownloadStatus.WAITING_NETWORK,
                        ) }
                        .keys,
                )
            }
        }

        private fun pendingDownloadIds(): Set<String> =
            sharedPreferences.getStringSet(pendingDownloadRecoveryKey, emptySet()).orEmpty().toSet()

        private fun rememberPendingDownload(bookId: String) {
            val updated = pendingDownloadIds() + bookId
            sharedPreferences.edit().putStringSet(pendingDownloadRecoveryKey, updated).apply()
        }

        private fun removePendingDownload(bookId: String) {
            val updated = pendingDownloadIds() - bookId
            sharedPreferences.edit().putStringSet(pendingDownloadRecoveryKey, updated).apply()
        }

        private suspend fun cleanupIncompleteFiles(
            bookId: String,
            downloads: List<Download>,
        ) {
            val tracks = trackRepository.getPersistedTracksForAudiobookAsync(bookId)
            downloads
                .mapNotNull { download ->
                    tracks.firstOrNull { matchesTrack(download, it) }?.let { track -> track to download }
                }
                .forEach { (track, download) ->
                    val file = downloadFile(download)
                    if (!downloadedMediaLocator.deleteIncomplete(track, file)) {
                        throw IllegalStateException("Unable to remove incomplete file for track ${safeTrackId(track.id)}")
                    }
                    trackRepository.updateCachedStatus(track.id, false)
                    chapterDao.updateCachedStatusForTrack(bookId, track.id, false)
                }
            bookRepository.updateCachedStatus(bookId, false)
        }

        /**
         * Cancels a specific download by book ID.
         */
        fun cancelDownload(bookId: String) {
            scopeManager.cancel("download-book-$bookId")
        }

        /**
         * Returns true if a download is in progress for the given book.
         */
        fun isDownloading(bookId: String): Boolean {
            return scopeManager.isActive("download-book-$bookId")
        }

        private fun matchDownload(
            track: MediaItemTrack,
            downloads: List<Download>,
        ): Download? {
            val matched = downloads.firstOrNull { download -> matchesTrack(download, track) }
            if (matched == null && downloads.isNotEmpty()) {
                val boundedReasons = downloads.take(8).joinToString(separator = ",") { download ->
                    "${download.id}:${FetchDownloadTrackMatcher.matchReason(
                        download = download,
                        track = track,
                        canonical = downloadedMediaLocator.destinationFor(track),
                    ).name}"
                }
                Timber.w(
                    "[Download] FETCH_TRACK_MATCH_MISS track=${safeTrackId(track.id)} " +
                        "rows=${downloads.size} reasons=$boundedReasons",
                )
            }
            return matched
        }

        private fun matchesTrack(
            download: Download,
            track: MediaItemTrack,
        ): Boolean = FetchDownloadTrackMatcher.matches(
            download = download,
            track = track,
            canonical = downloadedMediaLocator.destinationFor(track),
        )

        private suspend fun fetchDownloadsInGroup(bookId: String): List<Download> {
            val groupId = bookId.removePrefix("plex:").toIntOrNull() ?: return emptyList()
            return suspendCancellableCoroutine { continuation ->
                fetch.getDownloadsInGroup(groupId) { downloads ->
                    if (continuation.isActive) continuation.resume(downloads)
                }
            }
        }

        /** Retire only the database row; destination ownership remains with Chronicle. */
        private suspend fun retireFetchRow(
            requestId: Int,
            bookId: String,
            trackId: String?,
            reason: String,
        ): Boolean =
            suspendCancellableCoroutine { continuation ->
                Timber.i(DownloadDiagnostics.queueRemoval(bookId, trackId, requestId, reason))
                fetch.remove(
                    requestId,
                    { if (continuation.isActive) continuation.resume(true) },
                    { if (continuation.isActive) continuation.resume(false) },
                )
            }

        private fun downloadFile(download: Download): File? {
            return FetchDownloadTrackMatcher.destinationFile(download)
        }

        companion object {
            private const val MAX_BACKGROUND_RECONCILIATION_TRACKS = 256
            private const val RETRY_DISPATCH_PROBE_DELAY_MS = 1_000L
            private const val METADATA_VERIFICATION_RETRY_DELAY_MS = 500L
            private const val MAX_METADATA_VERIFICATION_ATTEMPTS = 3
            private const val NETWORK_RECOVERY_RETRY_DELAY_MS = 1_500L
            private const val NETWORK_RECOVERY_WINDOW_MS = 30_000L

            internal fun preparationFailureState(
                bookId: String,
                waitingForNetwork: Boolean,
            ): DownloadState =
                if (waitingForNetwork) {
                    DownloadState(
                        bookId = bookId,
                        status = DownloadStatus.WAITING_NETWORK,
                        failureReason = "CONNECTION_UNAVAILABLE",
                    )
                } else {
                    DownloadState(
                        bookId = bookId,
                        status = DownloadStatus.FAILED,
                        failureReason = "NO_REQUESTS_CREATED",
                    )
                }

            internal fun shouldIgnoreDownloadRequest(
                currentState: DownloadState?,
                contextWaitingForNetwork: Boolean,
                allowWaitingNetworkRetry: Boolean = false,
            ): Boolean {
                val status = currentState?.status
                return status in setOf(
                    DownloadStatus.QUEUED,
                    DownloadStatus.CONNECTING,
                    DownloadStatus.DOWNLOADING,
                    DownloadStatus.PAUSED,
                    DownloadStatus.WAITING_NETWORK,
                    DownloadStatus.REPAIRING,
                ) && !(allowWaitingNetworkRetry && status in setOf(
                    DownloadStatus.QUEUED,
                    DownloadStatus.WAITING_NETWORK,
                    DownloadStatus.REPAIRING,
                )) && !(status == DownloadStatus.WAITING_NETWORK && contextWaitingForNetwork)
            }

            internal fun boundedReconciliationTrackIds(
                cachedTrackIds: List<String>,
                referencedTrackIds: Set<String>,
            ): List<String> =
                (cachedTrackIds + referencedTrackIds).distinct().take(MAX_BACKGROUND_RECONCILIATION_TRACKS)
        }

        private fun safeTrackId(trackId: String): String = trackId.substringAfterLast(':')

        /**
         * Migrates cached files from being named after the [MediaItemTrack.id] to being named after
         * the persistent part in [MediaItemTrack.media]
         */
        private fun migrateCachedFiles() {
        }
    }
