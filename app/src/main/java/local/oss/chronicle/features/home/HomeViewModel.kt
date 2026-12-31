package local.oss.chronicle.features.home

import android.content.SharedPreferences
import androidx.lifecycle.*
import kotlinx.coroutines.launch
import local.oss.chronicle.application.Injector
import local.oss.chronicle.application.MainActivityViewModel
import local.oss.chronicle.data.local.IBookRepository
import local.oss.chronicle.data.local.LibrarySyncRepository
import local.oss.chronicle.data.local.PrefsRepo
import local.oss.chronicle.data.local.ContinueListeningDismissalStore
import local.oss.chronicle.data.model.Audiobook
import local.oss.chronicle.data.sources.plex.PlexConfig
import local.oss.chronicle.data.sources.plex.ICachedFileManager
import local.oss.chronicle.data.sources.plex.PlexMediaService
import local.oss.chronicle.architecture.PlexConnectionRequestReason
import local.oss.chronicle.R
import local.oss.chronicle.features.download.DownloadState
import local.oss.chronicle.features.download.DownloadMenuAction
import local.oss.chronicle.features.download.DownloadMenuActionProjection
import local.oss.chronicle.features.download.DownloadMenuActionExecutor
import local.oss.chronicle.util.DoubleLiveData
import local.oss.chronicle.util.Event
import local.oss.chronicle.util.observeOnce
import local.oss.chronicle.util.postEvent
import timber.log.Timber
import javax.inject.Inject

