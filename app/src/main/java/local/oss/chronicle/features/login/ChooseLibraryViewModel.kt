package local.oss.chronicle.features.login

import androidx.lifecycle.*
import androidx.lifecycle.Observer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.launch
import local.oss.chronicle.data.model.LoadingStatus
import local.oss.chronicle.data.model.PlexLibrary
import local.oss.chronicle.data.sources.plex.PlexConfig
import local.oss.chronicle.data.sources.plex.OnboardingDiagnostics
import local.oss.chronicle.data.sources.plex.PlexPrefsRepo
import local.oss.chronicle.data.sources.plex.ScopedPlexServiceFactory
import local.oss.chronicle.features.feedback.FeedbackDiagnosticsRegistry
import local.oss.chronicle.architecture.PlexConnectionRequestReason
import local.oss.chronicle.architecture.PlexRequestContextProvider
import local.oss.chronicle.architecture.PlexRequestContextResult
import local.oss.chronicle.architecture.PlexServerRepository
import local.oss.chronicle.data.sources.plex.model.MediaType.Companion.ARTIST
import local.oss.chronicle.data.sources.plex.model.asLibrary
import local.oss.chronicle.util.DoubleLiveData
import local.oss.chronicle.util.Event
import local.oss.chronicle.util.postEvent
import timber.log.Timber
import javax.inject.Inject

