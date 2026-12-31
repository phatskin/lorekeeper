package local.oss.chronicle.data.sources.plex

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import local.oss.chronicle.architecture.PlexAccountSession
import local.oss.chronicle.architecture.PlexAccountSessionState
import local.oss.chronicle.data.sources.plex.model.PlexUser
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Authoritative account/session projection for the active Plex account.
 *
 * The existing [PlexPrefsRepo] remains the persistence compatibility bridge. This class owns the
 * in-process observable state and is the only new boundary through which login code mutates the
 * active account session. Credentials are intentionally available only to data-layer consumers.
 */
@Singleton
class PlexAccountSessionRepository
    @Inject
    constructor(
        private val plexPrefsRepo: PlexPrefsRepo,
    ) : PlexAccountSession {
        private val _state = MutableStateFlow(loadState())

        override val state: StateFlow<PlexAccountSessionState> = _state.asStateFlow()

        override val credential: String?
            get() = plexPrefsRepo.accountAuthToken.takeIf { it.isNotEmpty() }

        override fun setCredential(token: String) {
            plexPrefsRepo.accountAuthToken = token
            publishState()
        }

        override fun setUser(user: PlexUser) {
            plexPrefsRepo.user = user
            publishState()
        }

        override suspend fun signOut() {
            plexPrefsRepo.clear()
            _state.value = PlexAccountSessionState()
        }

        /** Refreshes the projection after a legacy compatibility caller mutates preferences. */
        fun reload() {
            publishState()
        }

        private fun publishState() {
            _state.value = loadState()
        }

        private fun loadState(): PlexAccountSessionState {
            val user = plexPrefsRepo.user
            val token = plexPrefsRepo.accountAuthToken
            return PlexAccountSessionState(
                accountId = user?.uuid?.takeIf { it.isNotEmpty() }?.let { "plex:account:$it" },
                userId = user?.uuid?.takeIf { it.isNotEmpty() },
                displayName = user?.username ?: user?.title,
                isAuthenticated = token.isNotEmpty(),
            )
        }
    }
