package local.oss.chronicle.architecture

import android.net.Uri
import kotlinx.coroutines.flow.StateFlow
import local.oss.chronicle.data.model.Audiobook
import local.oss.chronicle.data.model.MediaItemTrack
import local.oss.chronicle.data.model.ServerConnection
import local.oss.chronicle.data.sources.plex.CachedFileLocator
import local.oss.chronicle.data.sources.plex.PlexMediaService
import local.oss.chronicle.data.sources.plex.model.PlexUser
import local.oss.chronicle.features.player.LocalPlaybackPlan
import local.oss.chronicle.features.player.NowPlayingState
import local.oss.chronicle.features.player.PlaybackSourcePlan
import local.oss.chronicle.features.player.PlaybackState
import local.oss.chronicle.util.NetworkState
import java.io.File

/**
 * Architecture migration contracts. Account/session, server ownership, and connection authority
 * are implemented incrementally; compatibility projections remain until later caller migrations.
 *
 * These interfaces intentionally use existing Chronicle models where they are still the safest
 * compatibility shape, so callers can migrate incrementally without introducing duplicate domain
 * models.
 */

data class PlexAccountSessionState(
    val accountId: String? = null,
    val userId: String? = null,
    val displayName: String? = null,
    val isAuthenticated: Boolean = false,
)

interface PlexAccountSession {
    val state: StateFlow<PlexAccountSessionState>

    /** Credential access is restricted to data-layer consumers; UI must not receive this value. */
    val credential: String?

    fun setCredential(token: String)

    fun setUser(user: PlexUser)

    suspend fun signOut()
}

interface ConnectivityStateOwner {
    val networkState: StateFlow<NetworkState>
    val currentState: NetworkState
    val isConnected: Boolean
}

data class PlexConnectionCandidate(
    val uri: String,
    val protocol: String,
    val local: Boolean,
    val relay: Boolean,
    val address: String,
    val port: Int,
    val iPv6: Boolean,
)

data class PlexServerIdentity(
    val serverId: String,
    val name: String,
    val owned: Boolean = true,
    val accessToken: String? = null,
    val candidates: List<PlexConnectionCandidate> = emptyList(),
    val candidatesLoaded: Boolean = false,
)

interface PlexServerRepository {
    val servers: StateFlow<List<PlexServerIdentity>>
    val selectedServer: StateFlow<PlexServerIdentity?>

    suspend fun refreshServers(): Result<List<PlexServerIdentity>>

    fun select(server: PlexServerIdentity): Result<Unit>

    fun select(serverId: String): Result<Unit>

    /** Returns identity metadata without discovery, probing, or mutation. */
    fun find(serverId: String): PlexServerIdentity? =
        servers.value.firstOrNull { it.serverId == serverId }

    /** Adds or refreshes a server snapshot obtained by a library/account sync. */
    fun upsert(server: PlexServerIdentity): Result<Unit>
}

enum class PlexConnectionRequestReason {
    STARTUP,
    SERVER_DISCOVERY,
    NETWORK_CHANGE,
    USER_REQUEST,
    USER_RETRY,
    REMOTE_PLAYBACK,
    PLAYBACK_SESSION,
    PROGRESS_SYNC,
    LIBRARY_SYNC,
    BACKGROUND_VALIDATION,
    ARTWORK,
    DOWNLOAD_ACQUISITION,
}

enum class PlexCandidateAvailability {
    SERVER_UNKNOWN,
    CANDIDATES_NOT_LOADED,
    CANDIDATES_AVAILABLE,
    NO_VALID_CANDIDATES,
    AUTHENTICATION_UNAVAILABLE,
    OFFLINE,
}

data class PlexConnectionSnapshot(
    val serverId: String,
    val libraryId: String?,
    val serverUrl: String,
    val candidateType: String,
    val checkedAtMs: Long,
    val protocol: String = "",
    val candidateAvailability: PlexCandidateAvailability = PlexCandidateAvailability.CANDIDATES_AVAILABLE,
    val authToken: String? = null,
)

/** A route selected and proven by [PlexConnectionManager], without credentials. */
data class PlexConnectionRoute(
    val serverId: String,
    val uri: String,
    val candidateType: String,
    val protocol: String,
    val checkedAtMs: Long,
) {
    companion object {
        fun from(snapshot: PlexConnectionSnapshot): PlexConnectionRoute =
            PlexConnectionRoute(
                serverId = snapshot.serverId,
                uri = snapshot.serverUrl,
                candidateType = snapshot.candidateType,
                protocol = snapshot.protocol,
                checkedAtMs = snapshot.checkedAtMs,
            )
    }
}

/** Opaque request credential. The secret never appears in its debug representation. */
class PlexCredential private constructor(
    private val secret: String,
) {
    internal fun value(): String = secret

    override fun toString(): String = "<redacted>"

    override fun equals(other: Any?): Boolean = other is PlexCredential && secret == other.secret

    override fun hashCode(): Int = secret.hashCode()

    companion object {
        fun from(raw: String?): PlexCredential? = raw?.takeIf { it.isNotBlank() }?.let(::PlexCredential)
    }
}

/** Immutable account/server/route scope for one Plex API operation. */
data class PlexRequestContext(
    val accountId: String,
    val serverId: String,
    val route: PlexConnectionRoute,
    val credential: PlexCredential,
    val libraryId: String? = null,
) {
    init {
        require(accountId.isNotBlank()) { "accountId must not be blank" }
        require(serverId.isNotBlank()) { "serverId must not be blank" }
        require(route.serverId == serverId) { "route server identity does not match request context" }
    }

    override fun toString(): String =
        "PlexRequestContext(accountId=$accountId, serverId=$serverId, " +
            "route=${route.uri}, credential=<redacted>)"
}

