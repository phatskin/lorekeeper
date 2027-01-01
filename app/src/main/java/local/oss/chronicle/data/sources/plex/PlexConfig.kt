package local.oss.chronicle.data.sources.plex

import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.facebook.drawee.backends.pipeline.Fresco
import com.facebook.imagepipeline.request.ImageRequest
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import local.oss.chronicle.R
import local.oss.chronicle.application.Injector
import local.oss.chronicle.architecture.MigrationBaselineCounters
import local.oss.chronicle.architecture.PlexConnectionManager
import local.oss.chronicle.architecture.PlexConnectionRequestReason
import local.oss.chronicle.architecture.PlexConnectionSnapshot
import local.oss.chronicle.architecture.PlexRequestContextProvider
import local.oss.chronicle.architecture.PlexRequestContextResult
import local.oss.chronicle.data.local.LibraryRepository
import local.oss.chronicle.data.sources.plex.PlexConfig.ConnectionResult.Failure
import local.oss.chronicle.data.sources.plex.PlexConfig.ConnectionResult.Success
import local.oss.chronicle.data.sources.plex.PlexConfig.ConnectionState.*
import local.oss.chronicle.data.sources.plex.model.Connection
import local.oss.chronicle.features.feedback.FeedbackDiagnosticsRegistry
import local.oss.chronicle.util.NetworkMonitor
import local.oss.chronicle.util.NetworkState
import local.oss.chronicle.util.RetryConfig
import local.oss.chronicle.util.RetryResult
import local.oss.chronicle.util.SecurityUtils
import local.oss.chronicle.util.getImage
import local.oss.chronicle.util.withRetry
import okhttp3.OkHttpClient
import timber.log.Timber
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.LinkedHashMap
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlin.random.Random

/**
 * Responsible for the configuration of the Plex.
 *
 * Eventually will provide the sole interface for interacting with the Plex remote source.
 *
 * TODO: merge the behavior here into [PlexMediaSource]
 */
