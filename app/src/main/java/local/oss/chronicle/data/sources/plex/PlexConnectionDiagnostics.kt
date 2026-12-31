package local.oss.chronicle.data.sources.plex

import local.oss.chronicle.data.sources.plex.model.Connection
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLException

/** Sanitized diagnostics shared by the Plex candidate and HTTP connection paths. */
internal object PlexConnectionDiagnostics {
    private val nextAttemptId = AtomicLong(0L)

    fun nextAttemptId(): Long = nextAttemptId.incrementAndGet()

    fun candidateType(connection: Connection): String =
        when {
            connection.relay -> "RELAY"
            connection.local -> "LAN"
            else -> "WAN"
        }

    fun protocol(connection: Connection): String =
        connection.protocol.ifBlank { connection.uri.substringBefore(":", "OTHER").lowercase() }
            .ifBlank { "other" }

    fun addressType(connection: Connection): String =
        when {
            connection.relay -> "RELAY"
            connection.local -> "LAN"
            else -> "WAN"
        }

    fun ipFamily(connection: Connection): String =
        when {
            connection.iPv6 || connection.address.contains(":") -> "IPv6"
            connection.address.matches(Regex("\\d{1,3}(?:\\.\\d{1,3}){3}")) -> "IPv4"
            else -> "HOSTNAME"
        }

    fun failurePhase(error: Throwable): String =
        when {
            error is kotlinx.coroutines.CancellationException -> "CANCELLED"
            error.findCause<UnknownHostException>() != null -> "DNS_FAILURE"
            error.findCause<SocketTimeoutException>() != null -> "CONNECT_TIMEOUT"
            error.findCause<SSLException>() != null -> "TLS_FAILURE"
            error.findCause<ConnectException>() != null -> "TCP_FAILURE"
            else -> "HTTP_FAILED"
        }

    fun failureReason(error: Throwable): String =
        failurePhase(error)

    private inline fun <reified T : Throwable> Throwable.findCause(): T? {
        var current: Throwable? = this
        while (current != null) {
            if (current is T) return current
            current = current.cause
        }
        return null
    }
}
