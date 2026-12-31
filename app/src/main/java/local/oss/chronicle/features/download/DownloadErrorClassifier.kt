package local.oss.chronicle.features.download

import com.tonyodev.fetch2.Error

/**
 * Maps Fetch failures to the application-facing retry boundary.
 *
 * Fetch reports network loss as a failed request after its retry budget is exhausted. Those
 * failures are still recoverable by a later user retry, so they must not be presented as a
 * permanent download failure. Storage, HTTP, request-shape, and database failures remain
 * terminal until the user or a later repair changes the underlying condition.
 */
object DownloadErrorClassifier {
    private val recoverableNetworkErrors =
        setOf(
            Error.CONNECTION_TIMED_OUT,
            Error.UNKNOWN_HOST,
            Error.NO_NETWORK_CONNECTION,
            Error.EMPTY_RESPONSE_FROM_SERVER,
            Error.UNKNOWN_IO_ERROR,
        )

    fun isRecoverable(error: Error): Boolean = error in recoverableNetworkErrors
}
