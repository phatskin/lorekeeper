package local.oss.chronicle.data.sources.plex

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import local.oss.chronicle.architecture.PlexAccountSession
import local.oss.chronicle.architecture.PlexConnectionCandidate
import local.oss.chronicle.architecture.PlexServerIdentity
import local.oss.chronicle.architecture.PlexServerRepository
import local.oss.chronicle.data.model.ServerModel
import local.oss.chronicle.data.sources.plex.model.Connection
import local.oss.chronicle.data.sources.plex.model.PlexServer
import java.net.URI
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Owns Plex server identity, discovery results, candidate metadata, and selected-server
 * persistence. It deliberately does not probe or choose a currently usable connection.
 */
@Singleton
class PlexServerRepositoryImpl
    @Inject
    constructor(
        private val plexLoginService: PlexLoginService,
        private val plexPrefsRepo: PlexPrefsRepo,
        private val accountSession: PlexAccountSession,
    ) : PlexServerRepository {
        private val _servers = MutableStateFlow(initialServers())
        private val _selectedServer = MutableStateFlow(initialSelectedServer())

        override val servers: StateFlow<List<PlexServerIdentity>> = _servers.asStateFlow()
        override val selectedServer: StateFlow<PlexServerIdentity?> = _selectedServer.asStateFlow()

        override suspend fun refreshServers(): Result<List<PlexServerIdentity>> =
            runCatching {
                check(accountSession.credential != null) { "NOT_AUTHENTICATED" }
                val discovered =
                    plexLoginService.resources()
                        .filter { it.provides.split(',').any { value -> value.trim() == "server" } }
                        .map(::toIdentity)
                        .distinctBy { it.serverId }
                _servers.value = discovered

                val current = _selectedServer.value
                if (current != null) {
                    discovered.firstOrNull { it.serverId == current.serverId }?.let { refreshed ->
                        persistSelected(refreshed)
                        _selectedServer.value = refreshed
                    }
                }
                discovered
            }

        override fun select(server: PlexServerIdentity): Result<Unit> =
            runCatching {
                check(accountSession.state.value.isAuthenticated) { "NOT_AUTHENTICATED" }
                check(server.serverId.isNotBlank()) { "SERVER_METADATA_INVALID" }
                persistSelected(server)
                _selectedServer.value = server
                if (_servers.value.none { it.serverId == server.serverId }) {
                    _servers.value = (_servers.value + server).distinctBy { it.serverId }
                }
            }

        override fun select(serverId: String): Result<Unit> =
            _servers.value.firstOrNull { it.serverId == serverId }
                ?.let(::select)
                ?: Result.failure(IllegalArgumentException("SELECTED_SERVER_MISSING"))

        override fun upsert(server: PlexServerIdentity): Result<Unit> =
            runCatching {
                check(server.serverId.isNotBlank()) { "SERVER_METADATA_INVALID" }
                _servers.value = (_servers.value.filterNot { it.serverId == server.serverId } + server)
                if (_selectedServer.value?.serverId == server.serverId) {
                    persistSelected(server)
                    _selectedServer.value = server
                }
            }

        private fun persistSelected(server: PlexServerIdentity) {
            plexPrefsRepo.server = toServerModel(server)
            plexPrefsRepo.serverAccountId = accountSession.state.value.accountId
        }

        private fun initialServers(): List<PlexServerIdentity> =
            initialSelectedServer()?.let(::listOf).orEmpty()

        private fun initialSelectedServer(): PlexServerIdentity? {
            val server = plexPrefsRepo.server ?: return null
            val storedAccount = plexPrefsRepo.serverAccountId
            val currentAccount = accountSession.state.value.accountId
            if (storedAccount != null && currentAccount != null && storedAccount != currentAccount) {
                return null
            }
            return toIdentity(server)
        }

        companion object {
            fun toIdentity(server: PlexServer): PlexServerIdentity =
                PlexServerIdentity(
                    serverId = server.clientIdentifier,
                    name = server.name,
                    owned = server.owned,
                    accessToken = server.accessToken,
                    candidates = server.connections.map(::toCandidate),
                    candidatesLoaded = true,
                )

            fun toIdentity(server: ServerModel): PlexServerIdentity =
                PlexServerIdentity(
                    serverId = server.serverId,
                    name = server.name,
                    owned = server.owned,
                    accessToken = server.accessToken.takeIf { it.isNotEmpty() },
                    candidates = server.connections.map(::toCandidate),
                    candidatesLoaded = server.connections.isNotEmpty(),
                )

            fun toCandidate(connection: Connection): PlexConnectionCandidate {
                val uri = runCatching { URI(connection.uri) }.getOrNull()
                return PlexConnectionCandidate(
                    uri = connection.uri,
                    protocol = connection.protocol.ifEmpty { uri?.scheme.orEmpty() },
                    local = connection.local,
                    relay = connection.relay,
                    address = connection.address.ifEmpty { uri?.host.orEmpty() },
                    port = if (connection.port != 0) connection.port else uri?.port ?: 0,
                    iPv6 = connection.iPv6,
                )
            }

            fun toServerModel(server: PlexServerIdentity): ServerModel =
                ServerModel(
                    name = server.name,
                    connections = server.candidates.map(::toConnection),
                    serverId = server.serverId,
                    accessToken = server.accessToken.orEmpty(),
                    owned = server.owned,
                )

            fun PlexServerIdentity.toConnectionList(): List<Connection> = candidates.map(::toConnection)

            private fun toConnection(candidate: PlexConnectionCandidate): Connection =
                Connection(
                    uri = candidate.uri,
                    local = candidate.local,
                    relay = candidate.relay,
                    protocol = candidate.protocol,
                    address = candidate.address,
                    port = candidate.port,
                    iPv6 = candidate.iPv6,
                )
        }
    }