class HomeViewModel(
    private val plexConfig: PlexConfig,
    private val bookRepository: IBookRepository,
    private val librarySyncRepository: LibrarySyncRepository,
    private val prefsRepo: PrefsRepo,
    private val continueListeningDismissalStore: ContinueListeningDismissalStore? = null,
    private val cachedFileManager: ICachedFileManager? = null,
    private val plexMediaService: PlexMediaService? = null,
) : ViewModel() {
    @Suppress("UNCHECKED_CAST")
    class Factory
        @Inject
        constructor(
            private val plexConfig: PlexConfig,
            private val bookRepository: IBookRepository,
            private val librarySyncRepository: LibrarySyncRepository,
            private val prefsRepo: PrefsRepo,
            private val continueListeningDismissalStore: ContinueListeningDismissalStore,
            private val cachedFileManager: ICachedFileManager,
            private val plexMediaService: PlexMediaService,
        ) : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                if (modelClass.isAssignableFrom(HomeViewModel::class.java)) {
                    return HomeViewModel(
                        plexConfig,
                        bookRepository,
                        librarySyncRepository,
                        prefsRepo,
                        continueListeningDismissalStore,
                        cachedFileManager,
                        plexMediaService,
                    ) as T
                } else {
                    throw IllegalArgumentException(
                        "Cannot instantiate $modelClass from HomeViewModel.Factory",
                    )
                }
            }
        }

    private var _offlineMode = MutableLiveData(prefsRepo.offlineMode)
    val offlineMode: LiveData<Boolean>
        get() = _offlineMode

    private val continueListeningRevision = MutableLiveData(0L)

    val recentlyListened: LiveData<List<Audiobook>> = MediatorLiveData<List<Audiobook>>().apply {
        var recents: List<Audiobook> = emptyList()
        var offline = false
        fun publish() {
            val dismissed = continueListeningDismissalStore?.dismissedBookIds().orEmpty()
            value = HomePresentation.continueListeningBooks(recents, dismissed, offline)
            Timber.i("Recently listened: ${value?.size ?: 0} books")
        }
        addSource(bookRepository.getRecentlyListened()) {
            recents = it.orEmpty()
            publish()
        }
        addSource(_offlineMode) {
            offline = it == true
            publish()
        }
        addSource(continueListeningRevision) { publish() }
    }

    val isRefreshing = librarySyncRepository.isRefreshing

    private var _messageForUser = MutableLiveData<Event<String>>()
    val messageForUser: LiveData<Event<String>>
        get() = _messageForUser

    var recentlyAdded: DoubleLiveData<List<Audiobook>, Boolean, List<Audiobook>> =
        DoubleLiveData(bookRepository.getRecentlyAdded(), _offlineMode) { recents, offline ->
            /** We only want books which have actually been listened to! */
            if (offline == true) {
                return@DoubleLiveData recents?.filter { book -> book.isCached } ?: emptyList()
            } else {
                return@DoubleLiveData recents ?: emptyList()
            }
        }

    val downloaded: LiveData<List<Audiobook>> = bookRepository.getCachedAudiobooks()

    /** The canonical download projection, exposed read-only for Home presentation. */
    val downloadStates: LiveData<Map<String, DownloadState>> =
        cachedFileManager?.downloadStates?.asLiveData() ?: MutableLiveData(emptyMap())

    /** Active books are resolved from Room and filtered by canonical download state. */
    val activeDownloads: LiveData<List<Audiobook>> = buildActiveDownloads()

    private fun buildActiveDownloads(): LiveData<List<Audiobook>> {
        if (cachedFileManager == null) return MutableLiveData(emptyList())
        val sourceBooks = bookRepository.getAllBooks()
        val result = MediatorLiveData<List<Audiobook>>()
        var books: List<Audiobook> = emptyList()
        var states: Map<String, DownloadState> = emptyMap()
        fun update() {
            result.value = HomePresentation.activeBooks(books, states)
        }
        result.addSource(sourceBooks) {
            books = it ?: emptyList()
            update()
        }
        result.addSource(downloadStates) {
            states = it ?: emptyMap()
            update()
        }
        return result
    }

    private var _isSearchActive = MutableLiveData<Boolean>()
    val isSearchActive: LiveData<Boolean>
        get() = _isSearchActive

    private var _searchResults = MutableLiveData<List<Audiobook>>()
    val searchResults: LiveData<List<Audiobook>>
        get() = _searchResults

    private val offlineModeListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                PrefsRepo.KEY_OFFLINE_MODE -> _offlineMode.postValue(prefsRepo.offlineMode)
                else -> { // Do nothing
                }
            }
        }

    private val continueListeningDismissalListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == ContinueListeningDismissalStore.KEY_DISMISSED_BOOK_IDS) {
                continueListeningRevision.postValue(System.nanoTime())
            }
        }

    private val serverConnectionObserver =
        Observer<Boolean> { isConnectedToServer ->
            if (isConnectedToServer) {
                viewModelScope.launch(Injector.get().unhandledExceptionHandler()) {
                    val millisSinceLastRefresh =
                        System.currentTimeMillis() - prefsRepo.lastRefreshTimeStamp
                    val minutesSinceLastRefresh = millisSinceLastRefresh / 1000 / 60
                    val bookCount = bookRepository.getBookCount()
                    val shouldRefresh =
                        minutesSinceLastRefresh > prefsRepo.refreshRateMinutes || bookCount == 0
                    Timber.i(
                        "$minutesSinceLastRefresh minutes since last libraryrefresh,${prefsRepo.refreshRateMinutes} needed",
                    )
                    if (shouldRefresh) {
                        refreshData()
                    }
                }
            }
        }

    init {
        Timber.i("HomeViewModel init")
        if (plexConfig.isConnected.value == true) {
            // if already connected, call it just once
            serverConnectionObserver.onChanged(true)
        }
        plexConfig.isConnected.observeForever(serverConnectionObserver)
        prefsRepo.registerPrefsListener(offlineModeListener)
        continueListeningDismissalStore?.registerListener(continueListeningDismissalListener)
    }

    override fun onCleared() {
        plexConfig.isConnected.removeObserver(serverConnectionObserver)
        prefsRepo.unregisterPrefsListener(offlineModeListener)
        continueListeningDismissalStore?.unregisterListener(continueListeningDismissalListener)
        super.onCleared()
    }

    fun removeFromContinueListening(bookId: String) {
        continueListeningDismissalStore?.dismiss(bookId)
        continueListeningRevision.postValue(System.nanoTime())
    }

    fun downloadMenuAction(bookId: String): DownloadMenuAction? =
        DownloadMenuActionProjection.forState(downloadStates.value?.get(bookId))

    fun performDownloadMenuAction(
        audiobook: Audiobook,
        action: DownloadMenuAction,
    ) {
        val manager = cachedFileManager ?: return
        if (action == DownloadMenuAction.REMOVE_DOWNLOAD) {
            removeDownload(audiobook.id)
        } else {
            DownloadMenuActionExecutor.execute(manager, audiobook, action)
        }
    }

    fun removeDownload(bookId: String) {
        val manager = cachedFileManager ?: return
        viewModelScope.launch(Injector.get().unhandledExceptionHandler()) {
            try {
                manager.deleteCachedBook(bookId)
                _messageForUser.postEvent(
                    Injector.get().applicationContext().getString(R.string.download_removed),
                )
            } catch (error: Throwable) {
                Timber.e(error, "[Download] REMOVE_FAILED book=${bookId.substringAfterLast(':')}")
                _messageForUser.postEvent(
                    Injector.get().applicationContext().getString(R.string.download_remove_failed),
                )
            }
        }
    }

    fun setSearchActive(isSearchActive: Boolean) {
        _isSearchActive.postValue(isSearchActive)
    }

    fun disableOfflineMode() {
        prefsRepo.offlineMode = false
    }

    /** Searches for books which match the provided text */
    fun search(query: String) {
        if (query.isEmpty()) {
            _searchResults.postValue(emptyList())
        } else {
            bookRepository.search(query).observeOnce {
                _searchResults.postValue(it)
            }
        }
    }

    /**
     * Pull most recent data from server and update repositories.
     *
     * Update book info for fields where child tracks serve as source of truth, like how
     * [Audiobook.duration] serves as a delegate for [List<MediaItemTrack>.getDuration()]
     *
     * TODO: migrate to [MainActivityViewModel] so code isn't duplicated b/w [HomeViewModel] and
     * [LibraryViewModel]
     */
    fun refreshData() {
        librarySyncRepository.refreshLibrary()
    }

    @OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)
    fun retryConnection() {
        val service = plexMediaService
        if (service == null) {
            Timber.w("[UI_RECONNECT_TAP] unavailable reason=MEDIA_SERVICE_MISSING")
            _messageForUser.postEvent(Injector.get().applicationContext().getString(R.string.failed_to_connect_to_server))
            return
        }
        Timber.i("[UI_RECONNECT_TAP] reason=USER_RETRY")
        viewModelScope.launch(Injector.get().unhandledExceptionHandler()) {
            plexConfig.connectToServerWithRetryAndState(service, PlexConnectionRequestReason.USER_RETRY)
            val ready = plexConfig.awaitConnectionReady(12_000L)
            if (ready) {
                Timber.i("[CONNECTION_ATTEMPT_COMPLETED] reason=USER_RETRY")
                refreshData()
            } else {
                val terminalReason = if (plexConfig.connectionState.value == PlexConfig.ConnectionState.CONNECTING) {
                    "TIMEOUT"
                } else {
                    "FAILED"
                }
                Timber.w("[CONNECTION_ATTEMPT_FAILED] reason=USER_RETRY outcome=$terminalReason")
                _messageForUser.postEvent(Injector.get().applicationContext().getString(R.string.failed_to_connect_to_server))
            }
        }
    }
}