@OptIn(InternalCoroutinesApi::class)
class ChooseLibraryViewModel
    @Inject
    constructor(
        private val plexConfig: PlexConfig,
        private val plexPrefsRepo: PlexPrefsRepo,
        private val requestContextProvider: PlexRequestContextProvider,
        private val scopedPlexServiceFactory: ScopedPlexServiceFactory,
        private val plexServerRepository: PlexServerRepository,
    ) : ViewModel() {
        class Factory
            @Inject
            constructor(
                private val plexConfig: PlexConfig,
                private val plexPrefsRepo: PlexPrefsRepo,
                private val requestContextProvider: PlexRequestContextProvider,
                private val scopedPlexServiceFactory: ScopedPlexServiceFactory,
                private val plexServerRepository: PlexServerRepository,
            ) : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    if (modelClass.isAssignableFrom(ChooseLibraryViewModel::class.java)) {
                        return ChooseLibraryViewModel(
                            plexConfig,
                            plexPrefsRepo,
                            requestContextProvider,
                            scopedPlexServiceFactory,
                            plexServerRepository,
                        ) as T
                    }
                    throw IllegalArgumentException("Unknown ViewHolder class")
                }
            }

        private val _userMessage = MutableLiveData<Event<String>>()
        val userMessage: LiveData<Event<String>>
            get() = _userMessage

        private var _libraries = MutableLiveData<List<PlexLibrary>>(emptyList())
        val libraries: LiveData<List<PlexLibrary>>
            get() = _libraries

        /**
         * LoadingStatus represents the status of the "connected to server" state as well as the
         * "fetched libraries" state
         */
        private var _loadingStatus = MutableLiveData(LoadingStatus.LOADING)
        val loadingStatus: LiveData<LoadingStatus> =
            DoubleLiveData(plexConfig.connectionState, _loadingStatus) { serverConn, loadingConn ->
                when (serverConn) {
                    PlexConfig.ConnectionState.CONNECTING -> LoadingStatus.LOADING
                    PlexConfig.ConnectionState.NOT_CONNECTED -> LoadingStatus.LOADING
                    PlexConfig.ConnectionState.CONNECTED -> loadingConn
                    PlexConfig.ConnectionState.CONNECTION_FAILED -> LoadingStatus.ERROR
                    null -> throw IllegalStateException("Cannot have a null server connection!")
                }
            }

        private val networkObserver =
            Observer<Boolean> { isConnected ->
                if (isConnected) {
                    Timber.i(
                        "Connected to server at ${plexConfig.url}, fetching libraries for " +
                            "server=${plexPrefsRepo.server?.serverId}",
                    )
                    loadLibraries()
                }
            }

        init {
            // chooseViableConnections must be called here because it won't be called in
            // ChronicleApplication if we have just logged in.
            // Use connectToServerWithRetryAndState so WAN/relay connections get retried
            // (important when the user is not on the same LAN as their Plex server).
            plexConfig.connectToServerWithRetryAndState(
                local.oss.chronicle.application.Injector.get().plexMediaService(),
            )
            plexConfig.isConnected.observeForever(networkObserver)
        }

        override fun onCleared() {
            plexConfig.isConnected.removeObserver(networkObserver)
            super.onCleared()
        }

        private fun loadLibraries() {
            viewModelScope.launch {
                try {
                    _loadingStatus.value = LoadingStatus.LOADING
                    OnboardingDiagnostics.libraryDiscoveryStart()
                    val serverId = plexServerRepository.selectedServer.value?.serverId
                        ?: plexPrefsRepo.server?.serverId
                        ?: error("No Plex server is selected")
                    val context = when (val result = requestContextProvider.getContext(
                        serverId = serverId,
                        reason = PlexConnectionRequestReason.SERVER_DISCOVERY,
                    )) {
                        is PlexRequestContextResult.Success -> result.context
                        is PlexRequestContextResult.Failure -> {
                            val message = when (result.reason) {
                                local.oss.chronicle.architecture.PlexRequestFailureReason.NO_AUTHENTICATED_ACCOUNT,
                                -> "Plex authentication is unavailable. Please sign in again."
                                local.oss.chronicle.architecture.PlexRequestFailureReason.OFFLINE,
                                local.oss.chronicle.architecture.PlexRequestFailureReason.SERVER_UNAVAILABLE,
                                local.oss.chronicle.architecture.PlexRequestFailureReason.CONNECTION_FAILED,
                                -> "Plex server is unavailable. Check the connection and retry."
                                local.oss.chronicle.architecture.PlexRequestFailureReason.SERVER_MISMATCH,
                                local.oss.chronicle.architecture.PlexRequestFailureReason.CREDENTIAL_UNAVAILABLE,
                                -> "Plex authentication or server access needs attention."
                            }
                            _loadingStatus.value = LoadingStatus.ERROR
                            _userMessage.postEvent(message)
                            OnboardingDiagnostics.libraryStateError(result.reason.name)
                            FeedbackDiagnosticsRegistry.record(
                                "PLEX_CONNECTION",
                                "LIBRARY_DISCOVERY_FAILED",
                                mapOf("failure_stage" to result.reason.name),
                            )
                            return@launch
                        }
                    }
                    val libraryContainer = scopedPlexServiceFactory.create(context).retrieveLibraries()
                    val allDirectories = libraryContainer.plexMediaContainer.plexDirectories
                    Timber.i(
                        "Server returned ${allDirectories.size} library sections: " +
                            allDirectories.joinToString { "'${it.title}' (type=${it.type})" },
                    )
                    val tempLibraries =
                        allDirectories
                            .filter { it.type == ARTIST.typeString }
                            .map { it.asLibrary() }
                    Timber.i("Libraries fetched from server: ${tempLibraries.size} — $tempLibraries")
                    _libraries.postValue(tempLibraries)
                    _loadingStatus.value = if (tempLibraries.isEmpty()) LoadingStatus.EMPTY else LoadingStatus.DONE
                    if (allDirectories.isEmpty()) {
                        _userMessage.postEvent("Plex returned no accessible libraries")
                        FeedbackDiagnosticsRegistry.record(
                            "PLEX_CONNECTION",
                            "LIBRARY_DISCOVERY_EMPTY",
                            mapOf("state" to "NO_ACCESSIBLE_LIBRARIES", "section_count" to "0"),
                        )
                    } else if (tempLibraries.isEmpty()) {
                        _userMessage.postEvent("Plex is reachable, but no supported audiobook libraries were found")
                        FeedbackDiagnosticsRegistry.record(
                            "PLEX_CONNECTION",
                            "LIBRARY_DISCOVERY_EMPTY",
                            mapOf(
                                "state" to "NO_SUPPORTED_AUDIOBOOK_LIBRARIES",
                                "section_count" to allDirectories.size.toString(),
                            ),
                        )
                    } else {
                        FeedbackDiagnosticsRegistry.record(
                            "PLEX_CONNECTION",
                            "LIBRARY_DISCOVERY_SUCCESS",
                            mapOf(
                                "state" to "SUPPORTED_LIBRARIES",
                                "section_count" to allDirectories.size.toString(),
                                "supported_count" to tempLibraries.size.toString(),
                            ),
                        )
                    }
                    OnboardingDiagnostics.libraryDiscoveryResult(tempLibraries.size)
                } catch (e: Throwable) {
                    if (e is CancellationException) throw e
                    Timber.w("Error loading libraries: ${e::class.simpleName}")
                    val httpStatus = (e as? retrofit2.HttpException)?.code()
                    val message = when (httpStatus) {
                        401 -> "Plex authentication was rejected. Please sign in again."
                        403 -> "Plex denied access to this server or its libraries."
                        else -> "Plex library discovery failed. Check the connection and retry."
                    }
                    _userMessage.postEvent(message)
                    OnboardingDiagnostics.libraryStateError(e::class.simpleName ?: "UNKNOWN")
                    FeedbackDiagnosticsRegistry.record(
                        "PLEX_CONNECTION",
                        "LIBRARY_DISCOVERY_FAILED",
                        mapOf(
                            "failure_stage" to if (httpStatus == null) "REQUEST" else "HTTP",
                            "http_status" to (httpStatus?.toString() ?: "NONE"),
                        ),
                    )
                    _loadingStatus.value = LoadingStatus.ERROR
                }
            }
        }

        fun refresh() {
            plexConfig.isConnected.removeObserver(networkObserver)
            plexConfig.isConnected.observeForever(networkObserver)
        }
    }
