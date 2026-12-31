package local.oss.chronicle.data.sources.plex

import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.Protocol
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import timber.log.Timber

/**
 * Low-level OkHttp timings for Plex identity probes. It observes the existing HTTP call; it does
 * not create an additional socket or request. Hostnames, addresses, headers, and URLs are never
 * written to the log.
 */
internal class PlexConnectionEventListener(
    private val endpoint: String,
) : EventListener() {
    private val startedAt = System.nanoTime()

    override fun dnsStart(call: Call, domainName: String) {
        Timber.d("[PlexConnect] DNS_START endpoint=$endpoint")
    }

    override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
        Timber.d(
            "[PlexConnect] DNS_SUCCESS endpoint=$endpoint durationMs=${elapsedMs()} " +
                "addressCount=${inetAddressList.size}",
        )
    }

    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        Timber.d("[PlexConnect] TCP_START endpoint=$endpoint")
    }

    override fun connectEnd(
        call: Call,
        inetSocketAddress: InetSocketAddress,
        proxy: Proxy,
        protocol: Protocol?,
    ) {
        Timber.d("[PlexConnect] TCP_SUCCESS endpoint=$endpoint durationMs=${elapsedMs()}")
    }

    override fun connectFailed(
        call: Call,
        inetSocketAddress: InetSocketAddress,
        proxy: Proxy,
        protocol: Protocol?,
        ioe: IOException,
    ) {
        Timber.w("[PlexConnect] TCP_FAILED endpoint=$endpoint error=${PlexConnectionDiagnostics.failureReason(ioe)}")
    }

    override fun secureConnectStart(call: Call) {
        Timber.d("[PlexConnect] TLS_START endpoint=$endpoint")
    }

    override fun secureConnectEnd(call: Call, handshake: Handshake?) {
        Timber.d("[PlexConnect] TLS_SUCCESS endpoint=$endpoint durationMs=${elapsedMs()}")
    }

    override fun responseHeadersStart(call: Call) {
        Timber.d("[PlexConnect] HTTP_START endpoint=$endpoint")
    }

    override fun responseHeadersEnd(call: Call, response: okhttp3.Response) {
        Timber.d("[PlexConnect] HTTP_RESPONSE code=${response.code} durationMs=${elapsedMs()}")
    }

    override fun callFailed(call: Call, ioe: IOException) {
        Timber.w("[PlexConnect] HTTP_FAILED endpoint=$endpoint error=${PlexConnectionDiagnostics.failureReason(ioe)} durationMs=${elapsedMs()}")
    }

    private fun elapsedMs(): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

    companion object {
        val FACTORY =
            EventListener.Factory { call ->
                val endpoint =
                    if (call.request().url.encodedPath.contains("identity")) "IDENTITY" else "OTHER"
                if (endpoint == "IDENTITY") PlexConnectionEventListener(endpoint) else EventListener.NONE
            }
    }
}
