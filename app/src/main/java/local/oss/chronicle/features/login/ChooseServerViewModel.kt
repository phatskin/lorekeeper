package local.oss.chronicle.features.login

import androidx.lifecycle.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import local.oss.chronicle.architecture.PlexServerRepository
import local.oss.chronicle.data.model.LoadingStatus
import local.oss.chronicle.data.model.ServerModel
import local.oss.chronicle.data.sources.plex.PlexLoginRepo
import local.oss.chronicle.data.sources.plex.OnboardingDiagnostics
import local.oss.chronicle.data.sources.plex.PlexServerRepositoryImpl
import local.oss.chronicle.util.Event
import local.oss.chronicle.util.postEvent
import timber.log.Timber
import javax.inject.Inject

class ChooseServerViewModel
    @Inject
    constructor(
        private val plexServerRepository: PlexServerRepository,
        private val plexLoginRepo: PlexLoginRepo,
    ) : ViewModel() {
        class Factory
            @Inject
            constructor(
                private val plexServerRepository: PlexServerRepository,
                private val plexLoginRepo: PlexLoginRepo,
            ) : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    if (modelClass.isAssignableFrom(ChooseServerViewModel::class.java)) {
                        return ChooseServerViewModel(plexServerRepository, plexLoginRepo) as T
                    }
                    throw IllegalArgumentException("Unknown ViewHolder class")
                }
            }

        private val _userMessage = MutableLiveData<Event<String>>()
        val userMessage: LiveData<Event<String>>
            get() = _userMessage

        private var _servers = MutableLiveData(emptyList<ServerModel>())
        val servers: LiveData<List<ServerModel>>
            get() = _servers

        private var _loadingStatus = MutableLiveData(LoadingStatus.LOADING)
        val loadingStatus: LiveData<LoadingStatus>
            get() = _loadingStatus

        init {
            viewModelScope.launch {
                plexServerRepository.servers.collect { identities ->
                    _servers.postValue(identities.map { it.toServerModel() })
                }
            }
            loadServers()
        }

        private fun loadServers() {
            viewModelScope.launch {
                try {
                    _loadingStatus.value = LoadingStatus.LOADING
                    OnboardingDiagnostics.serverDiscoveryStart()
                    val servers = plexServerRepository.refreshServers().getOrThrow().map { it.toServerModel() }

                    _servers.value = servers
                    _loadingStatus.value = if (servers.isEmpty()) LoadingStatus.EMPTY else LoadingStatus.DONE
                    OnboardingDiagnostics.serverDiscoveryResult(servers.size)
                    OnboardingDiagnostics.serverState(
                        if (servers.isEmpty()) "EMPTY" else "CONTENT",
                        count = servers.size,
                    )
                } catch (e: Throwable) {
                    Timber.w("Failed to load servers: ${e::class.simpleName}")
                    _userMessage.postEvent("Failed to load servers")
                    OnboardingDiagnostics.serverState("ERROR", reason = e::class.simpleName ?: "UNKNOWN")
                    _loadingStatus.value = LoadingStatus.ERROR
                }
            }
        }

        fun refresh() {
            loadServers()
        }

        fun chooseServer(serverModel: ServerModel) {
            plexServerRepository.select(PlexServerRepositoryImpl.toIdentity(serverModel))
            plexLoginRepo.chooseServer(serverModel)
        }

        private fun local.oss.chronicle.architecture.PlexServerIdentity.toServerModel(): ServerModel =
            ServerModel(
                name = name,
                connections = candidates.map {
                    local.oss.chronicle.data.sources.plex.model.Connection(
                        uri = it.uri,
                        local = it.local,
                        relay = it.relay,
                        protocol = it.protocol,
                        address = it.address,
                        port = it.port,
                        iPv6 = it.iPv6,
                    )
                },
                serverId = serverId,
                accessToken = accessToken.orEmpty(),
                owned = owned,
            )
    }