@Singleton
class PlexConfig
    @Inject
    constructor(
        private val plexPrefsRepo: PlexPrefsRepo,
        private val scopedPlexServiceFactoryProvider: Provider<ScopedPlexServiceFactory>,
        private val networkMonitor: NetworkMonitor,
        private val connectionManager: PlexConnectionManager? = null,
        private val requestContextProvider: Provider<PlexRequestContextProvider>,
        private val libraryRepository: LibraryRepository,
    ) {
        companion object {
            /**
             * General per-connection timeout used as the public constant.
             * Applies to single-connection probes and as the baseline for WAN/relay tiers.
             * Must be less than OkHttp socket timeout (15s) so coroutine cancellation fires first.
             */
            const val CONNECTION_TIMEOUT_MS = 10_000L // 10 seconds

            /**
             * Per-tier timeout for LAN connection probing.
             * Shorter than WAN because LAN addresses fail fast when not on the same network.
             */
            private const val CONNECTION_TIMEOUT_LAN_MS = 3_000L // 3 seconds for LAN tier

            /**
             * Per-tier timeout for WAN/relay connection probing.
             * Slightly longer than LAN — direct WAN can have higher RTT on mobile.
             */
            const val CONNECTION_TIMEOUT_WAN_MS = 4_000L // 4 seconds for WAN/relay tiers

            /**
             * Overall timeout for the full tiered probe (LAN + WAN + relay).
             */
            const val MAX_CONNECTION_TIME_MS = 30_000L // 30 seconds total

            const val PLACEHOLDER_URL = "http://placeholder.com"
            private const val ARTWORK_SKIP_DIAGNOSTIC_INTERVAL_MS = 10_000L
        }

        /**
         * Session-scoped cache of thumbnail URLs that returned 404 Not Found.
         * Prevents repeated failed HTTP requests during the same playback session.
         * Cleared when a new book starts playing.
         */
        private val failedThumbnailUrls: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /**
         * Simple OkHttpClient for checking thumbnail URLs (HEAD requests only).
         * Created separately to avoid circular dependency with the main Media OkHttpClient
         * which uses PlexConfig's interceptor.
         */
        private val thumbnailCheckClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                .build()
        }

        /**
         * Retry configuration for server connections.
         * Initial timeout reduced to 10s per attempt, with 3 attempts total = ~30s max.
         */
        private val connectionRetryConfig =
            RetryConfig(
                maxAttempts = 3,
                initialDelayMs = 1000L,
                maxDelayMs = 5000L,
                multiplier = 2.0,
            )

        private val connectionSet = mutableSetOf<Connection>()

        var url: String = PLACEHOLDER_URL

        private val _isConnected = MutableLiveData(false)
        val isConnected: LiveData<Boolean>
            get() = _isConnected

        /** True when the device currently has a network with Internet capability. */
        val isNetworkAvailable: Boolean
            get() = networkMonitor.isConnected

        private val _connectionState =
            object : MutableLiveData<ConnectionState>(NOT_CONNECTED) {
                override fun postValue(value: ConnectionState?) {
                    _isConnected.postValue(value == CONNECTED)
                    super.postValue(value)
                    updateConnectionStatus(value)
                }

                override fun setValue(value: ConnectionState?) {
                    _isConnected.postValue(value == CONNECTED)
                    super.setValue(value)
                    updateConnectionStatus(value)
                }
            }
        val connectionState: LiveData<ConnectionState>
            get() = _connectionState

        enum class ConnectionStatus {
            OFFLINE,
            NETWORK_AVAILABLE,
            CONNECTING,
            CONNECTED,
            CONNECTION_FAILED,
        }

        private val _connectionStatus =
            MutableLiveData(
                if (networkMonitor.isConnected) ConnectionStatus.NETWORK_AVAILABLE else ConnectionStatus.OFFLINE,
            )
        val connectionStatus: LiveData<ConnectionStatus>
            get() = _connectionStatus

        private val _connectionFailureReason = MutableLiveData<String?>(null)
        val connectionFailureReason: LiveData<String?>
            get() = _connectionFailureReason

        private val artworkRouteCache =
            object : LinkedHashMap<String, Uri>(64, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Uri>?): Boolean = size > 64
            }
        private val artworkRouteInFlight = ConcurrentHashMap<String, Deferred<Uri?>>()
        private val artworkRouteScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        @Volatile private var lastArtworkRouteSkipDiagnosticAt: Long = 0L

        enum class ConnectionState {
            CONNECTING,
            NOT_CONNECTED,
            CONNECTED,
            CONNECTION_FAILED,
        }

        /** Refreshes the combined network/Plex status after a network callback. */
        fun refreshConnectionStatus() {
            updateConnectionStatus()
        }

        private fun updateConnectionStatus(connectionState: ConnectionState? = _connectionState.value) {
            val next =
                when {
                    !networkMonitor.isConnected -> ConnectionStatus.OFFLINE
                    connectionState == CONNECTING -> ConnectionStatus.CONNECTING
                    connectionState == CONNECTED -> ConnectionStatus.CONNECTED
                    connectionState == CONNECTION_FAILED -> ConnectionStatus.CONNECTION_FAILED
                    else -> ConnectionStatus.NETWORK_AVAILABLE
                }
            if (_connectionStatus.value != next) {
                Timber.i("[PlexConnection] STATE old=${_connectionStatus.value} new=$next")
                _connectionStatus.postValue(next)
            }
        }

        val sessionIdentifier = Random.nextInt(until = 10000).toString()

        /** Prepends the current server url to [relativePath], accounting for trailing/leading `/`s */
        fun toServerString(relativePath: String): String {
            val baseEndsWith = url.endsWith('/')
            val pathStartsWith = relativePath.startsWith('/')
            return if (baseEndsWith && pathStartsWith) {
                "$url/${relativePath.substring(1)}"
            } else if (!baseEndsWith && !pathStartsWith) {
                "$url/$relativePath"
            } else {
                "$url$relativePath"
            }
        }

        val plexMediaInterceptor = PlexInterceptor(plexPrefsRepo, this, isLoginService = false)
        val plexLoginInterceptor = PlexInterceptor(plexPrefsRepo, this, isLoginService = true)

        /** Attempt to load in a cached bitmap for the given thumbnail */
        suspend fun getBitmapFromServer(
            thumb: String?,
            libraryId: String = "",
            requireCached: Boolean = false,
        ): Bitmap? {
            if (thumb.isNullOrEmpty() || libraryId.isBlank()) {
                return null
            }

            if (!networkMonitor.isConnected) {
                Timber.d("[Artwork] Skipping artwork resolution while offline requireCached=$requireCached")
                return null
            }

            // Retrieve cached album art from Glide if available
            val uri = makeThumbUriForLibrary(thumb, libraryId) ?: return null

            val uriString = uri.toString()

            // Check if this URL previously returned 404 in this session
            if (failedThumbnailUrls.contains(uriString)) {
                Timber.d("Skipping thumbnail request for ${SecurityUtils.redactSensitiveUrl(uriString)} (cached 404)")
                return null
            }

            Timber.i("Notification thumb uri prepared host=${uri.host} path=${uri.path}")
            val imagePipeline = Fresco.getImagePipeline()
            return withContext(Dispatchers.IO) {
                val request = ImageRequest.fromUri(uri)
                try {
                    val bm = imagePipeline.fetchDecodedImage(request, null).getImage()
                    Timber.i("Successfully retrieved album art for ${SecurityUtils.redactSensitiveUrl(thumb.orEmpty())}")
                    bm
                } catch (t: Throwable) {
                    Timber.e("Failed to retrieve album art for ${SecurityUtils.redactSensitiveUrl(thumb.orEmpty())}: ${t::class.simpleName}")

                    // Check if this was a 404 error by making a lightweight HEAD request
                    val is404 = checkIf404(uriString)
                    if (is404) {
                        failedThumbnailUrls.add(uriString)
                        Timber.i("Cached thumbnail 404 for session: ${SecurityUtils.redactSensitiveUrl(uriString)}")
                    }

                    null
                }
            }
        }

        /**
         * Checks if a URL returns 404 Not Found using a lightweight HEAD request.
         * This prevents repeatedly requesting thumbnails that don't exist.
         *
         * @param url The full URL to check
         * @return true if the URL returns 404, false otherwise
         */
        private suspend fun checkIf404(url: String): Boolean {
            return withContext(Dispatchers.IO) {
                try {
                    val request =
                        okhttp3.Request.Builder()
                            .url(url)
                            .head() // HEAD request is lightweight (no body)
                            .build()

                    val response = thumbnailCheckClient.newCall(request).execute()
                    response.use {
                        val is404 = it.code == 404
                        if (is404) {
                            Timber.d("Confirmed 404 for thumbnail host=${Uri.parse(url).host} path=${Uri.parse(url).path}")
                        }
                        is404
                    }
                } catch (e: Exception) {
                    Timber.w("Failed to check thumbnail status for ${SecurityUtils.redactSensitiveUrl(url)}: ${e.message}")
                    false // Don't cache on network errors, only genuine 404s
                }
            }
        }

        /**
         * Clears the failed thumbnail URL cache.
         * Should be called when a new playback session starts (new book playing).
         */
        fun clearThumbnailFailureCache() {
            val size = failedThumbnailUrls.size
            if (size > 0) {
                failedThumbnailUrls.clear()
                Timber.d("Cleared thumbnail failure cache ($size URLs)")
            }
        }

        /** Pure compatibility projection; network callers must use makeThumbUriForLibrary. */
        fun makeThumbUri(part: String): Uri {
            return Uri.parse(part)
        }

        /**
         * Creates a thumbnail URI for a given image path, library-aware.
         * Resolves an explicit ARTWORK request context for the library, preventing 404 errors
         * for books in non-active libraries.
         *
         * @param part The relative thumbnail path (e.g., "/library/metadata/106/thumb/...")
         * @param libraryId The library ID used to resolve the request context
         * @return A complete URI with server URL, transcode parameters, and auth token
         */
        suspend fun makeThumbUriForLibrary(
            part: String,
            libraryId: String,
        ): Uri? {
            if (!networkMonitor.isConnected) {
                Timber.d("[Artwork] ROUTE_SKIPPED_OFFLINE")
                return null
            }
            if (part.isBlank() || libraryId.isBlank() || libraryId == "no-library") {
                Timber.d("[Artwork] ROUTE_SKIPPED_NO_LIBRARY")
                return null
            }
            val cacheKey = "$libraryId|$part"
            synchronized(artworkRouteCache) {
                artworkRouteCache[cacheKey]?.let {
                    Timber.v("[Artwork] ROUTE_CACHE_HIT library=${libraryId.substringAfterLast(':')}")
                    return it
                }
            }
            if (connectionManager != null && !connectionManager.hasCachedRoute(libraryId)) {
                val now = System.currentTimeMillis()
                if (now - lastArtworkRouteSkipDiagnosticAt >= ARTWORK_SKIP_DIAGNOSTIC_INTERVAL_MS) {
                    lastArtworkRouteSkipDiagnosticAt = now
                    FeedbackDiagnosticsRegistry.record(
                        "PLEX_CONNECTION",
                        "ARTWORK_ROUTE_SUPPRESSED",
                        mapOf("reason" to "NO_CACHED_ROUTE"),
                    )
                }
                Timber.d("[Artwork] ROUTE_SUPPRESSED reason=NO_CACHED_ROUTE")
                return null
            }
            artworkRouteInFlight[cacheKey]?.let {
                Timber.v("[Artwork] ROUTE_SHARED library=${libraryId.substringAfterLast(':')}")
                return it.await()
            }

            val deferred =
                artworkRouteScope.async {
                    resolveArtworkRoute(part, libraryId)
                }
            val shared = artworkRouteInFlight.putIfAbsent(cacheKey, deferred)
            if (shared != null) {
                deferred.cancel()
                Timber.v("[Artwork] ROUTE_SHARED library=${libraryId.substringAfterLast(':')}")
                return shared.await()
            }

            return try {
                Timber.d("[Artwork] ROUTE_RESOLVE library=${libraryId.substringAfterLast(':')}")
                MigrationBaselineCounters.increment(MigrationBaselineCounters.Key.ARTWORK_ROUTE_RESOLUTIONS)
                deferred.await()?.also { route ->
                    synchronized(artworkRouteCache) { artworkRouteCache[cacheKey] = route }
                }
            } finally {
                artworkRouteInFlight.remove(cacheKey, deferred)
            }
        }

        private suspend fun resolveArtworkRoute(
            part: String,
            libraryId: String,
        ): Uri {
            val appContext = Injector.get().applicationContext()
            val imageSize = appContext.resources.getDimension(R.dimen.audiobook_image_width).toInt()
            val plexThumbPart = "photo/:/transcode?width=$imageSize&height=$imageSize&url=$part"

            val serverId = libraryRepository.getLibraryById(libraryId)?.serverId
                ?: throw IllegalStateException("Library identity unavailable: $libraryId")
            val explicitContext = when (val result = requestContextProvider.get().getContext(serverId, libraryId, PlexConnectionRequestReason.ARTWORK)) {
                is PlexRequestContextResult.Success -> result.context
                is PlexRequestContextResult.Failure ->
                    throw IllegalStateException("Artwork request context unavailable: ${result.reason}", result.cause)
            }
            val baseUrl = explicitContext.route.uri
            val fullUrl =
                if (baseUrl.endsWith('/') && plexThumbPart.startsWith('/')) {
                    "$baseUrl${plexThumbPart.substring(1)}"
                } else if (!baseUrl.endsWith('/') && !plexThumbPart.startsWith('/')) {
                    "$baseUrl/$plexThumbPart"
                } else {
                    "$baseUrl$plexThumbPart"
                }

            val uri = Uri.parse(fullUrl)
            return uri.buildUpon()
                .appendQueryParameter(
                    "X-Plex-Token",
                    explicitContext.credential.value(),
                ).build()
        }

        fun invalidateArtworkRoutes() {
            synchronized(artworkRouteCache) { artworkRouteCache.clear() }
            artworkRouteInFlight.values.forEach { it.cancel() }
            artworkRouteInFlight.clear()
            Timber.d("[Artwork] ROUTE_CACHE_INVALIDATED")
        }

        fun setPotentialConnections(connections: List<Connection>) {
            Timber.d("[PlexConnect] CANDIDATE_SET count=${connections.size}")
            connectionSet.clear()
            connectionSet.addAll(connections)
        }

        /**
         * Returns the current set of potential server connections.
         * Used by debug tools to display connection options.
         */
        fun getAvailableConnections(): Set<Connection> {
            return connectionSet.toSet() // Return a copy to prevent modification
        }

        /**
         * Indicates to observers that connectivity has been lost, but does not update URL yet, as
         * querying a possibly dead url has a better chance of success than querying no url
         */
        fun connectionHasBeenLost() {
            if (connectionManager != null) {
                connectionManager.markNetworkUnavailable()
            } else {
                _connectionState.value = NOT_CONNECTED
            }
        }

        /** The actual running attempt, rather than a never-completed parent Job. */
        private var prevConnectToServerJob: Job? = null
        private val connectionAttemptLock = Any()

        /** Monotonically identifies the newest compatibility-layer attempt. */
        private var connectionAttemptGeneration: Long = 0L

        @Volatile
        private var connectionAttemptCompletion: CompletableDeferred<Boolean>? = null

        @Volatile
        private var latestConnectionFailureReason: String? = null

        init {
            connectionManager?.let { manager ->
                // PlexConnectionManager is authoritative. PlexConfig remains a compatibility
                // projection for older consumers and never starts an independent state stream.
                CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
                    manager.state
                        .catch { error ->
                            Timber.w(error, "Plex authoritative connection-state stream stopped")
                        }
                        .collect { state ->
                            // A compatibility projection must not let a malformed/test state
                            // escape as an uncaught background exception and poison unrelated
                            // coroutine tests or the application process.
                            runCatching { projectAuthoritativeState(state) }
                                .onFailure { error ->
                                    Timber.w(error, "Unable to project Plex connection state")
                                }
                        }
                }
            }
        }

        private fun projectAuthoritativeState(state: local.oss.chronicle.architecture.PlexConnectionState) {
            when (state) {
                local.oss.chronicle.architecture.PlexConnectionState.Offline -> {
                    _connectionFailureReason.postValue("OFFLINE")
                    _connectionState.postValue(NOT_CONNECTED)
                }
                local.oss.chronicle.architecture.PlexConnectionState.ServerUnavailable -> {
                    _connectionFailureReason.postValue("SERVER_UNAVAILABLE")
                    _connectionState.postValue(CONNECTION_FAILED)
                }
                local.oss.chronicle.architecture.PlexConnectionState.Connecting -> {
                    _connectionFailureReason.postValue(null)
                    _connectionState.postValue(CONNECTING)
                }
                is local.oss.chronicle.architecture.PlexConnectionState.Connected -> {
                    url = state.connection.serverUrl
                    _connectionFailureReason.postValue(null)
                    _connectionState.postValue(CONNECTED)
                }
                is local.oss.chronicle.architecture.PlexConnectionState.Failed -> {
                    _connectionFailureReason.postValue(state.reason.take(80))
                    _connectionState.postValue(CONNECTION_FAILED)
                }
            }
        }

        private fun isCurrentAttempt(generation: Long, completion: CompletableDeferred<Boolean>): Boolean =
            synchronized(connectionAttemptLock) {
                generation == connectionAttemptGeneration && connectionAttemptCompletion === completion
            }

        private fun clearAttemptIfCurrent(generation: Long, completion: CompletableDeferred<Boolean>) {
            synchronized(connectionAttemptLock) {
                if (generation == connectionAttemptGeneration && connectionAttemptCompletion === completion) {
                    prevConnectToServerJob = null
                }
            }
        }

        private fun recordStaleAttempt(generation: Long) {
            FeedbackDiagnosticsRegistry.record(
                "PLEX_CONNECTION",
                "STALE_RESULT_DISCARDED",
                mapOf("attempt_generation" to generation.toString()),
                correlationRef = "plex_compat_$generation",
            )
        }

        /**
         * Connects to the server without retry.
         *
         * @deprecated Use connectToServerWithRetry() for better network resilience
         */
        @Deprecated(
            message = "Use connectToServerWithRetry() for better network resilience",
            replaceWith = ReplaceWith("connectToServerWithRetry(plexMediaService)"),
        )
        @InternalCoroutinesApi
        fun connectToServer(plexMediaService: PlexMediaService) {
            if (connectionManager != null) {
                connectToServerWithRetryAndState(plexMediaService)
                return
            }
            val completion: CompletableDeferred<Boolean>
            val attemptGeneration: Long
            synchronized(connectionAttemptLock) {
                if (prevConnectToServerJob?.isCompleted == false) {
                    Timber.d("[PlexConnection] CONNECT_SHARED reason=legacy")
                    FeedbackDiagnosticsRegistry.record("PLEX_CONNECTION", "RETRY_COALESCED", mapOf("reason" to "LEGACY"))
                    return
                }
                prevConnectToServerJob?.cancel(CancellationException("Killing previous connection attempt"))
                completion = CompletableDeferred()
                connectionAttemptCompletion = completion
                attemptGeneration = ++connectionAttemptGeneration
            }
            _connectionState.postValue(CONNECTING)
            latestConnectionFailureReason = null
            _connectionFailureReason.postValue(null)
            Timber.i("[PlexConnection] CONNECT_START reason=legacy")
            FeedbackDiagnosticsRegistry.record("PLEX_CONNECTION", "ATTEMPT_STARTED", mapOf("reason" to "LEGACY"), "plex_compat_$attemptGeneration")
            val job = CoroutineScope(Dispatchers.Main).launch {
                try {
                        val connectionResult = chooseViableConnections(plexMediaService)
                        Timber.i("Returned connection result=${connectionResult::class.simpleName}")
                        if (!isCurrentAttempt(attemptGeneration, completion)) {
                            recordStaleAttempt(attemptGeneration)
                            completion.complete(false)
                            return@launch
                        }
                        if (connectionResult is Success && connectionResult.url != PLACEHOLDER_URL) {
                            url = connectionResult.url
                            _connectionState.postValue(CONNECTED)
                            _connectionFailureReason.postValue(null)
                            completion.complete(true)
                            FeedbackDiagnosticsRegistry.record("PLEX_CONNECTION", "ATTEMPT_COMPLETED", mapOf("result" to "SUCCESS"), "plex_compat_$attemptGeneration")
                            Timber.i("[PlexConnection] CONNECT_SUCCESS")
                            Timber.i("Connection success")
                        } else {
                            _connectionState.postValue(CONNECTION_FAILED)
                            val reason =
                                (connectionResult as? Failure)?.reason
                                    ?: latestConnectionFailureReason
                                    ?: "NO_VALID_CANDIDATE"
                            latestConnectionFailureReason = reason
                            _connectionFailureReason.postValue(reason)
                            completion.complete(false)
                            FeedbackDiagnosticsRegistry.record("PLEX_CONNECTION", "ATTEMPT_COMPLETED", mapOf("result" to "FAILED", "failure_class" to reason.take(40)), "plex_compat_$attemptGeneration")
                            Timber.e("[PlexConnection] CONNECT_FAILED reason=$reason")
                        }
                } catch (cancelled: CancellationException) {
                    completion.complete(false)
                    throw cancelled
                } finally {
                    clearAttemptIfCurrent(attemptGeneration, completion)
                }
                    }
            synchronized(connectionAttemptLock) {
                if (attemptGeneration == connectionAttemptGeneration) prevConnectToServerJob = job
            }
        }

        /**
         * Connects to the server with retry logic and state management.
         * Manages connection state updates for observers.
         *
         * @param plexMediaService Service for checking server connectivity
         */
        @InternalCoroutinesApi
        fun connectToServerWithRetryAndState(
            plexMediaService: PlexMediaService,
            reason: PlexConnectionRequestReason = PlexConnectionRequestReason.STARTUP,
        ) {
            if (connectionManager != null) {
                startAuthoritativeConnect(reason)
                return
            }
            val completion: CompletableDeferred<Boolean>
            val attemptGeneration: Long
            synchronized(connectionAttemptLock) {
                if (prevConnectToServerJob?.isCompleted == false) {
                    Timber.d("[PlexConnection] CONNECT_SHARED reason=retry")
                    FeedbackDiagnosticsRegistry.record("PLEX_CONNECTION", "RETRY_COALESCED", mapOf("reason" to reason.name))
                    return
                }
                prevConnectToServerJob?.cancel(CancellationException("Killing previous connection attempt"))
                completion = CompletableDeferred()
                connectionAttemptCompletion = completion
                attemptGeneration = ++connectionAttemptGeneration
            }
            // postValue is safe to call from any thread; on the main thread it behaves
            // identically to setValue because LiveData coalesces updates on the main looper.
            // Using postValue avoids the Looper.myLooper() call which is not available in
            // unit tests running without an Android environment.
            _connectionState.postValue(CONNECTING)
            latestConnectionFailureReason = null
            _connectionFailureReason.postValue(null)
            MigrationBaselineCounters.increment(MigrationBaselineCounters.Key.PLEX_CONNECTION_ATTEMPTS)
            Timber.i("[PlexConnection] CONNECT_START reason=$reason")
            FeedbackDiagnosticsRegistry.record("PLEX_CONNECTION", "ATTEMPT_STARTED", mapOf("reason" to reason.name), "plex_compat_$attemptGeneration")
            val job = CoroutineScope(Dispatchers.Main).launch {
                try {
                        val success = connectToServerWithRetry(plexMediaService)
                        if (!isCurrentAttempt(attemptGeneration, completion)) {
                            recordStaleAttempt(attemptGeneration)
                            completion.complete(false)
                            return@launch
                        }
                        if (success) {
                            _connectionState.postValue(CONNECTED)
                            _connectionFailureReason.postValue(null)
                            completion.complete(true)
                            FeedbackDiagnosticsRegistry.record("PLEX_CONNECTION", "ATTEMPT_COMPLETED", mapOf("result" to "SUCCESS"), "plex_compat_$attemptGeneration")
                            Timber.i("[PlexConnection] CONNECT_SUCCESS")
                            Timber.i("Connection success with retry")
                        } else {
                            _connectionState.postValue(CONNECTION_FAILED)
                            val reason = latestConnectionFailureReason ?: "NO_VALID_CANDIDATE"
                            _connectionFailureReason.postValue(reason)
                            completion.complete(false)
                            FeedbackDiagnosticsRegistry.record("PLEX_CONNECTION", "ATTEMPT_COMPLETED", mapOf("result" to "FAILED", "failure_class" to reason.take(40)), "plex_compat_$attemptGeneration")
                            Timber.e("[PlexConnection] CONNECT_FAILED reason=$reason")
                            Timber.e("Connection failed with retry")
                        }
                } catch (cancelled: CancellationException) {
                    completion.complete(false)
                    throw cancelled
                } finally {
                    clearAttemptIfCurrent(attemptGeneration, completion)
                }
                    }
            synchronized(connectionAttemptLock) {
                if (attemptGeneration == connectionAttemptGeneration) prevConnectToServerJob = job
            }
        }

        /**
         * Waits for an existing startup/network connection attempt to settle. This never starts a
         * probe itself: remote playback can wait for the app's single startup attempt, while local
         * playback does not call this method at all.
         */
        suspend fun awaitConnectionReady(timeoutMillis: Long): Boolean {
            if (_connectionState.value == CONNECTED) return true
            val completion = connectionAttemptCompletion ?: return false
            return withTimeoutOrNull(timeoutMillis) { completion.await() } == true
        }

        private fun startAuthoritativeConnect(reason: PlexConnectionRequestReason) {
            val manager = connectionManager ?: return
            val completion: CompletableDeferred<Boolean>
            val attemptGeneration: Long
            synchronized(connectionAttemptLock) {
                if (prevConnectToServerJob?.isCompleted == false) {
                    Timber.d("[PlexConnection] CONNECT_SHARED reason=$reason")
                    FeedbackDiagnosticsRegistry.record("PLEX_CONNECTION", "RETRY_COALESCED", mapOf("reason" to reason.name))
                    return
                }
                completion = CompletableDeferred()
                connectionAttemptCompletion = completion
                attemptGeneration = ++connectionAttemptGeneration
            }
            MigrationBaselineCounters.increment(MigrationBaselineCounters.Key.PLEX_CONNECTION_ATTEMPTS)
            Timber.i("[CONNECTION_ATTEMPT_STARTED] reason=$reason")
            FeedbackDiagnosticsRegistry.record("PLEX_CONNECTION", "ATTEMPT_STARTED", mapOf("reason" to reason.name), "plex_compat_$attemptGeneration")
            val job = CoroutineScope(Dispatchers.Main).launch {
                try {
                    val result = try {
                        manager.connect(reason)
                    } catch (error: Throwable) {
                        Timber.e(error, "[PlexConnection] CONNECT_EXCEPTION reason=$reason")
                        Result.failure(error)
                    }
                    if (!isCurrentAttempt(attemptGeneration, completion)) {
                        recordStaleAttempt(attemptGeneration)
                        completion.complete(false)
                        return@launch
                    }
                    projectAuthoritativeState(manager.state.value)
                    result.onSuccess { snapshot ->
                        url = snapshot.serverUrl
                        val liveEvidence = manager.state.value is local.oss.chronicle.architecture.PlexConnectionState.Connected &&
                            snapshot.candidateAvailability == local.oss.chronicle.architecture.PlexCandidateAvailability.CANDIDATES_AVAILABLE
                        completion.complete(liveEvidence)
                        if (liveEvidence) {
                            Timber.i("[CONNECTION_ATTEMPT_COMPLETED] reason=$reason evidence=LIVE")
                        } else {
                            FeedbackDiagnosticsRegistry.record(
                                "PLEX_CONNECTION",
                                "CACHED_ROUTE_REUSED",
                                mapOf("availability" to snapshot.candidateAvailability.name),
                                correlationRef = "plex_compat_$attemptGeneration",
                            )
                            Timber.i("[CONNECTION_ATTEMPT_COMPLETED] reason=$reason evidence=CACHED_ROUTE")
                        }
                    }.onFailure { error ->
                        val failure = error.message ?: "NO_VALID_CANDIDATES"
                        completion.complete(false)
                        Timber.w("[CONNECTION_ATTEMPT_FAILED] reason=$reason failure=$failure")
                    }
                } catch (cancelled: CancellationException) {
                    completion.complete(false)
                    throw cancelled
                } finally {
                    clearAttemptIfCurrent(attemptGeneration, completion)
                }
            }
            synchronized(connectionAttemptLock) {
                if (attemptGeneration == connectionAttemptGeneration) prevConnectToServerJob = job
            }
        }

        /** Mirrors the authoritative manager for legacy LiveData consumers. */
        fun applyAuthoritativeResult(result: Result<PlexConnectionSnapshot>) {
            if (connectionManager != null) {
                // The manager's StateFlow is authoritative. Project its current value rather than
                // trusting an arbitrarily delayed Result from an older refresh coroutine.
                projectAuthoritativeState(connectionManager.state.value)
                return
            }
            result.onSuccess { snapshot ->
                url = snapshot.serverUrl
                _connectionState.postValue(CONNECTED)
                _connectionFailureReason.postValue(null)
            }.onFailure { error ->
                _connectionState.postValue(CONNECTION_FAILED)
                _connectionFailureReason.postValue(error.message ?: "NO_VALID_CANDIDATES")
            }
        }

        /** Clear server data from [plexPrefsRepo] and [url] managed by [PlexConfig] */
        fun clear() {
            connectionManager?.invalidate(reason = "SIGN_OUT")
            plexPrefsRepo.clear()
            _connectionState.postValue(NOT_CONNECTED)
            url = PLACEHOLDER_URL
            connectionSet.clear()
            scopedPlexServiceFactoryProvider.get().clearCache()
        }

        fun clearServer() {
            connectionManager?.invalidate(reason = "SERVER_CLEARED")
            _connectionState.postValue(NOT_CONNECTED)
            url = PLACEHOLDER_URL
            plexPrefsRepo.server = null
            plexPrefsRepo.library = null
        }

        fun clearLibrary() {
            plexPrefsRepo.library = null
        }

        fun clearUser() {
            connectionManager?.invalidate(reason = "USER_CLEARED")
            plexPrefsRepo.library = null
            plexPrefsRepo.server = null
            plexPrefsRepo.user = null
        }

        /**
         * Temporarily update server configuration for multi-account sync.
         * This allows syncing libraries from different servers/accounts by updating
         * the global PlexConfig state temporarily during the sync operation.
         *
         * @param connections List of server connections to test
         * @param authToken The auth token to use for this server
         */
        suspend fun updateServerForSync(
            connections: List<Connection>,
            authToken: String,
            serverId: String? = null,
        ): Boolean {
            connectionManager?.let { manager ->
                val result =
                    manager.connectForCandidates(
                        serverId = serverId,
                        candidates = connections,
                        accessToken = authToken,
                        reason = PlexConnectionRequestReason.LIBRARY_SYNC,
                    )
                result.onSuccess { snapshot ->
                    url = snapshot.serverUrl
                }
                projectAuthoritativeState(manager.state.value)
                return result.isSuccess
            }
            Timber.d("updateServerForSync: Setting ${connections.size} connections")
            setPotentialConnections(connections)

            // Temporarily update the auth token in prefs for the interceptor to use
            val previousToken = plexPrefsRepo.accountAuthToken
            plexPrefsRepo.accountAuthToken = authToken

            return try {
                // Connect to the server with the new connections
                // This will update PlexConfig.url with the viable connection
                val plexMediaService = Injector.get().plexMediaService()
                connectToServerWithRetry(plexMediaService)
            } catch (e: Exception) {
                Timber.e(e, "Failed to update server for sync")
                false
            } finally {
                // Note: We keep the updated token and URL for the duration of the sync
                // The caller is responsible for restoring previous state if needed
            }
        }

        sealed class ConnectionResult {
            data class Success(val url: String) : ConnectionResult()

            data class Failure(val reason: String, val originalException: Throwable? = null) : ConnectionResult()
        }

        /**
         * Connects to the Plex server with retry logic.
         * Attempts multiple connection methods in order, retrying on network failures.
         *
         * @param plexMediaService Service for checking server connectivity
         * @return true if connection was established, false if all attempts failed
         */
        @OptIn(InternalCoroutinesApi::class)
        suspend fun connectToServerWithRetry(plexMediaService: PlexMediaService): Boolean {
            connectionManager?.let { manager ->
                val result = manager.connect(PlexConnectionRequestReason.USER_REQUEST)
                result.onSuccess { snapshot ->
                    url = snapshot.serverUrl
                }
                projectAuthoritativeState(manager.state.value)
                return result.isSuccess
            }
            Timber.d("Attempting to connect to server with retry")

            return when (
                val result =
                    withRetry(
                        config = connectionRetryConfig,
                        shouldRetry = { error -> isRetryableConnectionError(error) },
                        onRetry = { attempt, delay, error ->
                            Timber.w("Connection attempt $attempt failed, retrying in ${delay}ms: ${error.message}")
                        },
                    ) { attempt ->
                        Timber.d("Connection attempt $attempt")
                        connectToServerInternal(plexMediaService)
                    }
            ) {
                is RetryResult.Success -> {
                    Timber.d("Server connection successful after ${result.attemptNumber} attempt(s)")
                    true
                }
                is RetryResult.Failure -> {
                    latestConnectionFailureReason =
                        result.error.cause?.let(PlexConnectionDiagnostics::failureReason)
                            ?: result.error.message
                    Timber.e(
                        "Server connection failed after ${result.attemptsMade} attempts: " +
                            latestConnectionFailureReason,
                    )
                    false
                }
            }
        }

        /**
         * Determines if an error is retryable based on its type.
         * Network-related errors are retryable, while other errors are not.
         */
        private fun isRetryableConnectionError(error: Throwable): Boolean {
            return when (error) {
                is SocketTimeoutException,
                is UnknownHostException,
                is ConnectException,
                is IOException,
                -> true
                else -> false
            }
        }

        /**
         * Internal connection logic extracted from existing connectToServer.
         * Throws exception on failure for retry handler to catch.
         *
         * @return true on successful connection
         * @throws Exception on connection failure
         */
        @OptIn(InternalCoroutinesApi::class)
        private suspend fun connectToServerInternal(plexMediaService: PlexMediaService): Boolean {
            val startTime = System.currentTimeMillis()
            Timber.d("Starting connection attempt to server")

            try {
                val connectionResult = chooseViableConnections(plexMediaService)
                val elapsed = System.currentTimeMillis() - startTime

                Timber.i("Returned connection result=${connectionResult::class.simpleName} after ${elapsed}ms")

                if (connectionResult is Success && connectionResult.url != PLACEHOLDER_URL) {
                    url = connectionResult.url
                    Timber.d("Connection established in ${elapsed}ms")
                    return true
                } else {
                    val failure = connectionResult as? Failure
                    val message = failure?.reason ?: "Unknown failure"
                    latestConnectionFailureReason = failure?.reason ?: PlexConnectionDiagnostics.failureReason(IOException(message))
                    Timber.w("Connection failed after ${elapsed}ms: $message")

                    // Re-throw original exception if present (preserves non-retryable errors)
                    if (failure?.originalException != null) {
                        throw failure.originalException
                    }

                    // Otherwise throw IOException for retryable network errors
                    throw IOException("Connection failed: $message")
                }
            } catch (e: Exception) {
                val elapsed = System.currentTimeMillis() - startTime
                latestConnectionFailureReason = PlexConnectionDiagnostics.failureReason(e)
                Timber.w("Connection failed after ${elapsed}ms: ${e.message}")
                throw e
            }
        }

        /**
         * Attempts to connect to all [Connection]s in [connectionSet] via [PlexMediaService.checkServer].
         *
         * Probes connections in **tiered priority order**:
         *   1. LAN ([Connection.local] = true)
         *   2. Direct WAN ([Connection.local] = false, [Connection.relay] = false)
         *   3. Plex Relay ([Connection.relay] = true) — last resort, ~2 Mbps bandwidth cap
         *
         * Within each tier the candidates race in parallel (lowest-RTT wins). A lower tier is
         * only opened if every connection in the previous tier failed. This mirrors the
         * official Plex client and avoids unnecessarily burning the user's relay quota / forcing
         * high-bitrate streams down a 2 Mbps tunnel when a direct WAN connection is reachable.
         *
         * If all tiers exhaust without a success, returns [Failure]. The whole probe is bounded
         * by [CONNECTION_TIMEOUT_MS]; if it elapses, returns a "Connection timed out" [Failure].
         */
        @InternalCoroutinesApi
        @OptIn(ExperimentalCoroutinesApi::class)
        private suspend fun chooseViableConnections(plexMediaService: PlexMediaService): ConnectionResult {
            val timeoutFailureReason = "Connection timed out"
            val lastKnownGood = url.takeUnless { it == PLACEHOLDER_URL }
            val allConnections =
                connectionSet.sortedWith(
                    compareBy<Connection> { if (it.uri == lastKnownGood) 0 else 1 }
                        .thenComparingInt { it.priority },
                )
            val attemptId = PlexConnectionDiagnostics.nextAttemptId()
            val attemptStartedAt = System.currentTimeMillis()
            if (lastKnownGood != null) {
                Timber.i(
                    "[PlexConnect] LAST_KNOWN_GOOD_PRESENT attempt=$attemptId " +
                        "candidateCount=${allConnections.count { it.uri == lastKnownGood }}",
                )
            }

            // Skip LAN candidates only when we know the phone is on cellular without a VPN —
            // a private LAN address (10.x, 192.168.x, etc.) is unreachable on cellular and
            // would waste the full per-tier timeout before falling through to WAN.
            // When state is Unknown, or Connected without explicit cellular flag, allow LAN probing.
            val networkState = networkMonitor.currentState
            val isCellularOnly =
                networkState is NetworkState.Connected &&
                    networkState.isCellular &&
                    !networkState.isWifi &&
                    !networkState.isVpn
            val canReachLan = !isCellularOnly
            val connections =
                if (canReachLan) {
                    allConnections
                } else {
                    val skipped = allConnections.filter { it.local }
                    if (skipped.isNotEmpty()) {
                        Timber.i(
                            "Network is cellular-only (no VPN) — skipping ${skipped.size} LAN candidate(s)",
                        )
                    }
                    allConnections.filter { !it.local }
                }

            Timber.d("[PlexConnect] CANDIDATE_SET tieredCount=${connections.size}")
            Timber.i(
                "[PlexConnect] ATTEMPT_START attempt=$attemptId reason=retry " +
                    "candidateCount=${connections.size}",
            )
            MigrationBaselineCounters.increment(MigrationBaselineCounters.Key.PLEX_CONNECTION_ATTEMPTS)

            //  If there's only one connection, don't catch exceptions - let them propagate for proper retry handling
            if (connections.size == 1) {
                val conn = connections.first()
                val candidate = PlexConnectionDiagnostics.candidateType(conn)
                val candidateStart = System.currentTimeMillis()
                Timber.d("[PlexConnect] SINGLE_CANDIDATE type=$candidate")
                Timber.i(
                    "[PlexConnect] CANDIDATE_START attempt=$attemptId candidate=$candidate " +
                        "protocol=${PlexConnectionDiagnostics.protocol(conn)} " +
                        "addressType=${PlexConnectionDiagnostics.addressType(conn)} " +
                        "ipFamily=${PlexConnectionDiagnostics.ipFamily(conn)}",
                )
                if (conn.relay) {
                    Timber.w(
                        "Falling back to Plex Relay for server ${plexPrefsRepo.server?.name ?: "?"} " +
                            "— bandwidth limited to ~2 Mbps (relay is the only known connection)",
                    )
                }
                return try {
                    MigrationBaselineCounters.increment(MigrationBaselineCounters.Key.CONNECTION_CANDIDATE_PROBES)
                    Timber.d("[PlexConnect] HTTP_START endpoint=IDENTITY attempt=$attemptId candidate=$candidate")
                    val result = plexMediaService.checkServer(conn.uri)
                    val duration = System.currentTimeMillis() - candidateStart
                    Timber.i(
                        "[PlexConnect] HTTP_RESPONSE code=${result.code()} durationMs=$duration " +
                            "attempt=$attemptId candidate=$candidate",
                    )
                    if (result.isSuccessful) {
                        Timber.d("[PlexConnect] SINGLE_CANDIDATE_SUCCESS type=$candidate")
                        Timber.i("[PlexConnect] AUTH_RESULT success=true reason=IDENTITY_RESPONSE")
                        Timber.i("[PlexConnect] CANDIDATE_SUCCESS attempt=$attemptId candidate=$candidate totalMs=$duration")
                        Timber.i("[PlexConnect] ATTEMPT_SUCCESS attempt=$attemptId selected=$candidate totalMs=$duration")
                        Success(conn.uri)
                    } else {
                        val failure = "HTTP_${result.code()}"
                        Timber.i("[PlexConnect] AUTH_RESULT success=false reason=$failure")
                        Timber.w(
                            "[PlexConnect] CANDIDATE_FAILED attempt=$attemptId candidate=$candidate " +
                                "phase=HTTP_FAILED error=$failure totalMs=$duration",
                        )
                        Timber.d("[PlexConnect] SINGLE_CANDIDATE_FAILED type=$candidate reason=$failure")
                        Timber.w("[PlexConnect] ATTEMPT_FAILED attempt=$attemptId failureSummary=$failure totalMs=$duration")
                        Failure(result.message() ?: failure)
                    }
                } catch (e: Throwable) {
                    val duration = System.currentTimeMillis() - candidateStart
                    val phase = PlexConnectionDiagnostics.failurePhase(e)
                    Timber.w(
                        "[PlexConnect] CANDIDATE_FAILED attempt=$attemptId candidate=$candidate " +
                            "phase=$phase error=${PlexConnectionDiagnostics.failureReason(e)} totalMs=$duration",
                    )
                    Timber.w(
                        "[PlexConnect] ATTEMPT_FAILED attempt=$attemptId " +
                            "failureSummary=${PlexConnectionDiagnostics.failureReason(e)} totalMs=$duration",
                    )
                    Failure(PlexConnectionDiagnostics.failureReason(e), e)
                }
            }

            // Multiple connections - tier them by priority and race within each tier.
            val tiers = connections.groupBy { it.priority }.toSortedMap()
            return withTimeoutOrNull(MAX_CONNECTION_TIME_MS) {
                val unknownFailureReason = "Failed for unknown reason"
                Timber.i("Choosing viable connection from ${connectionSet.size} candidate(s)")

                var lastFailure: Failure? = null
                for ((tier, tierConnections) in tiers) {
                    val tierName =
                        when (tier) {
                            Connection.PRIORITY_LAN -> "LAN"
                            Connection.PRIORITY_DIRECT_WAN -> "direct WAN"
                            else -> "relay"
                        }
                    Timber.i("Probing $tierName tier with ${tierConnections.size} candidate(s)")

                    // Each tier gets its own per-tier timeout so a dead LAN address can't
                    // consume the entire budget and prevent WAN/relay from being tried.
                    // LAN gets a shorter budget (3s) since it fails fast when unreachable;
                    // WAN/relay get a longer budget (4s) to handle higher RTT.
                    val tierTimeoutMs =
                        if (tier == Connection.PRIORITY_LAN) CONNECTION_TIMEOUT_LAN_MS else CONNECTION_TIMEOUT_WAN_MS
                    val tierResult =
                        withTimeoutOrNull(tierTimeoutMs) {
                            raceTier(tierConnections, plexMediaService, unknownFailureReason, attemptId)
                        } ?: run {
                            Timber.i("Tier $tierName timed out after ${tierTimeoutMs}ms; trying next tier")
                            Failure(timeoutFailureReason) as ConnectionResult
                        }
                    if (tierResult is Success) {
                        if (tier == Connection.PRIORITY_RELAY) {
                            Timber.w(
                                "Falling back to Plex Relay for server ${plexPrefsRepo.server?.name ?: "?"} " +
                                    "— bandwidth limited to ~2 Mbps; LAN and direct WAN both unreachable",
                            )
                        }
                        Timber.d("[PlexConnect] SELECTED_TIER tier=$tierName")
                        Timber.i(
                            "[PlexConnect] ATTEMPT_SUCCESS attempt=$attemptId selected=$tierName " +
                                "totalMs=${System.currentTimeMillis() - attemptStartedAt}",
                        )
                        return@withTimeoutOrNull tierResult
                    }
                    lastFailure = tierResult as Failure
                    Timber.i("Tier $tierName exhausted: ${tierResult.reason}; trying next tier")
                }

                Timber.i("All tiers exhausted; last failure: ${lastFailure?.reason}")
                Timber.w(
                    "[PlexConnect] ATTEMPT_FAILED attempt=$attemptId " +
                        "failureSummary=${lastFailure?.reason ?: "NO_VALID_CANDIDATE"} " +
                        "totalMs=${System.currentTimeMillis() - attemptStartedAt}",
                )
                lastFailure ?: Failure(unknownFailureReason)
            } ?: Failure(timeoutFailureReason).also {
                Timber.w("[PlexConnect] ATTEMPT_FAILED attempt=$attemptId failureSummary=REQUEST_TIMEOUT")
            }
        }

        /**
         * Races a single tier of connections in parallel. Returns the first [Success], or a
         * [Failure] aggregating the tier's losers if every candidate fails.
         */
        @OptIn(ExperimentalCoroutinesApi::class)
        private suspend fun raceTier(
            tierConnections: List<Connection>,
            plexMediaService: PlexMediaService,
            unknownFailureReason: String,
            attemptId: Long,
        ): ConnectionResult =
            coroutineScope {
                val deferredConnections =
                    tierConnections.map { conn ->
                        async {
                            val candidateStart = System.currentTimeMillis()
                            val candidate = PlexConnectionDiagnostics.candidateType(conn)
                            Timber.i(
                                "[PlexConnect] CANDIDATE_START attempt=$attemptId candidate=$candidate " +
                                    "protocol=${PlexConnectionDiagnostics.protocol(conn)} " +
                                    "addressType=${PlexConnectionDiagnostics.addressType(conn)} " +
                                    "ipFamily=${PlexConnectionDiagnostics.ipFamily(conn)}",
                            )
                            try {
                                MigrationBaselineCounters.increment(MigrationBaselineCounters.Key.CONNECTION_CANDIDATE_PROBES)
                                Timber.d("[PlexConnect] HTTP_START endpoint=IDENTITY attempt=$attemptId candidate=$candidate")
                                val result = plexMediaService.checkServer(conn.uri)
                                val duration = System.currentTimeMillis() - candidateStart
                                Timber.i(
                                    "[PlexConnect] HTTP_RESPONSE code=${result.code()} durationMs=$duration " +
                                        "attempt=$attemptId candidate=$candidate",
                                )
                                if (result.isSuccessful) {
                                    Timber.i("[PlexConnect] AUTH_RESULT success=true reason=IDENTITY_RESPONSE")
                                    Timber.i("[PlexConnect] CANDIDATE_SUCCESS attempt=$attemptId candidate=$candidate totalMs=$duration")
                                    Timber.d("[PlexConnect] CONNECTION_TEST_SUCCESS type=$candidate")
                                    Success(conn.uri)
                                } else {
                                    val failure = "HTTP_${result.code()}"
                                    Timber.i("[PlexConnect] AUTH_RESULT success=false reason=$failure")
                                    Timber.w(
                                        "[PlexConnect] CANDIDATE_FAILED attempt=$attemptId candidate=$candidate " +
                                            "phase=HTTP_FAILED error=$failure totalMs=$duration",
                                    )
                                    Timber.d("[PlexConnect] CONNECTION_TEST_FAILED type=$candidate reason=$failure")
                                    Failure(failure)
                                }
                            } catch (e: Throwable) {
                                val duration = System.currentTimeMillis() - candidateStart
                                val failure = PlexConnectionDiagnostics.failureReason(e)
                                Timber.w(
                                    "[PlexConnect] CANDIDATE_FAILED attempt=$attemptId candidate=$candidate " +
                                        "phase=${PlexConnectionDiagnostics.failurePhase(e)} error=$failure totalMs=$duration",
                                )
                                Timber.d("[PlexConnect] CONNECTION_TEST_EXCEPTION type=$candidate reason=$failure")
                                Failure(failure, e)
                            }
                        }
                    }

                /**
                 * Returns the first completed [Success] in the tier, or `null` if none has
                 * completed yet. Walks the list in declared order so the lowest-RTT connection
                 * that wins the race is the one that finished first.
                 */
                fun firstCompletedSuccess(): Success? {
                    for (deferred in deferredConnections) {
                        if (deferred.isCompleted) {
                            val completed = deferred.getCompleted()
                            if (completed is Success) return completed
                        }
                    }
                    return null
                }

                // Check for an immediate winner (in case async ran synchronously before we polled).
                firstCompletedSuccess()?.let { winner ->
                    deferredConnections.forEach { it.cancel("Tier sibling won: $winner") }
                    return@coroutineScope winner
                }

                while (deferredConnections.any { it.isActive }) {
                    delay(500)
                    firstCompletedSuccess()?.let { winner ->
                        deferredConnections.forEach { it.cancel("Tier sibling won: $winner") }
                        return@coroutineScope winner
                    }
                }

                // Final sweep after every candidate has completed.
                firstCompletedSuccess()?.let { return@coroutineScope it }

                // All in tier failed. Return the most informative failure.
                val firstFailureWithException =
                    deferredConnections.firstOrNull {
                        it.isCompleted && (it.getCompleted() as? Failure)?.originalException != null
                    }
                if (firstFailureWithException != null) {
                    return@coroutineScope firstFailureWithException.getCompleted() as Failure
                }
                val anyFailure =
                    deferredConnections.firstOrNull { it.isCompleted }?.getCompleted() as? Failure
                anyFailure ?: Failure(unknownFailureReason)
            }
    }
