package local.oss.chronicle.data.sources.plex

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import local.oss.chronicle.architecture.MigrationBaselineCounters
import local.oss.chronicle.data.sources.plex.model.Connection
import local.oss.chronicle.features.feedback.FeedbackDiagnosticsRegistry
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Probes a list of Plex server [Connection]s and returns the URI of the first reachable one.
 *
 * Off-network playback fix: this is the reusable implementation of the candidate race previously
 * locked inside [PlexConfig.chooseViableConnections]. [PlexConnectionManagerImpl] is now the only
 * production owner that calls it; the old callers remain constructor-level compatibility paths.
 *
 * Fix #4 (relay deprioritization): the prober now races connections **per tier** in priority
 * order — LAN, then direct WAN, then Plex Relay. A lower tier is only opened if every connection
 * in the previous tier failed. This mirrors the official Plex client and prevents the
 * bandwidth-limited (~2 Mbps) relay from being picked when a direct WAN connection is reachable.
 *
 * Notes:
 *  - Uses Plex's `/identity` endpoint, which does not require auth, so the global
 *    [PlexMediaService] (which carries the device's auth token via [PlexInterceptor]) is fine.
 *  - Each individual attempt has a short timeout so an unreachable connection doesn't block the
 *    others; the whole probe is also bounded by [PROBE_TIMEOUT_MS].
 */
@Singleton
open class ConnectionProber
    @Inject
    constructor(
        private val plexMediaServiceProvider: Provider<PlexMediaService>,
    ) {
        companion object {
            /** Wall-clock cap for the whole probe (all tiers combined). */
            const val PROBE_TIMEOUT_MS: Long = 11_000L
            const val LAN_TIER_TIMEOUT_MS: Long = 3_000L
            const val WAN_TIER_TIMEOUT_MS: Long = 4_000L
            const val RELAY_TIER_TIMEOUT_MS: Long = 4_000L
        }

        private data class CandidateOutcome(
            val routeType: String,
            val phase: String,
            val status: String,
            val durationMs: Long,
        )

        /**
         * Tier-aware probe via `/identity`. Returns the URI of the first connection in the
         * highest-priority reachable tier, or `null` if every candidate fails within
         * [PROBE_TIMEOUT_MS].
         *
         * @param connections The candidate server URIs (LAN, WAN, relay, ...).
         * @param authToken   The auth token to use for the probe. Currently unused because
         *                    `/identity` is unauthenticated, but accepted so that callers can
         *                    pass per-library tokens without having to know whether the probe
         *                    actually needs them - this future-proofs the API for fix #4.
         */
        open suspend fun probe(
            connections: List<Connection>,
            authToken: String,
        ): String? = probe(connections, authToken, "COMPATIBILITY")

        open suspend fun probe(
            connections: List<Connection>,
            @Suppress("UNUSED_PARAMETER") authToken: String,
            reason: String,
        ): String? {
            if (connections.isEmpty()) {
                Timber.w("[ConnectionProber] EMPTY reason=$reason")
                return null
            }

            val tiers = connections.groupBy { it.priority }.toSortedMap()
            Timber.d(
                "[ConnectionProber] START reason=$reason candidates=${connections.size} tiers=${tiers.size}",
            )

            val plexMediaService = plexMediaServiceProvider.get()
            val attemptId = PlexConnectionDiagnostics.nextAttemptId()
            val attemptStartedAt = System.currentTimeMillis()
            val outcomes = java.util.Collections.synchronizedList(mutableListOf<CandidateOutcome>())
            Timber.i(
                "[PlexConnect] ATTEMPT_START attempt=$attemptId reason=$reason " +
                    "candidateCount=${connections.size}",
            )

            var probeCompleted = false
            val result = withTimeoutOrNull(PROBE_TIMEOUT_MS) {
                for ((tier, tierConnections) in tiers) {
                    val tierName =
                        when (tier) {
                            Connection.PRIORITY_LAN -> "LAN"
                            Connection.PRIORITY_DIRECT_WAN -> "direct WAN"
                            else -> "relay"
                        }
                    val tierBudget =
                        when (tier) {
                            Connection.PRIORITY_LAN -> LAN_TIER_TIMEOUT_MS
                            Connection.PRIORITY_DIRECT_WAN -> WAN_TIER_TIMEOUT_MS
                            else -> RELAY_TIER_TIMEOUT_MS
                        }
                    val winner =
                        withTimeoutOrNull(tierBudget) {
                            raceTier(tierConnections, plexMediaService, tierName, attemptId, outcomes)
                        }
                    if (winner != null) {
                        if (tier == Connection.PRIORITY_RELAY) {
                            Timber.w("[ConnectionProber] RELAY_FALLBACK reason=$reason")
                        }
                        Timber.i("[ConnectionProber] SUCCESS reason=$reason tier=$tierName")
                        return@withTimeoutOrNull winner
                    }
                    Timber.d("[ConnectionProber] TIER_FAILED reason=$reason tier=$tierName")
                }
                Timber.w("[ConnectionProber] FAILED reason=$reason candidates=${connections.size}")
                probeCompleted = true
                null
            }
            if (result == null) {
                Timber.w(
                    "[PlexConnect] ATTEMPT_FAILED attempt=$attemptId " +
                        "failureSummary=${if (probeCompleted) "NO_VALID_CANDIDATE" else "REQUEST_TIMEOUT"} " +
                        "totalMs=${System.currentTimeMillis() - attemptStartedAt}",
                )
            } else {
                Timber.i(
                    "[PlexConnect] ATTEMPT_SUCCESS attempt=$attemptId " +
                        "selected=RESOLVED totalMs=${System.currentTimeMillis() - attemptStartedAt}",
                )
            }
            val phaseCounts = outcomes.groupingBy { it.phase }.eachCount()
            val routeCounts = outcomes.groupingBy { it.routeType }.eachCount()
            val statusCounts = outcomes.groupingBy { it.status }.eachCount()
            FeedbackDiagnosticsRegistry.record(
                "PLEX_CONNECTION",
                "PROBE_SUMMARY",
                mapOf(
                    "reason" to reason,
                    "candidate_count" to connections.size.toString(),
                    "route_types" to routeCounts.entries.joinToString(",") { "${it.key}:${it.value}" },
                    "failure_phases" to phaseCounts.entries.joinToString(",") { "${it.key}:${it.value}" },
                    "http_statuses" to statusCounts.entries.joinToString(",") { "${it.key}:${it.value}" },
                    "candidate_results" to outcomes.joinToString(";") {
                        "${it.routeType}|${it.phase}|${it.status}|${it.durationMs}"
                    },
                    "duration_ms" to (System.currentTimeMillis() - attemptStartedAt).toString(),
                ),
            )
            return result
        }

        /**
         * Races all connections in a single tier in parallel. Returns the URI of the first one
         * to succeed, or `null` if every candidate in the tier failed.
         */
        private suspend fun raceTier(
            tierConnections: List<Connection>,
            plexMediaService: PlexMediaService,
            tierName: String,
            attemptId: Long,
            outcomes: MutableList<CandidateOutcome>,
        ): String? =
            coroutineScope {
                Timber.d("[ConnectionProber] TIER_START tier=$tierName candidates=${tierConnections.size}")
                val deferred =
                    tierConnections.map { conn ->
                    async {
                        MigrationBaselineCounters.increment(MigrationBaselineCounters.Key.CONNECTION_CANDIDATE_PROBES)
                        val startedAt = System.currentTimeMillis()
                        val candidate = PlexConnectionDiagnostics.candidateType(conn)
                        Timber.i(
                            "[PlexConnect] CANDIDATE_START attempt=$attemptId candidate=$candidate " +
                                "protocol=${PlexConnectionDiagnostics.protocol(conn)} " +
                                "addressType=${PlexConnectionDiagnostics.addressType(conn)} " +
                                "ipFamily=${PlexConnectionDiagnostics.ipFamily(conn)}",
                        )
                        try {
                            Timber.d("[PlexConnect] HTTP_START endpoint=IDENTITY attempt=$attemptId candidate=$candidate")
                            val response = plexMediaService.checkServer(conn.uri)
                            val duration = System.currentTimeMillis() - startedAt
                            Timber.i(
                                "[PlexConnect] HTTP_RESPONSE code=${response.code()} durationMs=$duration " +
                                    "attempt=$attemptId candidate=$candidate",
                            )
                            if (response.isSuccessful) {
                                outcomes += CandidateOutcome(
                                    candidate,
                                    "HTTP_SUCCESS",
                                    response.code().toString(),
                                    duration,
                                )
                                Timber.d("[PlexConnect] AUTH_RESULT success=true reason=IDENTITY_RESPONSE")
                                Timber.i(
                                    "[PlexConnect] CANDIDATE_SUCCESS attempt=$attemptId candidate=$candidate totalMs=$duration",
                                )
                                Timber.d("[ConnectionProber] CANDIDATE_SUCCESS tier=$tierName")
                                conn.uri
                            } else {
                                val failure = "HTTP_${response.code()}"
                                outcomes += CandidateOutcome(
                                    candidate,
                                    "HTTP_FAILED",
                                    response.code().toString(),
                                    duration,
                                )
                                Timber.d("[PlexConnect] AUTH_RESULT success=false reason=$failure")
                                Timber.w(
                                    "[PlexConnect] CANDIDATE_FAILED attempt=$attemptId candidate=$candidate " +
                                        "phase=HTTP_FAILED error=$failure totalMs=$duration",
                                )
                                Timber.d(
                                    "[ConnectionProber] CANDIDATE_FAILED tier=$tierName code=${response.code()}",
                                )
                                null
                            }
                        } catch (t: Throwable) {
                            val duration = System.currentTimeMillis() - startedAt
                            val phase = PlexConnectionDiagnostics.failurePhase(t)
                            outcomes += CandidateOutcome(candidate, phase, "NONE", duration)
                            Timber.w(
                                "[PlexConnect] CANDIDATE_FAILED attempt=$attemptId candidate=$candidate " +
                                    "phase=$phase error=${PlexConnectionDiagnostics.failureReason(t)} totalMs=$duration",
                            )
                            Timber.d("[ConnectionProber] CANDIDATE_ERROR tier=$tierName type=${t.javaClass.simpleName}")
                            null
                            }
                        }
                    }

                // Return as soon as any candidate in this tier succeeds. Candidates in the same
                // tier have equal deterministic priority; lower tiers are still never started
                // until this tier has fully failed. The old awaitAll() behavior unnecessarily
                // waited for slow sibling probes after a valid candidate had already succeeded.
                while (true) {
                    val activeCandidates = deferred.filter { it.isActive }
                    if (activeCandidates.isEmpty()) break
                    val result =
                        select<String?> {
                            activeCandidates.forEach { candidate ->
                                candidate.onAwait { it }
                            }
                        }
                    if (result != null) {
                        deferred.forEach { it.cancel() }
                        return@coroutineScope result
                    }
                }
                deferred.firstOrNull { it.isCompleted }?.getCompleted()
            }
    }
