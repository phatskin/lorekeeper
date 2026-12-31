package local.oss.chronicle.util

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import local.oss.chronicle.architecture.ConnectivityStateOwner
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Network state representation.
 */
sealed class NetworkState {
    /** Network is available and connected */
    data class Connected(
        val isWifi: Boolean = false,
        val isCellular: Boolean = false,
        val isMetered: Boolean = true,
        /** True when a VPN transport is active (user is tunnelled — LAN addresses may be reachable). */
        val isVpn: Boolean = false,
    ) : NetworkState()

    /** Network is not available */
    data object Disconnected : NetworkState()

    /** Network state is unknown (e.g., during initialization) */
    data object Unknown : NetworkState()
}

/** Snapshot of one callback-visible network, without exposing Android objects to the calculator. */
internal data class ObservedNetwork(
    val key: String,
    val hasInternetCapability: Boolean,
    val isValidated: Boolean,
    val isWifi: Boolean,
    val isCellular: Boolean,
    val isVpn: Boolean,
    val isMetered: Boolean,
)

internal data class NetworkAssessment(
    val state: NetworkState,
    val activeNetworkPresent: Boolean,
    val activeCapabilitiesPresent: Boolean,
    val activeHasInternet: Boolean,
    val activeIsValidated: Boolean,
    val transport: String,
    val usableNetworkCount: Int,
)

/** Pure network authority calculation used by [NetworkMonitor] and deterministic unit tests. */
internal object NetworkAvailabilityCalculator {
    fun assess(
        activeNetworkKey: String?,
        networks: List<ObservedNetwork>,
        callbackNetwork: ObservedNetwork? = null,
        excludedNetworkKey: String? = null,
    ): NetworkAssessment {
        val merged =
            (networks.filterNot { it.key == excludedNetworkKey } +
                listOfNotNull(callbackNetwork?.takeIf { it.key != excludedNetworkKey }))
                .associateBy { it.key }
                .values
                .toList()
        val usable = merged.filter { it.hasInternetCapability || it.isValidated }
        val active = merged.firstOrNull { it.key == activeNetworkKey }
        // Prefer a validated route. INTERNET only means that a network claims to provide
        // internet access; VALIDATED is the Android signal that the route actually passed
        // connectivity validation. The active route remains authoritative when it is validated,
        // while a stale/unvalidated active snapshot must not displace a validated Wi-Fi/VPN route.
        val selected =
            active?.takeIf { it in usable && it.isValidated }
                ?: usable.firstOrNull { it.isValidated }
                ?: active?.takeIf { it in usable }
                ?: usable.firstOrNull()
        val transport = selected?.let(::transportClass) ?: "NONE"
        val state =
            if (usable.isNotEmpty()) {
                NetworkState.Connected(
                    isWifi = usable.any { it.isWifi },
                    isCellular = usable.any { it.isCellular },
                    isMetered = selected?.isMetered ?: true,
                    isVpn = usable.any { it.isVpn },
                )
            } else {
                NetworkState.Disconnected
            }
        return NetworkAssessment(
            state = state,
            activeNetworkPresent = activeNetworkKey != null,
            activeCapabilitiesPresent = active != null,
            activeHasInternet = active?.hasInternetCapability == true,
            activeIsValidated = active?.isValidated == true,
            transport = transport,
            usableNetworkCount = usable.size,
        )
    }

    private fun transportClass(network: ObservedNetwork): String =
        buildList {
            if (network.isWifi) add("WIFI")
            if (network.isCellular) add("CELLULAR")
            if (network.isVpn) add("VPN")
            if (isEmpty()) add("OTHER")
        }.joinToString("+")
}

/**
 * Monitors network connectivity state and exposes it as a StateFlow.
 *
 * Usage:
 * ```
 * networkMonitor.networkState.collect { state ->
 *     when (state) {
 *         is NetworkState.Connected -> handleConnected()
 *         is NetworkState.Disconnected -> handleDisconnected()
 *         is NetworkState.Unknown -> handleUnknown()
 *     }
 * }
 * ```
 */
