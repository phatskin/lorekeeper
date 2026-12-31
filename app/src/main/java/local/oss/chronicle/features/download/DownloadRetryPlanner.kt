package local.oss.chronicle.features.download

import com.tonyodev.fetch2.Download
import com.tonyodev.fetch2.Error
import com.tonyodev.fetch2.Status

enum class FetchRetryOperation {
    RESUME_GROUP,
    RETRY_GROUP,
    RECONCILE_COMPLETION,
    RECONSTRUCT_GROUP,
    NO_OP,
}

enum class FetchRetryDispatchAction {
    ACTIVE,
    WAITING_FOR_CAPACITY,
    RECONSTRUCT,
    FETCH_CLOSED,
    NO_GROUP,
}

/**
 * Interprets the state observed after Fetch accepted a retry/resume command.
 *
 * Fetch reports acceptance as QUEUED, not as a started transfer. A queued row is
 * only reconstructed when it is not active, the Fetch manager is open, and the
 * concurrent limit is not legitimately occupied by other downloads.
 */
object DownloadRetryDispatchPlanner {
    fun plan(
        groupDownloads: List<Download>,
        allDownloads: List<Download>,
        concurrentLimit: Int,
        fetchClosed: Boolean,
    ): FetchRetryDispatchAction {
        if (fetchClosed) return FetchRetryDispatchAction.FETCH_CLOSED
        if (groupDownloads.isEmpty()) return FetchRetryDispatchAction.NO_GROUP
        if (groupDownloads.any { it.status == Status.DOWNLOADING }) {
            return FetchRetryDispatchAction.ACTIVE
        }

        val activeCount = allDownloads.count { it.status == Status.DOWNLOADING }
        if (concurrentLimit > 0 && activeCount >= concurrentLimit) {
            return FetchRetryDispatchAction.WAITING_FOR_CAPACITY
        }
        return if (groupDownloads.any { it.status == Status.QUEUED }) {
            FetchRetryDispatchAction.RECONSTRUCT
        } else {
            FetchRetryDispatchAction.NO_GROUP
        }
    }
}

/** Chooses a Fetch operation without touching connection or transfer ownership. */
object DownloadRetryPlanner {
    fun plan(downloads: List<Download>): FetchRetryOperation {
        if (downloads.isEmpty()) return FetchRetryOperation.RECONSTRUCT_GROUP
        if (downloads.any { it.status == Status.DOWNLOADING }) return FetchRetryOperation.NO_OP

        val recoverableFailures = downloads.filter {
            (it.status == Status.FAILED || it.error != Error.NONE) &&
                DownloadErrorClassifier.isRecoverable(it.error)
        }
        if (recoverableFailures.isNotEmpty()) return FetchRetryOperation.RETRY_GROUP

        if (downloads.any { it.status == Status.PAUSED || it.status == Status.QUEUED }) {
            return FetchRetryOperation.RESUME_GROUP
        }
        if (downloads.all { it.status == Status.COMPLETED }) {
            return FetchRetryOperation.RECONCILE_COMPLETION
        }
        if (downloads.any { it.status == Status.FAILED || it.error != Error.NONE }) {
            return FetchRetryOperation.NO_OP
        }
        return FetchRetryOperation.RECONSTRUCT_GROUP
    }
}

/** Per-book gate used so repeated UI taps cannot start competing retry decisions. */
class DownloadRetryGate {
    private val inFlight = mutableSetOf<String>()

    @Synchronized
    fun begin(bookId: String): Boolean = inFlight.add(bookId)

    @Synchronized
    fun finish(bookId: String) {
        inFlight.remove(bookId)
    }

    @Synchronized
    operator fun contains(bookId: String): Boolean = bookId in inFlight
}