enum class PlexRequestFailureReason {
    OFFLINE,
    NO_AUTHENTICATED_ACCOUNT,
    SERVER_UNAVAILABLE,
    CONNECTION_FAILED,
    CREDENTIAL_UNAVAILABLE,
    SERVER_MISMATCH,
}

sealed interface PlexRequestContextResult {
    data class Success(val context: PlexRequestContext) : PlexRequestContextResult

    data class Failure(
        val reason: PlexRequestFailureReason,
        val message: String,
        val cause: Throwable? = null,
    ) : PlexRequestContextResult
}

interface PlexRequestContextProvider {
    /** Active account identity used to authorize library-scoped operations. */
    val activeAccountId: String?
        get() = null

    suspend fun getContext(
        serverId: String,
        libraryId: String? = null,
        reason: PlexConnectionRequestReason = PlexConnectionRequestReason.USER_REQUEST,
    ): PlexRequestContextResult
}

sealed interface PlexConnectionState {
    data object Offline : PlexConnectionState

    data object ServerUnavailable : PlexConnectionState

    data object Connecting : PlexConnectionState

    data class Connected(
        val connection: PlexConnectionSnapshot,
    ) : PlexConnectionState

    data class Failed(
        val reason: String,
    ) : PlexConnectionState
}

interface PlexConnectionManager {
    val state: StateFlow<PlexConnectionState>

    suspend fun connect(reason: PlexConnectionRequestReason): Result<PlexConnectionSnapshot>

    suspend fun connectForCandidates(
        serverId: String?,
        candidates: List<local.oss.chronicle.data.sources.plex.model.Connection>,
        accessToken: String,
        reason: PlexConnectionRequestReason,
    ): Result<PlexConnectionSnapshot>

    suspend fun resolve(
        libraryId: String,
        reason: PlexConnectionRequestReason,
    ): Result<PlexConnectionSnapshot>

    suspend fun hasUsableRoute(libraryId: String): Boolean

    /** Read-only in-memory route check used by opportunistic consumers such as artwork. */
    fun hasCachedRoute(libraryId: String): Boolean = false

    /**
     * Records evidence from a successful authenticated Plex API request. This is deliberately
     * separate from route resolution: a cached route is not proof that the server is reachable,
     * while a successful request is.
     */
    fun recordLiveRequestSuccess(
        serverId: String,
        libraryId: String?,
        serverUrl: String,
        candidateType: String = "LIVE_REQUEST",
        checkedAtMs: Long = System.currentTimeMillis(),
    ) = Unit

    /** Moves the authoritative state to offline when Android loses network capability. */
    fun markNetworkUnavailable() = Unit

    fun invalidate(
        libraryId: String? = null,
        reason: String = "EXPLICIT",
    )
}

interface PlexApiClientFactory {
    fun create(context: PlexRequestContext): PlexMediaService
}

interface PlexPlaybackResolver {
    suspend fun resolveStreamingUrl(
        track: MediaItemTrack,
        forceRefresh: Boolean = false,
    ): String?
}

interface PlexArtworkRepository {
    suspend fun makeThumbUri(
        part: String,
        libraryId: String,
    ): Uri?
}

data class PlexProgressRequest(
    val connection: ServerConnection,
    val track: MediaItemTrack,
    val book: Audiobook,
    val tracks: List<MediaItemTrack>,
    val trackProgressMs: Long,
    val bookProgressMs: Long,
    val playbackState: String,
)

interface PlexProgressRepository {
    suspend fun report(request: PlexProgressRequest)
}

interface LibraryRepositoryContract {
    suspend fun refresh(libraryId: String? = null)
}

interface DownloadRepository {
    fun request(bookId: String, bookTitle: String)

    fun cancel(bookId: String)

    suspend fun reconcile()
}

interface DownloadedMediaLocatorContract {
    fun locate(track: MediaItemTrack): CachedFileLocator.Inspection

    fun persistCompleted(track: MediaItemTrack, file: File): Boolean

    fun delete(track: MediaItemTrack): Boolean
}

sealed interface PlaybackCommand {
    data class PlayBook(
        val bookId: String,
        val startTrackId: String? = null,
        val startPositionMs: Long? = null,
    ) : PlaybackCommand

    data object Pause : PlaybackCommand

    data object Resume : PlaybackCommand

    data class Seek(
        val positionMs: Long,
    ) : PlaybackCommand
}

interface PlaybackCommandGateway {
    fun submit(command: PlaybackCommand): Boolean
}

interface PlaybackEngine {
    suspend fun execute(command: PlaybackCommand)
}

interface PlaybackStateStore {
    val state: StateFlow<PlaybackState>
    val nowPlaying: StateFlow<NowPlayingState?>
    val currentState: PlaybackState
}

interface PlaybackSourcePlannerContract {
    suspend fun planLocalSources(
        tracks: List<MediaItemTrack>,
        preferredTrackId: String? = null,
    ): LocalPlaybackPlan

    suspend fun completePlan(
        requestId: Long,
        bookId: String,
        localPlan: LocalPlaybackPlan,
        networkAvailable: Boolean = true,
        remoteUrlProvider: suspend (MediaItemTrack) -> String,
    ): PlaybackSourcePlan
}