@Singleton
class NetworkMonitor
    @Inject
    constructor(
        private val context: Context,
    ) : ConnectivityStateOwner {
        private val connectivityManager =
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

        private val _networkState = MutableStateFlow<NetworkState>(NetworkState.Unknown)

        /** Current network state as a StateFlow for observing changes */
        override val networkState: StateFlow<NetworkState> = _networkState.asStateFlow()

        /** Current network state (non-reactive, for one-time checks) */
        override val currentState: NetworkState get() = _networkState.value

        /** Whether the network is currently connected */
        override val isConnected: Boolean
            get() = _networkState.value is NetworkState.Connected

        /** Monotonic generation of canonical Android-network transitions. */
        val networkGeneration: Long
            get() = generation.get()

        private val generation = AtomicLong(0L)

        private val networkCallback =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    updateNetworkState("onAvailable", callbackNetwork = network)
                }

                override fun onLost(network: Network) {
                    updateNetworkState("onLost", excludedNetwork = network)
                }

                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities,
                ) {
                    updateNetworkState(
                        "onCapabilitiesChanged",
                        callbackNetwork = network,
                        callbackCapabilities = networkCapabilities,
                    )
                }
            }

        init {
            // Register for updates
            // Observe the system's default route rather than every INTERNET-capable network.
            // A request callback can remain attached to a stale cellular or captive network
            // while Wi-Fi is the route applications actually use.
            connectivityManager.registerDefaultNetworkCallback(networkCallback)

            // Compute after registration as well as from callback delivery. This covers a process
            // that starts after connectivity already exists and avoids relying on callback timing.
            updateNetworkState("initial")
        }

        /** Re-samples ConnectivityManager for foreground/resume seams and deterministic tests. */
        fun refresh() {
            updateNetworkState("manual_refresh")
        }

        private fun updateNetworkState(
            callback: String,
            callbackNetwork: Network? = null,
            callbackCapabilities: NetworkCapabilities? = null,
            excludedNetwork: Network? = null,
        ) {
            val activeNetwork = connectivityManager.activeNetwork
            val networks =
                connectivityManager.allNetworks.mapNotNull { network ->
                    connectivityManager.getNetworkCapabilities(network)?.toObservedNetwork(network)
                }
            val callbackObserved =
                callbackNetwork?.let { network ->
                    callbackCapabilities?.toObservedNetwork(network)
                }
            val assessment =
                NetworkAvailabilityCalculator.assess(
                    activeNetworkKey = activeNetwork?.toString(),
                    networks = networks,
                    callbackNetwork = callbackObserved,
                    excludedNetworkKey = excludedNetwork?.toString(),
                )
            val nextState = assessment.state
            Timber.i(
                "[NetworkState] CALLBACK type=$callback before=${stateName(_networkState.value)} " +
                    "active=${assessment.activeNetworkPresent} capabilities=${assessment.activeCapabilitiesPresent} " +
                    "internet=${assessment.activeHasInternet} validated=${assessment.activeIsValidated} " +
                    "transport=${assessment.transport} usableNetworks=${assessment.usableNetworkCount}",
            )
            Timber.i(
                "[NetworkState] RECOMPUTE active=${assessment.activeNetworkPresent} " +
                    "internet=${assessment.activeHasInternet} validated=${assessment.activeIsValidated} " +
                    "transport=${assessment.transport} result=${stateName(nextState)}",
            )
            val previous = _networkState.value
            if (previous == nextState) {
                Timber.i("[NetworkState] DUPLICATE_SUPPRESSED callback=$callback state=${stateName(nextState)}")
                return
            }
            val nextGeneration = generation.incrementAndGet()
            _networkState.value = nextState
            Timber.i(
                "[NetworkState] TRANSITION from=${stateName(previous)} to=${stateName(nextState)} " +
                    "generation=$nextGeneration",
            )
        }

        private fun NetworkCapabilities.toObservedNetwork(network: Network): ObservedNetwork =
            ObservedNetwork(
                key = network.toString(),
                hasInternetCapability = hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                isValidated = hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                isWifi = hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                isCellular = hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
                isVpn = hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                isMetered = !hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
            )

        private fun stateName(state: NetworkState): String =
            when (state) {
                is NetworkState.Connected -> "Connected"
                NetworkState.Disconnected -> "Disconnected"
                NetworkState.Unknown -> "Unknown"
            }

        /**
         * Returns a Flow that emits when network becomes available.
         * Useful for triggering retry operations when network is restored.
         */
        fun awaitNetworkAvailable(): Flow<NetworkState.Connected> = networkState.filterIsInstance()

        /**
         * Clean up resources. Call when the monitor is no longer needed.
         */
        fun cleanup() {
            try {
                connectivityManager.unregisterNetworkCallback(networkCallback)
            } catch (e: IllegalArgumentException) {
                // Callback was not registered, ignore
            }
        }
    }
