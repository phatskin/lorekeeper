package local.oss.chronicle.data.sources.plex

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import local.oss.chronicle.architecture.MigrationBaselineCounters
import local.oss.chronicle.architecture.PlexCandidateAvailability
import local.oss.chronicle.architecture.PlexConnectionManager
import local.oss.chronicle.architecture.PlexConnectionRequestReason
import local.oss.chronicle.architecture.PlexConnectionSnapshot
import local.oss.chronicle.architecture.PlexConnectionState
import local.oss.chronicle.architecture.PlexServerIdentity
import local.oss.chronicle.data.local.AccountRepository
import local.oss.chronicle.data.local.LibraryRepository
import local.oss.chronicle.data.model.Library
import local.oss.chronicle.data.sources.plex.model.Connection
import local.oss.chronicle.features.feedback.FeedbackDiagnosticsRegistry
import local.oss.chronicle.features.account.CredentialManager
import local.oss.chronicle.util.NetworkMonitor
import local.oss.chronicle.util.NetworkState
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import java.util.concurrent.atomic.AtomicLong

/** A small injectable time boundary keeps recovery/backoff tests deterministic. */
fun interface PlexConnectionClock {
    fun nowMs(): Long
}

@Singleton
class SystemPlexConnectionClock
    @Inject
    constructor() : PlexConnectionClock {
        override fun nowMs(): Long = System.currentTimeMillis()
    }

/**
 * The single runtime owner of Plex route selection, probing, state, reuse, and invalidation.
 *
 * [ConnectionProber] remains the focused HTTP probe implementation. It is deliberately not
 * exposed to consumers; all callers share this manager's in-flight operation and route cache.
 */
