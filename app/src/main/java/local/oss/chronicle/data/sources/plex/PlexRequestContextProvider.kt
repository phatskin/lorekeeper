package local.oss.chronicle.data.sources.plex

import local.oss.chronicle.architecture.PlexAccountSession
import local.oss.chronicle.architecture.PlexConnectionManager
import local.oss.chronicle.architecture.PlexConnectionRequestReason
import local.oss.chronicle.architecture.PlexConnectionRoute
import local.oss.chronicle.architecture.PlexConnectionState
import local.oss.chronicle.architecture.PlexCredential
import local.oss.chronicle.architecture.PlexRequestContext
import local.oss.chronicle.architecture.PlexRequestContextProvider
import local.oss.chronicle.architecture.PlexRequestContextResult
import local.oss.chronicle.architecture.PlexRequestFailureReason
import local.oss.chronicle.architecture.PlexServerRepository
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Produces immutable request scopes from the three Stage 1 authorities.
 *
 * This class owns no discovery, probing, retry, or route cache. Those operations are delegated to
 * [PlexServerRepository] and [PlexConnectionManager] respectively.
 */
@Singleton
class PlexRequestContextProviderImpl
    @Inject
    constructor(
        private val accountSession: PlexAccountSession,
        private val serverRepository: PlexServerRepository,
        private val connectionManager: PlexConnectionManager,
    ) : PlexRequestContextProvider {
        override val activeAccountId: String?
            get() = accountSession.state.value.accountId

        override suspend fun getContext(
            serverId: String,
            libraryId: String?,
            reason: PlexConnectionRequestReason,
        ): PlexRequestContextResult {
            if (!accountSession.state.value.isAuthenticated || accountSession.credential.isNullOrBlank()) {
                return PlexRequestContextResult.Failure(
                    PlexRequestFailureReason.NO_AUTHENTICATED_ACCOUNT,
                    "No authenticated Plex account is available",
                )
            }

            val server = serverRepository.find(serverId)
                ?: return PlexRequestContextResult.Failure(
                    PlexRequestFailureReason.SERVER_UNAVAILABLE,
                    "Server identity is not available: $serverId",
                )

            val snapshot = runCatching {
                if (libraryId != null) {
                    connectionManager.resolve(libraryId, reason).getOrThrow()
                } else {
                    connectionManager.connect(reason).getOrThrow()
                }
            }.getOrElse { error ->
                return PlexRequestContextResult.Failure(
                    reason = connectionFailureReason(),
                    message = error.message ?: "Plex route resolution failed",
                    cause = error,
                )
            }

            if (snapshot.serverId != serverId) {
                return PlexRequestContextResult.Failure(
                    PlexRequestFailureReason.SERVER_MISMATCH,
                    "Connection manager returned a different server identity",
                )
            }

            val credential = PlexCredential.from(server.accessToken ?: accountSession.credential)
                ?: return PlexRequestContextResult.Failure(
                    PlexRequestFailureReason.CREDENTIAL_UNAVAILABLE,
                    "No credential is available for server $serverId",
                )

            return PlexRequestContextResult.Success(
                PlexRequestContext(
                    accountId = accountSession.state.value.accountId
                        ?: return PlexRequestContextResult.Failure(
                            PlexRequestFailureReason.NO_AUTHENTICATED_ACCOUNT,
                            "Authenticated account has no stable identity",
                        ),
                    serverId = serverId,
                    route = PlexConnectionRoute.from(snapshot),
                    credential = credential,
                    libraryId = libraryId,
                ),
            )
        }

        private fun connectionFailureReason(): PlexRequestFailureReason =
            when {
                !accountSession.state.value.isAuthenticated -> PlexRequestFailureReason.NO_AUTHENTICATED_ACCOUNT
                connectionManager.state.value is PlexConnectionState.Offline -> PlexRequestFailureReason.OFFLINE
                connectionManager.state.value is PlexConnectionState.ServerUnavailable ->
                    PlexRequestFailureReason.SERVER_UNAVAILABLE
                else -> PlexRequestFailureReason.CONNECTION_FAILED
            }
    }