@Singleton
class PlexConnectionManagerImpl
    @Inject
    constructor(
        private val plexServerRepositoryProvider: Provider<local.oss.chronicle.architecture.PlexServerRepository>,
        private val libraryRepository: LibraryRepository,
        private val accountRepository: AccountRepository,
        private val credentialManager: CredentialManager,
        private val accountSession: local.oss.chronicle.architecture.PlexAccountSession,
        private val plexPrefsRepo: PlexPrefsRepo,
        private val connectionProber: ConnectionProber,
        private val networkMonitor: NetworkMonitor,
        private val clock: PlexConnectionClock,
    ) : PlexConnectionManager {
        companion object {
            const val ROUTE_FRESHNESS_MS = 5 * 60 * 1000L
            const val RECOVERY_BACKOFF_MS = 5_000L
            const val LAN_BUDGET_MS = 3_000L
            const val WAN_BUDGET_MS = 4_000L
            const val OVERALL_ATTEMPT_BUDGET_MS = 11_000L
        }

        private data class RouteKey(
            val serverId: String,
            val libraryId: String?,
        )

        /**
         * Connectivity work is server-scoped, not library-scoped. A library is a consumer of a
         * server route, so it must not be able to start a second probe while another caller is
         * validating that same server on the same network generation.
         */
        private data class AttemptKey(
            val serverId: String,
            val networkGeneration: Long,
        )

        private data class RouteSource(
            val server: PlexServerIdentity,
            val library: Library?,
            val candidates: List<Connection>,
            val authToken: String?,
            val lastKnownGoodUri: String?,
            val lastKnownGoodAt: Long?,
        )

        private data class FailedAttempt(
            val failedAtMs: Long,
            val reason: String,
        )

        private val _state = MutableStateFlow<PlexConnectionState>(initialState())
        override val state: StateFlow<PlexConnectionState> = _state.asStateFlow()

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val inFlight = ConcurrentHashMap<AttemptKey, Deferred<Result<PlexConnectionSnapshot>>>()
        private val failedAttempts = ConcurrentHashMap<AttemptKey, FailedAttempt>()
        private val routes = ConcurrentHashMap<RouteKey, PlexConnectionSnapshot>()
        private val serverRoutes = ConcurrentHashMap<String, PlexConnectionSnapshot>()
        private val invalidated = ConcurrentHashMap.newKeySet<RouteKey>()
        private val attemptIds = AtomicLong(0L)

        private val plexServerRepository: local.oss.chronicle.architecture.PlexServerRepository
            get() = plexServerRepositoryProvider.get()

        override suspend fun connect(reason: PlexConnectionRequestReason): Result<PlexConnectionSnapshot> {
            if (!networkMonitor.isConnected) {
                setState(PlexConnectionState.Offline)
                return failure("OFFLINE")
            }
            val server = plexServerRepository.selectedServer.value
            if (server == null) {
                setState(PlexConnectionState.ServerUnavailable)
                return failure("SERVER_UNKNOWN")
            }
            val source = sourceForServer(server, null, null, null)
            return connectSource(
                RouteKey(server.serverId, null),
                source,
                reason,
                force = reason == PlexConnectionRequestReason.NETWORK_CHANGE ||
                    reason == PlexConnectionRequestReason.USER_REQUEST ||
                    reason == PlexConnectionRequestReason.USER_RETRY,
            )
        }

        override suspend fun connectForCandidates(
            serverId: String?,
            candidates: List<Connection>,
            accessToken: String,
            reason: PlexConnectionRequestReason,
        ): Result<PlexConnectionSnapshot> {
            val selected = plexServerRepository.selectedServer.value
            val effectiveServerId = serverId?.takeIf { it.isNotBlank() } ?: selected?.serverId
            if (effectiveServerId.isNullOrBlank()) {
                setState(PlexConnectionState.ServerUnavailable)
                return failure("SERVER_UNKNOWN")
            }
            val base = plexServerRepository.servers.value.firstOrNull { it.serverId == effectiveServerId } ?: selected
            val server =
                (base ?: PlexServerIdentity(effectiveServerId, effectiveServerId)).copy(
                    candidates = candidates.map(PlexServerRepositoryImpl::toCandidate),
                    candidatesLoaded = true,
                    accessToken = accessToken.takeIf { it.isNotBlank() } ?: base?.accessToken,
                )
            plexServerRepository.upsert(server)
            val source = sourceForServer(server, null, candidates, accessToken)
            return connectSource(RouteKey(server.serverId, null), source, reason, force = true)
        }

        override suspend fun resolve(
            libraryId: String,
            reason: PlexConnectionRequestReason,
        ): Result<PlexConnectionSnapshot> {
            if (!networkMonitor.isConnected) {
                setState(PlexConnectionState.Offline)
                return failure("OFFLINE")
            }
            val library = libraryRepository.getLibraryById(libraryId)
            if (library == null) {
                setState(PlexConnectionState.ServerUnavailable)
                return failure("SERVER_UNKNOWN")
            }
            val server = serverForLibrary(library)
            if (server == null) {
                setState(PlexConnectionState.ServerUnavailable)
                return failure("SERVER_UNKNOWN")
            }
            val source = sourceForServer(server, library, null, null)
            return connectSource(
                RouteKey(server.serverId, libraryId),
                source,
                reason,
                force = reason == PlexConnectionRequestReason.NETWORK_CHANGE,
            )
        }

        override suspend fun hasUsableRoute(libraryId: String): Boolean {
            if (!networkMonitor.isConnected) return false
            val library = libraryRepository.getLibraryById(libraryId) ?: return false
            val server = serverForLibrary(library) ?: return false
            val key = RouteKey(server.serverId, libraryId)
            if (routeFor(key) != null) return true
            val uri = library.chosenConnectionUri ?: library.serverUrl ?: return false
            return !library.authToken.isNullOrBlank() && uri.isNotBlank()
        }

        override fun hasCachedRoute(libraryId: String): Boolean {
            if (routes.keys.any { it.libraryId == libraryId && routeFor(it) != null }) return true
            val selectedServerId = plexServerRepository.selectedServer.value?.serverId ?: return false
            return routeFor(RouteKey(selectedServerId, libraryId)) != null
        }

        override fun invalidate(libraryId: String?, reason: String) {
            val keys =
                if (libraryId == null) {
                    (routes.keys + serverRoutes.keys.map { RouteKey(it, null) }).toSet()
                } else {
                    routes.keys.filter { it.libraryId == libraryId }.toSet()
                }
            keys.forEach { invalidated += it }
            Timber.i(
                "[PlexConnection] ROUTE_INVALIDATED reason=$reason " +
                    "scope=${libraryId?.substringAfterLast(':') ?: "all"} count=${keys.size}",
            )
            MigrationBaselineCounters.increment(MigrationBaselineCounters.Key.CONNECTION_ROUTE_INVALIDATIONS)
        }

        private suspend fun connectSource(
            key: RouteKey,
            source: RouteSource,
            reason: PlexConnectionRequestReason,
            force: Boolean = false,
        ): Result<PlexConnectionSnapshot> {
            val candidates = source.candidates
            if (candidates.isEmpty()) {
                val persisted = persistedRoute(source, key)
                if (persisted != null) {
                    FeedbackDiagnosticsRegistry.record(
                        "PLEX_CONNECTION",
                        "CACHED_ROUTE_REUSED",
                        mapOf("availability" to "CANDIDATES_NOT_LOADED"),
                    )
                    Timber.i("[PlexConnection] ROUTE_REUSED reason=$reason availability=CANDIDATES_NOT_LOADED")
                    return Result.success(persisted)
                }
                val reasonText =
                    if (source.server.candidatesLoaded) "NO_VALID_CANDIDATES" else "CANDIDATES_NOT_LOADED"
                setState(PlexConnectionState.Failed(reasonText))
                return failure(reasonText)
            }
            val token = source.authToken
            if (token.isNullOrBlank()) {
                setState(PlexConnectionState.Failed("AUTHENTICATION_UNAVAILABLE"))
                return failure("AUTHENTICATION_UNAVAILABLE")
            }

            val attemptKey = AttemptKey(key.serverId, currentNetworkGeneration())
            val validationRequired = force ||
                invalidated.contains(key) ||
                invalidated.contains(RouteKey(key.serverId, null))
            val existingRoute = routeFor(key)
            Timber.d(
                "[PlexConnection] REQUEST reason=$reason server=${safeServerId(source.server.serverId)} " +
                    "usableRoute=${existingRoute != null} validationRequired=$validationRequired " +
                    "networkGeneration=${attemptKey.networkGeneration}",
            )
            MigrationBaselineCounters.increment(MigrationBaselineCounters.Key.AUTHORITATIVE_CONNECTION_REQUESTS)
            // Check in-flight work before the reusable route. A non-forced artwork/playback
            // request arriving during a forced network validation must join that validation, not
            // return the pre-change route while a second caller probes the same server.
            val existing = inFlight[attemptKey]
            if (existing != null) {
                MigrationBaselineCounters.increment(MigrationBaselineCounters.Key.SHARED_CONNECTION_REQUESTS)
                FeedbackDiagnosticsRegistry.record(
                    "PLEX_CONNECTION",
                    "REQUEST_COALESCED",
                    mapOf(
                        "reason" to reason.name,
                        "generation" to attemptKey.networkGeneration.toString(),
                    ),
                )
                Timber.i("[PlexConnection] REQUEST_SHARED attempt=${attemptFor(existing)} reason=$reason")
                Timber.i(
                    "[PlexConnection] RECOVERY_COALESCED server=${safeServerId(key.serverId)} " +
                        "generation=${attemptKey.networkGeneration} reason=$reason",
                )
                return adoptRoute(source, key, existing.await())
            }

            val failed = failedAttempts[attemptKey]
            if (failed != null) {
                val ageMs = (clock.nowMs() - failed.failedAtMs).coerceAtLeast(0L)
                if (!force && ageMs < RECOVERY_BACKOFF_MS) {
                    setState(PlexConnectionState.Failed(failed.reason))
                    FeedbackDiagnosticsRegistry.record(
                        "PLEX_CONNECTION",
                        "RETRY_SUPPRESSED",
                        mapOf(
                            "reason" to reason.name,
                            "age_ms" to ageMs.toString(),
                            "backoff_ms" to RECOVERY_BACKOFF_MS.toString(),
                            "generation" to attemptKey.networkGeneration.toString(),
                        ),
                    )
                    Timber.i(
                        "[PlexConnection] RECOVERY_SUPPRESSED server=${safeServerId(key.serverId)} " +
                            "generation=${attemptKey.networkGeneration} ageMs=$ageMs backoffMs=$RECOVERY_BACKOFF_MS",
                    )
                    return failure(failed.reason)
                }
                Timber.i(
                    "[PlexConnection] RECOVERY_REVALIDATE server=${safeServerId(key.serverId)} " +
                        "generation=${attemptKey.networkGeneration} ageMs=$ageMs",
                )
            }

            val reusable = existingRoute?.takeIf { !validationRequired && isFresh(it, candidates) }
            if (reusable != null) {
                Timber.i("[PlexConnection] ROUTE_REUSED reason=$reason candidate=${reusable.candidateType}")
                MigrationBaselineCounters.increment(MigrationBaselineCounters.Key.CONNECTION_ROUTE_REUSES)
                FeedbackDiagnosticsRegistry.record(
                    "PLEX_CONNECTION",
                    "CACHED_ROUTE_REUSED",
                    mapOf("availability" to reusable.candidateAvailability.name),
                )
                return Result.success(reusable)
            }

            if (existingRoute != null) {
                Timber.d(
                    "[PlexConnection] ROUTE_REUSE_MISS reason=$reason " +
                        "validationRequired=$validationRequired " +
                        "fresh=${isFresh(existingRoute, candidates)} " +
                        "candidateMatch=${candidates.any { it.uri == existingRoute.serverUrl }}",
                )
            }

            val keepUsable = routeFor(key) != null
            if (!keepUsable) setState(PlexConnectionState.Connecting)
            val deferred = scope.async {
                val attemptId = attemptIds.incrementAndGet()
                performProbe(key, source, reason, attemptId, attemptKey.networkGeneration)
            }
            val winner = inFlight.putIfAbsent(attemptKey, deferred)
            if (winner != null) {
                deferred.cancel()
                MigrationBaselineCounters.increment(MigrationBaselineCounters.Key.SHARED_CONNECTION_REQUESTS)
                FeedbackDiagnosticsRegistry.record(
                    "PLEX_CONNECTION",
                    "REQUEST_COALESCED",
                    mapOf(
                        "reason" to reason.name,
                        "generation" to attemptKey.networkGeneration.toString(),
                    ),
                )
                Timber.i("[PlexConnection] REQUEST_SHARED attempt=${attemptFor(winner)} reason=$reason")
                Timber.i(
                    "[PlexConnection] RECOVERY_COALESCED server=${safeServerId(key.serverId)} " +
                        "generation=${attemptKey.networkGeneration} reason=$reason",
                )
                return adoptRoute(source, key, winner.await())
            }
            // Remove only when the shared operation itself completes. Removing from the caller's
            // cancellation path would allow a second probe while the first one is still running.
            deferred.invokeOnCompletion { inFlight.remove(attemptKey, deferred) }
            return adoptRoute(source, key, deferred.await())
        }

        private suspend fun performProbe(
            key: RouteKey,
            source: RouteSource,
            reason: PlexConnectionRequestReason,
            attemptId: Long,
            attemptNetworkGeneration: Long,
        ): Result<PlexConnectionSnapshot> {
            val ordered =
                source.candidates.distinctBy { it.uri }.sortedWith(
                    compareBy<Connection> { if (it.uri == source.lastKnownGoodUri) 0 else 1 }
                        .thenComparingInt { it.priority },
                )
            Timber.i(
                "[PlexConnect] ATTEMPT_START attempt=$attemptId server=${safeServerId(key.serverId)} " +
                    "generation=$attemptNetworkGeneration reason=$reason candidateCount=${ordered.size}",
            )
            FeedbackDiagnosticsRegistry.record(
                "PLEX_CONNECTION",
                "ATTEMPT_STARTED",
                mapOf(
                    "reason" to reason.name,
                    "candidate_count" to ordered.size.toString(),
                    "generation" to attemptNetworkGeneration.toString(),
                ),
                correlationRef = "plex_attempt_$attemptId",
            )
            MigrationBaselineCounters.increment(MigrationBaselineCounters.Key.AUTHORITATIVE_CONNECTION_ATTEMPTS)
            val startedAtMs = clock.nowMs()
            val winnerUri = try {
                connectionProber.probe(ordered, source.authToken.orEmpty(), reason.name)
            } catch (error: Throwable) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                val stale = !isCurrentNetworkAttempt(attemptNetworkGeneration)
                if (!stale) {
                    recordFailedAttempt(key, attemptNetworkGeneration, attemptId, "PROBE_FAILED")
                } else {
                    recordStaleAttempt(attemptId, attemptNetworkGeneration)
                }
                FeedbackDiagnosticsRegistry.record(
                    "PLEX_CONNECTION",
                    "ATTEMPT_COMPLETED",
                    mapOf(
                        "result" to "FAILED",
                        "failure_class" to PlexConnectionDiagnostics.failureReason(error),
                        "duration_ms" to (clock.nowMs() - startedAtMs).toString(),
                        "generation" to attemptNetworkGeneration.toString(),
                    ),
                    correlationRef = "plex_attempt_$attemptId",
                )
                return failure(if (stale) "STALE_NETWORK_ATTEMPT" else "PROBE_FAILED")
            }
            val winner = ordered.firstOrNull { it.uri == winnerUri }
            if (winner == null) {
                val failureReason = "NO_VALID_CANDIDATES"
                val stale = !isCurrentNetworkAttempt(attemptNetworkGeneration)
                if (!stale) {
                    recordFailedAttempt(key, attemptNetworkGeneration, attemptId, failureReason)
                } else {
                    recordStaleAttempt(attemptId, attemptNetworkGeneration)
                }
                FeedbackDiagnosticsRegistry.record(
                    "PLEX_CONNECTION",
                    "ATTEMPT_COMPLETED",
                    mapOf(
                        "result" to "FAILED",
                        "failure_class" to failureReason,
                        "duration_ms" to (clock.nowMs() - startedAtMs).toString(),
                        "generation" to attemptNetworkGeneration.toString(),
                    ),
                    correlationRef = "plex_attempt_$attemptId",
                )
                return failure(if (stale) "STALE_NETWORK_ATTEMPT" else failureReason)
            }
            if (!isCurrentNetworkAttempt(attemptNetworkGeneration)) {
                recordStaleAttempt(attemptId, attemptNetworkGeneration)
                return failure("STALE_NETWORK_ATTEMPT")
            }
            val snapshot =
                PlexConnectionSnapshot(
                    serverId = source.server.serverId,
                    libraryId = key.libraryId,
                    serverUrl = winner.uri,
                    candidateType = PlexConnectionDiagnostics.candidateType(winner),
                    checkedAtMs = clock.nowMs(),
                    protocol = winner.protocol,
                    candidateAvailability = PlexCandidateAvailability.CANDIDATES_AVAILABLE,
                    authToken = source.authToken,
                )
            routes[key] = snapshot
            serverRoutes[key.serverId] = snapshot.copy(libraryId = null)
            invalidated.remove(key)
            invalidated.remove(RouteKey(key.serverId, null))
            failedAttempts.keys.removeIf { it.serverId == key.serverId }
            persistRoute(source, snapshot)
            setState(PlexConnectionState.Connected(snapshot), evidence = "FRESH_SERVER_PROBE")
            FeedbackDiagnosticsRegistry.record(
                "PLEX_CONNECTION",
                "ATTEMPT_COMPLETED",
                mapOf(
                    "result" to "SUCCESS",
                    "evidence" to "FRESH_SERVER_PROBE",
                    "duration_ms" to (clock.nowMs() - startedAtMs).toString(),
                    "generation" to attemptNetworkGeneration.toString(),
                ),
                correlationRef = "plex_attempt_$attemptId",
            )
            Timber.i(
                "[PlexConnect] ATTEMPT_SUCCESS attempt=$attemptId server=${safeServerId(key.serverId)} " +
                    "generation=$attemptNetworkGeneration selected=${snapshot.candidateType}",
            )
            return Result.success(snapshot)
        }

        private fun recordFailedAttempt(
            key: RouteKey,
            attemptNetworkGeneration: Long,
            attemptId: Long,
            reason: String,
        ) {
            failedAttempts[AttemptKey(key.serverId, attemptNetworkGeneration)] =
                FailedAttempt(clock.nowMs(), reason)
            invalidated += key
            invalidated += RouteKey(key.serverId, null)
            setState(PlexConnectionState.Failed(reason))
            Timber.i(
                "[PlexConnect] ATTEMPT_FAILED attempt=$attemptId server=${safeServerId(key.serverId)} " +
                    "generation=$attemptNetworkGeneration reason=$reason",
            )
        }

        private fun isCurrentNetworkAttempt(attemptNetworkGeneration: Long): Boolean =
            currentNetworkGeneration() == attemptNetworkGeneration && networkMonitor.isConnected

        private fun recordStaleAttempt(attemptId: Long, attemptNetworkGeneration: Long) {
            FeedbackDiagnosticsRegistry.record(
                "PLEX_CONNECTION",
                "ATTEMPT_DISCARDED_STALE_NETWORK",
                mapOf("attempt_generation" to attemptNetworkGeneration.toString()),
                correlationRef = "plex_attempt_$attemptId",
            )
            Timber.i(
                "[PlexConnect] ATTEMPT_DISCARDED attempt=$attemptId " +
                    "generation=$attemptNetworkGeneration current=${currentNetworkGeneration()}",
            )
        }

        private suspend fun serverForLibrary(library: Library): PlexServerIdentity? {
            plexServerRepository.servers.value.firstOrNull { it.serverId == library.serverId }?.let { return it }
            if (!library.connections.isNullOrEmpty()) {
                val server =
                    PlexServerIdentity(
                        serverId = library.serverId,
                        name = library.serverName,
                        accessToken = library.authToken,
                        candidates = library.connections.map(PlexServerRepositoryImpl::toCandidate),
                        candidatesLoaded = true,
                    )
                plexServerRepository.upsert(server)
                return server
            }
            return null
        }

        private suspend fun sourceForServer(
            server: PlexServerIdentity,
            library: Library?,
            candidateOverride: List<Connection>?,
            tokenOverride: String?,
        ): RouteSource {
            val token =
                tokenOverride?.takeIf { it.isNotBlank() }
                    ?: library?.authToken?.takeIf { it.isNotBlank() }
                    ?: server.accessToken?.takeIf { it.isNotBlank() }
                    ?: accountToken(library)
                    ?: accountSession.credential
            val candidates = candidateOverride ?: PlexServerRepositoryImpl.toServerModel(server).connections
            return RouteSource(
                server = server,
                library = library,
                candidates = filterNetworkCandidates(candidates),
                authToken = token,
                lastKnownGoodUri = library?.chosenConnectionUri ?: plexPrefsRepo.serverLastKnownGoodUri,
                lastKnownGoodAt = library?.lastConnectionCheckAt ?: plexPrefsRepo.serverLastKnownGoodAt,
            )
        }

        private fun filterNetworkCandidates(candidates: List<Connection>): List<Connection> {
            val state = networkMonitor.currentState
            val cellularOnly =
                state is NetworkState.Connected && state.isCellular && !state.isWifi && !state.isVpn
            return if (cellularOnly) candidates.filterNot { it.local } else candidates
        }

        private fun accountToken(library: Library?): String? {
            val accountId = library?.accountId ?: return null
            val credentials = credentialManager.getCredentials(accountId) ?: return null
            val match = """"userToken"\s*:\s*"([^"]+)""".toRegex().find(credentials)?.groupValues?.getOrNull(1)
            return match ?: credentials.takeIf { !it.trim().startsWith("{") }
        }

        private suspend fun persistRoute(source: RouteSource, snapshot: PlexConnectionSnapshot) {
            if (source.library != null) {
                runCatching {
                    libraryRepository.updateLibrary(
                        source.library.copy(
                            serverUrl = snapshot.serverUrl,
                            chosenConnectionUri = snapshot.serverUrl,
                            lastConnectionCheckAt = snapshot.checkedAtMs,
                        ),
                    )
                }
            } else {
                plexPrefsRepo.serverLastKnownGoodUri = snapshot.serverUrl
                plexPrefsRepo.serverLastKnownGoodAt = snapshot.checkedAtMs
            }
        }

        private fun persistedRoute(source: RouteSource, key: RouteKey): PlexConnectionSnapshot? {
            val uri = source.lastKnownGoodUri ?: return null
            val at = source.lastKnownGoodAt ?: return null
            val age = clock.nowMs() - at
            if (age > ROUTE_FRESHNESS_MS || source.authToken.isNullOrBlank()) return null
            return PlexConnectionSnapshot(
                serverId = source.server.serverId,
                libraryId = key.libraryId,
                serverUrl = uri,
                candidateType = "PERSISTED",
                checkedAtMs = at,
                candidateAvailability = PlexCandidateAvailability.CANDIDATES_NOT_LOADED,
                authToken = source.authToken,
            )
        }

        private fun routeFor(key: RouteKey): PlexConnectionSnapshot? {
            val route = routes[key] ?: serverRoutes[key.serverId]?.copy(libraryId = key.libraryId)
            if (route == null) return null
            if (invalidated.contains(key) || invalidated.contains(RouteKey(key.serverId, null))) return null
            return route
        }

        private suspend fun adoptRoute(
            source: RouteSource,
            key: RouteKey,
            result: Result<PlexConnectionSnapshot>,
        ): Result<PlexConnectionSnapshot> {
            val snapshot = result.getOrNull() ?: return result
            val scoped = snapshot.copy(libraryId = key.libraryId)
            routes[key] = scoped
            serverRoutes[key.serverId] = snapshot.copy(libraryId = null)
            if (source.library != null) persistRoute(source, scoped)
            return Result.success(scoped)
        }

        override fun recordLiveRequestSuccess(
            serverId: String,
            libraryId: String?,
            serverUrl: String,
            candidateType: String,
            checkedAtMs: Long,
        ) {
            if (!networkMonitor.isConnected) return
            if (plexServerRepository.selectedServer.value?.serverId != serverId) return
            val snapshot = PlexConnectionSnapshot(
                serverId = serverId,
                libraryId = libraryId,
                serverUrl = serverUrl,
                candidateType = candidateType,
                checkedAtMs = checkedAtMs,
                candidateAvailability = PlexCandidateAvailability.CANDIDATES_AVAILABLE,
            )
            routes[RouteKey(serverId, libraryId)] = snapshot
            serverRoutes[serverId] = snapshot.copy(libraryId = null)
            invalidated.remove(RouteKey(serverId, libraryId))
            invalidated.remove(RouteKey(serverId, null))
            failedAttempts.keys.removeIf { it.serverId == serverId }
            // A successful request is route evidence, not necessarily a connection-state
            // transition. Publishing a new Connected snapshot for every request changes
            // checkedAtMs, which used to make MediaPlayerService treat normal Plex traffic as a
            // server change and replay the current audiobook.
            val previous = _state.value
            val samePublishedRoute =
                previous is PlexConnectionState.Connected &&
                    previous.connection.serverId == snapshot.serverId &&
                    previous.connection.serverUrl == snapshot.serverUrl &&
                    previous.connection.candidateType == snapshot.candidateType &&
                    previous.connection.candidateAvailability == snapshot.candidateAvailability
            if (!samePublishedRoute) {
                setState(PlexConnectionState.Connected(snapshot), evidence = "LIVE_REQUEST")
            }
        }

        override fun markNetworkUnavailable() {
            setState(PlexConnectionState.Offline)
        }

        private fun currentNetworkGeneration(): Long {
            return networkMonitor.networkGeneration
        }

        private fun isFresh(snapshot: PlexConnectionSnapshot, candidates: List<Connection>): Boolean =
            clock.nowMs() - snapshot.checkedAtMs <= ROUTE_FRESHNESS_MS &&
                candidates.any { it.uri == snapshot.serverUrl }

        private fun initialState(): PlexConnectionState =
            if (networkMonitor.isConnected) PlexConnectionState.ServerUnavailable else PlexConnectionState.Offline

        private fun setState(next: PlexConnectionState, evidence: String? = null) {
            val previous = _state.value
            _state.value = next
            if (previous != next) {
                val detail = mutableMapOf(
                    "previous_state" to stateName(previous),
                    "new_state" to stateName(next),
                )
                evidence?.let { detail["evidence"] = it }
                if (next is PlexConnectionState.Failed) detail["failure_class"] = next.reason.take(40)
                FeedbackDiagnosticsRegistry.record("PLEX_CONNECTION", "STATE_CHANGED", detail)
                if (previous is PlexConnectionState.Failed && next is PlexConnectionState.Connected) {
                    FeedbackDiagnosticsRegistry.record("PLEX_CONNECTION", "CONNECTION_RECOVERED", mapOf("evidence" to (evidence ?: "UNKNOWN")))
                }
            }
        }

        private fun stateName(state: PlexConnectionState): String =
            when (state) {
                PlexConnectionState.Offline -> "OFFLINE"
                PlexConnectionState.ServerUnavailable -> "SERVER_UNAVAILABLE"
                PlexConnectionState.Connecting -> "CONNECTING"
                is PlexConnectionState.Connected -> "CONNECTED"
                is PlexConnectionState.Failed -> "FAILED"
            }

        private fun <T> failure(reason: String): Result<T> = Result.failure(IllegalStateException(reason))

        private fun safeServerId(serverId: String): String = serverId.takeLast(12)

        private fun attemptFor(deferred: Deferred<*>): String = "shared:${System.identityHashCode(deferred)}"
    }
