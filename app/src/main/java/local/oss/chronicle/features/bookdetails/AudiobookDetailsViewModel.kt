package local.oss.chronicle.features.bookdetails

import android.media.session.MediaController
import android.content.SharedPreferences
import android.media.session.PlaybackState.*
import android.os.Bundle
import android.support.v4.media.session.PlaybackStateCompat
import android.text.format.DateUtils
import android.view.Gravity
import android.widget.Toast
import androidx.lifecycle.*
import androidx.lifecycle.asLiveData
import com.github.michaelbull.result.Ok
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.combine
import local.oss.chronicle.features.download.DownloadState
import local.oss.chronicle.features.download.DownloadActionProjection
import local.oss.chronicle.features.download.DownloadDiagnostics
import local.oss.chronicle.features.download.DownloadPrimaryAction
import local.oss.chronicle.features.download.DownloadStatus
import local.oss.chronicle.R
import local.oss.chronicle.application.Injector
import local.oss.chronicle.data.local.IBookRepository
import local.oss.chronicle.data.local.ITrackRepository
import local.oss.chronicle.data.local.LibraryRepository
import local.oss.chronicle.data.local.ITrackRepository.Companion.TRACK_NOT_FOUND
import local.oss.chronicle.data.local.PrefsRepo
import local.oss.chronicle.data.local.ContinueListeningDismissalStore
import local.oss.chronicle.data.model.*
import local.oss.chronicle.data.sources.plex.ICachedFileManager
import local.oss.chronicle.data.sources.plex.ICachedFileManager.CacheStatus.*
import local.oss.chronicle.data.sources.plex.PlexConfig
import local.oss.chronicle.data.sources.plex.PlexMediaService
import local.oss.chronicle.data.sources.plex.model.getDuration
import local.oss.chronicle.features.currentlyplaying.CurrentlyPlaying
import local.oss.chronicle.features.player.*
import local.oss.chronicle.features.player.MediaPlayerService.Companion.ACTIVE_TRACK
import local.oss.chronicle.features.player.MediaPlayerService.Companion.EXTRA_ABSOLUTE_TRACK_POSITION
import local.oss.chronicle.features.player.MediaPlayerService.Companion.KEY_SEEK_TO_TRACK_WITH_ID
import local.oss.chronicle.features.player.MediaPlayerService.Companion.KEY_START_TIME_TRACK_OFFSET
import local.oss.chronicle.features.player.MediaPlayerService.Companion.PLEX_STATE_STOPPED
import local.oss.chronicle.features.player.MediaPlayerService.Companion.USE_SAVED_TRACK_PROGRESS
import local.oss.chronicle.util.DoubleLiveData
import local.oss.chronicle.util.Event
import local.oss.chronicle.util.mapAsync
import local.oss.chronicle.util.postEvent
import local.oss.chronicle.views.BottomSheetChooser.*
import local.oss.chronicle.views.BottomSheetChooser.BottomChooserState.Companion.EMPTY_BOTTOM_CHOOSER
import local.oss.chronicle.features.storycompletion.StoryCompletionCalculator
import local.oss.chronicle.features.storycompletion.StoryCompletionMode
import local.oss.chronicle.features.storycompletion.StoryCompletionPointStore
import local.oss.chronicle.features.storycompletion.StoryCompletionPreference
import timber.log.Timber
import javax.inject.Inject

@ExperimentalCoroutinesApi
class AudiobookDetailsViewModel(
    private val bookRepository: IBookRepository,
    private val trackRepository: ITrackRepository,
    private val cachedFileManager: ICachedFileManager,
    // Just the skeleton of an audiobook. Only guaranteed to contain a correct [Audiobook.id], [Audiobook.title]
    private val inputAudiobook: Audiobook,
    private val mediaServiceConnection: MediaServiceConnection,
    private val progressUpdater: ProgressUpdater,
    private val plexConfig: PlexConfig,
    private val prefsRepo: PrefsRepo,
    private val plexMediaService: PlexMediaService,
    private val currentlyPlaying: CurrentlyPlaying,
    private val continueListeningDismissalStore: ContinueListeningDismissalStore? = null,
    private val storyCompletionPreferences: SharedPreferences? = null,
    private val libraryRepository: LibraryRepository? = null,
) : ViewModel() {
    @Suppress("UNCHECKED_CAST")
    class Factory
        @Inject
        constructor(
            private val bookRepository: IBookRepository,
            private val trackRepository: ITrackRepository,
            private val cachedFileManager: ICachedFileManager,
            private val mediaServiceConnection: MediaServiceConnection,
            private val progressUpdater: ProgressUpdater,
            private val plexConfig: PlexConfig,
            private val prefsRepo: PrefsRepo,
            private val plexMediaService: PlexMediaService,
            private val currentlyPlaying: CurrentlyPlaying,
            private val continueListeningDismissalStore: ContinueListeningDismissalStore,
            private val storyCompletionPreferences: SharedPreferences,
            private val libraryRepository: LibraryRepository,
        ) : ViewModelProvider.Factory {
            lateinit var inputAudiobook: Audiobook

            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                check(this::inputAudiobook.isInitialized) { "Input audiobook not provided!" }
                if (modelClass.isAssignableFrom(AudiobookDetailsViewModel::class.java)) {
                    return AudiobookDetailsViewModel(
                        bookRepository,
                        trackRepository,
                        cachedFileManager,
                        inputAudiobook,
                        mediaServiceConnection,
                        progressUpdater,
                        plexConfig,
                        prefsRepo,
                        plexMediaService,
                        currentlyPlaying,
                        continueListeningDismissalStore,
                        storyCompletionPreferences,
                        libraryRepository,
                    ) as T
                } else {
                    throw IllegalStateException("Wrong class provided to ${this.javaClass.name}")
                }
            }
        }

    val audiobook: LiveData<Audiobook?> = bookRepository.getAudiobook(inputAudiobook.id)
    val tracks = trackRepository.getTracksForAudiobook(inputAudiobook.id)

    // Used to cache tracks.asChapterList when tracks changes
    private val tracksAsChaptersCache: LiveData<List<Chapter>> =
        mapAsync(tracks, viewModelScope) {
            it.asChapterList(inputAudiobook.id).normalizeCanonical(trackOrder = it).chapters
        }

    val chapters: DoubleLiveData<Audiobook?, List<Chapter>, List<Chapter>> =
        DoubleLiveData(
            audiobook,
            tracksAsChaptersCache,
        ) { _audiobook: Audiobook?, _tracksAsChapters: List<Chapter>? ->
            Timber.i(
                "Chapter data updated! audiobook chapters: ${_audiobook?.chapters?.size}, tracksAsChapters: ${_tracksAsChapters?.size}",
            )

            val orderedTracks = tracks.value.orEmpty()
            val downloadedByTrack = orderedTracks.associate { it.id to it.cached }
            val audiobookChapters = _audiobook?.chapters.orEmpty()
                .normalizeCanonical(trackOrder = orderedTracks)
                .chapters
                .filterTransitionMarkers()
                .map { chapter ->
                    chapter.copy(downloaded = downloadedByTrack[chapter.trackId] == true)
                }
            val trackChapters = _tracksAsChapters.orEmpty()
                .normalizeCanonical(trackOrder = orderedTracks)
                .chapters
                .map { chapter ->
                    chapter.copy(downloaded = downloadedByTrack[chapter.trackId] == true)
                }

            // Prefer the source with more chapters (real Plex chapters > track fallbacks)
            when {
                audiobookChapters.size >= trackChapters.size -> audiobookChapters
                trackChapters.isNotEmpty() -> trackChapters
                else -> emptyList()
            }
        }

    private val storyCompletionStore = storyCompletionPreferences?.let(::StoryCompletionPointStore)
    private val _storyCompletionPreference = MutableLiveData<StoryCompletionPreference?>(null)
    val storyCompletionPreference: LiveData<StoryCompletionPreference?> = _storyCompletionPreference
    private val storyCompletionBookObserver = Observer<Audiobook?> { book ->
        if (book == null || storyCompletionStore == null) {
            _storyCompletionPreference.value = null
        } else {
            viewModelScope.launch(Dispatchers.IO) {
                val serverId = libraryRepository?.getLibraryById(book.libraryId)?.serverId ?: book.libraryId
                _storyCompletionPreference.postValue(storyCompletionStore.get(book, serverId))
            }
        }
    }

    val storyProgress: LiveData<local.oss.chronicle.features.storycompletion.StoryProgress> =
        storyCompletionPreference.switchMap { preference ->
            chapters.switchMap { chapterList ->
                tracks.map { trackList ->
                    val current = trackList.takeIf { it.isNotEmpty() }?.getActiveTrack()?.let { track ->
                        StoryCompletionCalculator.overallPositionMs(trackList, track.id, track.progress)
                    }
                    StoryCompletionCalculator.calculate(
                        current,
                        trackList,
                        preference,
                        chapterList.orEmpty(),
                        audiobook.value?.let {
                            StoryCompletionCalculator.metadataVersion(it, trackList, chapterList.orEmpty())
                        },
                    )
                }
            }
        }

    val storyCompletionChapters: LiveData<List<Chapter>> = chapters

    val storyProgressLabel: LiveData<String> = storyProgress.map { progress ->
        when {
            progress.storyComplete -> "Story complete"
            progress.percentage != null -> "Story ${progress.percentage}%"
            else -> "Story progress unavailable"
        }
    }

    /** Fetch-backed state projection shared across recreated details screens. */
    val downloadState: LiveData<DownloadState> =
        DoubleLiveData(
            cachedFileManager.downloadStates.asLiveData(),
            audiobook,
        ) { states: Map<String, DownloadState>?, currentBook: Audiobook? ->
            BookDownloadStateProjection.forBook(
                states = states.orEmpty(),
                bookId = inputAudiobook.id,
                bookCached = currentBook?.isCached == true,
            )
        }

    val downloadStateLabel: LiveData<String> = downloadState.map { it.displayLabel }

    val downloadPrimaryAction: LiveData<DownloadPrimaryAction> =
        downloadState.map { state ->
            DownloadActionProjection.forState(state, bookCached = audiobook.value?.isCached == true)
        }

    private var _messageForUser = MutableLiveData<Event<FormattableString>>()
    val messageForUser: LiveData<Event<FormattableString>>
        get() = _messageForUser

    /**
     * Cache status of the current audiobook. Reflects the cache status of [tracks] if they've
     * been loaded, otherwise default to [_manualCacheStatus].
     */
    val cacheStatus =
        DoubleLiveData(
            downloadState,
            audiobook,
        ) { currentDownloadState: DownloadState?, _audiobook: Audiobook? ->
            return@DoubleLiveData when {
                _audiobook?.isCached == true -> CACHED
                DownloadActionProjection.forState(
                    currentDownloadState ?: DownloadState.notDownloaded(inputAudiobook.id),
                ) == DownloadPrimaryAction.CANCEL -> CACHING
                else -> NOT_CACHED
            }
        }

    val cacheIconTint =
        cacheStatus.map { status ->
            return@map when (status) {
                CACHING -> R.attr.lorekeeperPrimaryText // Doesn't matter, we show a spinner over it
                NOT_CACHED -> R.attr.lorekeeperPrimaryText
                CACHED -> R.attr.lorekeeperAccent
                null -> R.attr.lorekeeperPrimaryText
            }
        }

    val cacheIconDrawable: LiveData<Int> =
        downloadPrimaryAction.map { action ->
            return@map when (action) {
                DownloadPrimaryAction.RETRY -> R.drawable.ic_refresh_white
                DownloadPrimaryAction.REMOVE -> R.drawable.ic_cloud_done_white
                DownloadPrimaryAction.START,
                DownloadPrimaryAction.CANCEL,
                DownloadPrimaryAction.NONE,
                -> R.drawable.ic_cloud_download_white
            }
        }

    private val activeBook = currentlyPlaying.book.asLiveData(viewModelScope.coroutineContext)

    /** Whether the book in the current view is also the same on in the [MediaController] */
    private val isBookInViewActive =
        DoubleLiveData<Audiobook, Audiobook?, Boolean>(
            activeBook,
            audiobook,
        ) { activeBook, currentBook ->
            return@DoubleLiveData activeBook?.id == currentBook?.id &&
                activeBook?.id != null
        }

    /** Whether the book in the current view is playing */
    val isBookInViewPlaying =
        DoubleLiveData<Boolean, PlaybackStateCompat, Boolean>(
            isBookInViewActive,
            mediaServiceConnection.playbackState,
        ) { isBookActive, currState ->
            return@DoubleLiveData isBookActive ?: false && currState?.isPlaying ?: false
        }

    val progressString =
        tracks.map { tracks: List<MediaItemTrack> ->
            if (tracks.isEmpty()) {
                return@map "0:00/0:00"
            }
            val progressStr =
                DateUtils.formatElapsedTime(
                    StringBuilder(),
                    tracks.getProgress() / 1000L,
                )
            val durationStr =
                DateUtils.formatElapsedTime(
                    StringBuilder(),
                    tracks.getDuration() / 1000L,
                )
            return@map "$progressStr/$durationStr"
        }

    val progressPercentageString = storyProgress.map { progress ->
        when {
            progress.storyComplete -> "Story complete"
            progress.percentage != null -> "Story ${progress.percentage}%"
            else -> "Story progress unavailable"
        }
    }

    private var _isLoadingTracks = MutableLiveData(false)
    val isLoadingTracks: LiveData<Boolean>
        get() = _isLoadingTracks

    private var _bottomChooserState = MutableLiveData(EMPTY_BOTTOM_CHOOSER)
    val bottomChooserState: LiveData<BottomChooserState>
        get() = _bottomChooserState

    // The maximum number of lines to shown in the info section
    private val lineCountSummaryMinimized = 5
    private val lineCountSummaryMaximized = Int.MAX_VALUE
    private var _summaryLinesShown = MutableLiveData(lineCountSummaryMinimized)
    val summaryLinesShown: LiveData<Int>
        get() = _summaryLinesShown

    val isAudioLoading =
        mediaServiceConnection.playbackState.map { state ->
            if (state.state == PlaybackStateCompat.STATE_ERROR) {
                Timber.i("Playback state: ${state.stateName}, (${state.errorMessage})")
            } else {
                Timber.i("Playback state: ${state.stateName}")
            }
            state.state == STATE_BUFFERING || state.state == STATE_CONNECTING
        }

    val showSummary =
        audiobook.map { book ->
            book?.summary?.isNotEmpty() ?: false
        }

    val isExpanded =
        summaryLinesShown.map { lines ->
            return@map lines == lineCountSummaryMaximized
        }

    val serverConnection = plexConfig.connectionState.map { it }

    val connectionStatusLabel =
        plexConfig.connectionStatus.map { status ->
            when (status) {
                PlexConfig.ConnectionStatus.OFFLINE -> R.string.plex_status_offline
                PlexConfig.ConnectionStatus.NETWORK_AVAILABLE -> R.string.plex_status_network_available
                PlexConfig.ConnectionStatus.CONNECTING -> R.string.plex_status_connecting
                PlexConfig.ConnectionStatus.CONNECTED -> R.string.plex_status_connected
                PlexConfig.ConnectionStatus.CONNECTION_FAILED -> R.string.plex_status_connection_failed
            }
        }

    private var pendingBookPlayJob: Job? = null
    private var pendingBookPlayId: String? = null
    private var mediaDispatchGeneration = 0L
    private val remotePlayTimeoutMillis = 10_000L

    fun onToggleSummaryView() {
        _summaryLinesShown.value =
            if (_summaryLinesShown.value == lineCountSummaryMinimized) lineCountSummaryMaximized else lineCountSummaryMinimized
    }

    @InternalCoroutinesApi
    fun connectToServer() {
        viewModelScope.launch(Dispatchers.IO) {
            plexConfig.connectToServerWithRetryAndState(
                plexMediaService,
                local.oss.chronicle.architecture.PlexConnectionRequestReason.USER_REQUEST,
            )
        }
    }

    private val networkObserver =
        Observer<Boolean> { isConnected ->
            if (isConnected) {
                loadBookDetails(inputAudiobook.id)
            }
        }

    private val cachedChapter =
        DoubleLiveData(
            chapters,
            tracks,
        ) { _chapters: List<Chapter>?, _tracks: List<MediaItemTrack>? ->
            Timber.i(
                "Cached chapters: book=${inputAudiobook.id.substringAfterLast(':')} " +
                    "count=${_chapters?.size ?: 0} downloaded=${_chapters?.count { it.downloaded } ?: 0}",
            )
            Timber.i("Cached progress: ${_tracks?.getProgress()}")

            if (_tracks != null && _chapters != null && _tracks.isNotEmpty()) {
                val activeTrack = _tracks.getActiveTrack()
                val bookProgress = _tracks.getProgress()
                // Use getChapterAt to find the correct chapter based on track ID and progress
                _chapters.getChapterAt(activeTrack.id, activeTrack.progress)
            } else {
                EMPTY_CHAPTER
            }
        }.asFlow()

    val activeChapter =
        currentlyPlaying.chapter.combine(
            cachedChapter,
        ) { activeChapter: Chapter, cachedChapter: Chapter ->
            Timber.i("Cached: $cachedChapter, active: $activeChapter")
            // Prefer activeChapter from live playback if it's valid and for the same book
            // Don't check trackId because single-track audiobooks have all chapters with same trackId
            if (activeChapter != EMPTY_CHAPTER && activeChapter.bookId == cachedChapter.bookId) {
                activeChapter
            } else {
                cachedChapter
            }
        }.asLiveData(viewModelScope.coroutineContext)

    val isWatchedIcon: LiveData<Int> =
        audiobook.map {
            if (it?.viewCount != 0L) R.drawable.ic_visibility_off else R.drawable.ic_visibility
        }

    init {
        plexConfig.isConnected.observeForever(networkObserver)
        audiobook.observeForever(storyCompletionBookObserver)
    }

    /**
     * Refresh details for the current audiobook. Mostly important because we want to refresh the
     * progress in the audiobook is there has been new playback
     */
    private fun loadBookDetails(bookId: String) {
        Timber.i("Refreshing tracks!")
        viewModelScope.launch {
            try {
                // If we're just updating underlying track list, and there are already tracks/chapters
                // loaded, don't replace chapter view with loading view.
                //
                // Delay for 50ms to ensure chapters have loaded from db
                delay(50)
                val noExistingChapters = chapters.value.isNullOrEmpty()
                _isLoadingTracks.value = noExistingChapters

                // Get the audiobook first to access libraryId
                val audiobook = bookRepository.getAudiobookAsync(bookId)
                if (audiobook == null) {
                    Timber.e("Failed to load audiobook $bookId")
                    _isLoadingTracks.value = false
                    return@launch
                }

                val trackRequest = trackRepository.loadTracksForAudiobook(bookId, audiobook.libraryId)
                if (trackRequest is Ok) {
                    trackRepository.syncTracksInBook(audiobook.id)
                    bookRepository.syncAudiobook(audiobook, trackRequest.value)
                }
                _isLoadingTracks.value = false
            } catch (e: Throwable) {
                Timber.e("Failed to load tracks for audiobook $bookId: $e")
                _isLoadingTracks.value = false
            }
        }
    }

    fun onCacheButtonClick() {
        if (!prefsRepo.isPremium) {
            showUserMessage(FormattableString.from(R.string.premium_required_offline_playback))
            return
        }
        if (cachedFileManager.isRetryInProgress(inputAudiobook.id)) {
            Timber.d(
                "[Download] RETRY_TAP_IGNORED book=${inputAudiobook.id.substringAfterLast(':')} " +
                    "reason=already_in_progress",
            )
            showUserMessage(FormattableString.from(R.string.download_already_in_progress))
            return
        }
        val selectedAction = downloadPrimaryAction.value ?: DownloadPrimaryAction.START
        Timber.i("[UI_DOWNLOAD_TAP] book=${inputAudiobook.id.substringAfterLast(':')} action=$selectedAction")
        when (downloadPrimaryAction.value ?: DownloadPrimaryAction.START) {
            DownloadPrimaryAction.START -> {
                Timber.i("[ACTION_ACCEPTED] type=DOWNLOAD book=${inputAudiobook.id.substringAfterLast(':')} action=START")
                Timber.i("Caching tracks for \"${audiobook.value?.title}\"")
                Timber.i(DownloadDiagnostics.startRequest(inputAudiobook.id))
                cachedFileManager.downloadTracks(inputAudiobook.id, inputAudiobook.title)
            }
            DownloadPrimaryAction.REMOVE -> {
                Timber.i("[ACTION_ACCEPTED] type=DOWNLOAD book=${inputAudiobook.id.substringAfterLast(':')} action=REMOVE")
                Timber.i("Already cached. Uncache?")
                promptUserToUncache()
            }
            DownloadPrimaryAction.CANCEL -> {
                Timber.i("[ACTION_ACCEPTED] type=DOWNLOAD book=${inputAudiobook.id.substringAfterLast(':')} action=CANCEL")
                Timber.i("Cancelling download: ${inputAudiobook.id}")
                cachedFileManager.cancelGroup(inputAudiobook.id)
            }
            DownloadPrimaryAction.RETRY ->
                run {
                    Timber.i("[ACTION_ACCEPTED] type=DOWNLOAD book=${inputAudiobook.id.substringAfterLast(':')} action=RETRY")
                    cachedFileManager.retryDownload(inputAudiobook.id, inputAudiobook.title)
                }
            DownloadPrimaryAction.NONE -> {
                Timber.i("[Download] ACTION_REJECTED book=${inputAudiobook.id} reason=NOT_ACTIONABLE")
                showUserMessage(FormattableString.from(R.string.download_not_actionable))
            }
        }
    }

    private fun showUserMessage(message: FormattableString) {
        _messageForUser.postEvent(message)
    }

    fun resetStoryCompletionPoint() {
        val book = audiobook.value ?: return
        val store = storyCompletionStore ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val serverId = libraryRepository?.getLibraryById(book.libraryId)?.serverId ?: book.libraryId
            store.clear(book, serverId)
            _storyCompletionPreference.postValue(null)
            showUserMessage(FormattableString.from(R.string.story_completion_reset_done))
        }
    }

    fun setStoryCompletionChapter(chapter: Chapter) {
        val book = audiobook.value ?: return
        val store = storyCompletionStore ?: return
        val currentTracks = tracks.value.orEmpty()
        val currentChapters = chapters.value.orEmpty()
        val fullDuration = StoryCompletionCalculator.fullDurationMs(currentTracks)
        val endpoint = StoryCompletionCalculator.chapterCompletionPointMs(chapter, currentTracks, currentChapters)
        if (fullDuration == null || endpoint == null || endpoint > fullDuration) {
            showUserMessage(FormattableString.from(R.string.story_completion_invalid_chapter))
            return
        }
        saveStoryCompletion(
            book,
            store,
            StoryCompletionPreference(
                mode = StoryCompletionMode.CHAPTER,
                chapterIdentity = StoryCompletionCalculator.chapterIdentity(chapter),
                targetPositionMs = endpoint,
                sourceDurationMs = fullDuration,
                metadataVersion = StoryCompletionCalculator.metadataVersion(book, currentTracks, currentChapters),
            ),
        )
    }

    fun setStoryCompletionTimestamp(timestampMs: Long) {
        val book = audiobook.value ?: return
        val store = storyCompletionStore ?: return
        val currentTracks = tracks.value.orEmpty()
        val currentChapters = chapters.value.orEmpty()
        val fullDuration = StoryCompletionCalculator.fullDurationMs(currentTracks)
        if (fullDuration == null || timestampMs <= 0L || timestampMs > fullDuration) {
            showUserMessage(FormattableString.from(R.string.story_completion_invalid_timestamp))
            return
        }
        saveStoryCompletion(
            book,
            store,
            StoryCompletionPreference(
                mode = StoryCompletionMode.TIMESTAMP,
                targetPositionMs = timestampMs,
                sourceDurationMs = fullDuration,
                metadataVersion = StoryCompletionCalculator.metadataVersion(book, currentTracks, currentChapters),
            ),
        )
    }

    private fun saveStoryCompletion(
        book: Audiobook,
        store: StoryCompletionPointStore,
        preference: StoryCompletionPreference,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val serverId = libraryRepository?.getLibraryById(book.libraryId)?.serverId ?: book.libraryId
            store.save(book, serverId, preference)
            _storyCompletionPreference.postValue(preference)
            showUserMessage(FormattableString.from(R.string.story_completion_saved))
        }
    }

    private fun promptUserToUncache() {
        showOptionsMenu(
            title = FormattableString.from(R.string.delete_cache_files_prompt),
            options = listOf(FormattableString.yes, FormattableString.no),
            listener =
                object : BottomChooserItemListener() {
                    override fun onItemClicked(formattableString: FormattableString) {
                        when (formattableString) {
                            FormattableString.yes -> uncacheFiles()
                            FormattableString.no -> { // Do nothing
                            }
                            else -> throw NoWhenBranchMatchedException("Unknown option selected!")
                        }
                        hideBottomSheet()
                    }
                },
        )
    }

    private fun uncacheFiles() {
        viewModelScope.launch {
            cachedFileManager.deleteCachedBook(inputAudiobook.id)
        }
    }

    fun pausePlayButtonClicked() {
        Timber.i("[PlaybackInput] UI_PLAY_TAP surface=BOOK_DETAILS")
        val book = audiobook.value
        val bookId = book?.id ?: inputAudiobook.id.toString()
        val mediaIdPresent = isValidBookId(bookId)
        val networkAvailable = plexConfig.isNetworkAvailable
        val plexState = plexConfig.connectionState.value ?: PlexConfig.ConnectionState.NOT_CONNECTED
        val libraryReady = !book?.libraryId.isNullOrBlank() && book?.libraryId != "no-library"
        val controllerReady = mediaServiceConnection.isControllerReady
        val localFileAvailable =
            book?.isCached == true || tracks.value?.any { it.cached } == true
        Timber.i(
            "[PlaybackInput] BOOK_PLAY_STATE " +
                "networkAvailable=$networkAvailable plexState=$plexState " +
                "libraryReady=$libraryReady controllerReady=$controllerReady " +
                "mediaBrowserConnected=${mediaServiceConnection.mediaBrowser.isConnected} " +
                "mediaIdPresent=$mediaIdPresent localFileAvailable=$localFileAvailable",
        )

        if (!mediaIdPresent) {
            Timber.i("[PlaybackInput] BOOK_PLAY_BLOCKED reason=NO_VALID_MEDIA_ID")
            showUserMessage(FormattableString.from(R.string.cannot_play_media_no_server))
            return
        }

        val request = {
            pausePlay(
                bookId = bookId,
                trackId = ACTIVE_TRACK,
                startTimeOffset = USE_SAVED_TRACK_PROGRESS,
                forcePlayFromMediaId = false,
            )
        }

        if (!networkAvailable && !localFileAvailable) {
            Timber.i("[PlaybackInput] BOOK_PLAY_BLOCKED reason=OFFLINE_NO_LOCAL_SOURCE")
            showUserMessage(FormattableString.from(R.string.auto_error_offline_track_not_downloaded))
            return
        }

        if (!localFileAvailable && !libraryReady) {
            Timber.i("[PlaybackInput] BOOK_PLAY_BLOCKED reason=NO_LIBRARY")
            showUserMessage(FormattableString.from(R.string.cannot_play_media_no_server))
            return
        }

        if (!localFileAvailable &&
            networkAvailable &&
            plexState != PlexConfig.ConnectionState.CONNECTED
        ) {
            deferRemoteBookPlay(bookId, plexState, request)
        } else {
            pendingBookPlayJob?.cancel()
            pendingBookPlayJob = null
            pendingBookPlayId = null
            request()
        }
    }

    @OptIn(InternalCoroutinesApi::class)
    private fun deferRemoteBookPlay(
        bookId: String,
        plexState: PlexConfig.ConnectionState,
        request: () -> Unit,
    ) {
        if (pendingBookPlayId == bookId && pendingBookPlayJob?.isActive == true) {
            Timber.i("[PlaybackInput] BOOK_PLAY_DEFERRED reason=ALREADY_PENDING")
            showUserMessage(FormattableString.from(R.string.playback_request_pending))
            return
        }
        pendingBookPlayJob?.cancel()
        pendingBookPlayId = bookId
        Timber.i(
            "[PlaybackInput] BOOK_PLAY_DEFERRED reason=PLEX_${plexState.name} " +
                "mediaId=${bookId.substringAfterLast(':')}",
        )
        pendingBookPlayJob =
            viewModelScope.launch {
                if (plexState != PlexConfig.ConnectionState.CONNECTING) {
                    plexConfig.connectToServerWithRetryAndState(plexMediaService)
                }
                val ready = plexConfig.awaitConnectionReady(remotePlayTimeoutMillis)
                val stillPending = pendingBookPlayId == bookId
                if (!stillPending) return@launch
                pendingBookPlayJob = null
                pendingBookPlayId = null
                if (ready && plexConfig.isNetworkAvailable) {
                    Timber.i("[PlaybackInput] BOOK_PLAY_DISPATCH mediaId=${bookId.substringAfterLast(':')}")
                    request()
                } else {
                    Timber.i("[PlaybackInput] BOOK_PLAY_BLOCKED reason=PLEX_UNAVAILABLE")
                    showUserMessage(FormattableString.from(R.string.failed_to_connect_to_server))
                }
            }
    }

    private fun isValidBookId(bookId: String?): Boolean {
        return !bookId.isNullOrBlank() &&
            bookId != NO_AUDIOBOOK_FOUND_ID &&
            bookId != EMPTY_AUDIOBOOK.id.toString()
    }

    /**
     * Play or pause the audiobook with id [bookId] depending whether playback is active (as
     * determined by [isBookInViewPlaying]
     *
     * Assume that [mediaServiceConnection] has connected
     *
     * Play behavior: start/resume playback from [startTimeOffset] milliseconds from the start of
     * the book. [startTimeOffset] == [ACTIVE_TRACK] indicates that playback should be resumed from
     * the most recent playback location
     *
     * [forcePlayFromMediaId] == true indicates to ignore playback state and play the book from the
     * given [trackId] and [startTimeOffset] provided, otherwise pause/play/resume depending on
     * playback state
     */
    private fun pausePlay(
        bookId: String,
        startTimeOffset: Long = USE_SAVED_TRACK_PROGRESS,
        trackId: String = ACTIVE_TRACK,
        forcePlayFromMediaId: Boolean = false,
    ) {
        if (!mediaServiceConnection.isControllerReady) {
            val generation = ++mediaDispatchGeneration
            Timber.i("[PlaybackInput] BOOK_PLAY_DEFERRED reason=MEDIA_CONTROLLER_NOT_READY")
            mediaServiceConnection.connect(
                onConnected = {
                    if (generation == mediaDispatchGeneration) {
                        pausePlay(bookId, startTimeOffset, trackId, forcePlayFromMediaId)
                    }
                },
                onFailed = {
                    if (generation == mediaDispatchGeneration) {
                        Timber.w("[PlaybackInput] BOOK_PLAY_BLOCKED reason=MEDIA_SERVICE_CONNECTION_FAILED")
                        showUserMessage(FormattableString.from(R.string.media_service_unavailable))
                    }
                },
            )
            return
        }
        updateProgressIfChangingBook()

        continueListeningDismissalStore?.clear(bookId)
        val targetBookProgress = if (startTimeOffset == USE_SAVED_TRACK_PROGRESS) {
            audiobook.value?.progress
        } else {
            val targetTrack = tracks.value.orEmpty().firstOrNull { it.id == trackId }
            targetTrack?.let { tracks.value.orEmpty().getTrackStartTime(it) + startTimeOffset }
        }
        viewModelScope.launch(Injector.get().unhandledExceptionHandler()) {
            val currentTracks = tracks.value.orEmpty()
            val targetTrack = currentTracks.firstOrNull { it.id == trackId }
            val targetTrackPosition =
                if (startTimeOffset == USE_SAVED_TRACK_PROGRESS) {
                    targetTrack?.progress
                } else {
                    startTimeOffset.takeIf { it >= 0L }
                }
            val validation =
                targetTrack?.let {
                    targetTrackPosition?.let { position ->
                        targetBookProgress?.let { bookPosition ->
                            ProgressWritePolicy.validate(
                                expectedTrackId = it.id,
                                trackId = it.id,
                                bookId = bookId,
                                trackPositionMs = position,
                                trackDurationMs = it.duration,
                                bookPositionMs = bookPosition,
                                bookDurationMs = currentTracks.getDuration(),
                                provenance = ProgressPositionProvenance.EXPLICIT_USER_NAVIGATION,
                            )
                        }
                    }
                }
            if (validation?.accepted == true) {
                bookRepository.updateProgress(bookId, System.currentTimeMillis(), targetBookProgress!!)
            } else {
                ProgressDiagnostics.record(
                    event = "POSITION_WRITE_REJECTED",
                    trackId = trackId,
                    bookId = bookId,
                    positionMs = targetBookProgress,
                    reason = validation?.reason ?: "TARGET_POSITION_UNAVAILABLE",
                    provenance = ProgressPositionProvenance.EXPLICIT_USER_NAVIGATION.name,
                )
            }
        }

        if (mediaServiceConnection.transportControls == null) {
            Timber.i("[PlaybackInput] BOOK_PLAY_BLOCKED reason=TRANSPORT_CONTROLS_MISSING")
            showUserMessage(FormattableString.from(R.string.playback_command_unavailable))
            return
        }

        val extras =
            Bundle().apply {
                putLong(KEY_START_TIME_TRACK_OFFSET, startTimeOffset)
                putString(KEY_SEEK_TO_TRACK_WITH_ID, trackId)
            }
        Timber.i(
            "is this book playing? ${isBookInViewPlaying.value}, this this book active? ${isBookInViewActive.value}",
        )
        when {
            forcePlayFromMediaId -> {
                Timber.i("[PlaybackInput] BOOK_PLAY_DISPATCH mediaId=${bookId.substringAfterLast(':')}")
                if (!mediaServiceConnection.sendPlayFromMediaId(bookId, extras)) {
                    showUserMessage(FormattableString.from(R.string.playback_command_unavailable))
                }
            }
            isBookInViewPlaying.value == true -> {
                Timber.i("[PlaybackInput] BOOK_PLAY_DISPATCH mediaId=${bookId.substringAfterLast(':')} command=PAUSE")
                if (!mediaServiceConnection.sendPause()) {
                    showUserMessage(FormattableString.from(R.string.playback_command_unavailable))
                }
            }
            isBookInViewActive.value == true -> {
                Timber.i("[PlaybackInput] BOOK_PLAY_DISPATCH mediaId=${bookId.substringAfterLast(':')} command=PLAY")
                if (!mediaServiceConnection.sendPlay()) {
                    showUserMessage(FormattableString.from(R.string.playback_command_unavailable))
                }
            }
            else -> {
                Timber.i("[PlaybackInput] BOOK_PLAY_DISPATCH mediaId=${bookId.substringAfterLast(':')}")
                if (!mediaServiceConnection.sendPlayFromMediaId(bookId, extras)) {
                    showUserMessage(FormattableString.from(R.string.playback_command_unavailable))
                }
            }
        }
    }

    /**
     * Check if there is an active audiobook which are about to be replaced by a different
     * audiobook and if so, make a network request to inform the server that playback has ended
     */
    private fun updateProgressIfChangingBook() {
        val currentlyPlayingTrackId = mediaServiceConnection.nowPlaying.value?.id
        val isChangingBooks =
            if (currentlyPlayingTrackId.isNullOrEmpty()) {
                false
            } else {
                Timber.i("Currently playing is $currentlyPlayingTrackId")
                tracks.value?.let { trackList ->
                    trackList.none { it.id == currentlyPlayingTrackId }
                } ?: false
            }

        if (isChangingBooks) {
            if (!currentlyPlayingTrackId.isNullOrEmpty()) {
                mediaServiceConnection.playbackState.value?.let { state ->
                    val absolutePositionPresent =
                        state.extras?.containsKey(EXTRA_ABSOLUTE_TRACK_POSITION) == true
                    val resolvedPosition =
                        resolvePlaybackPosition(
                            absoluteTrackPositionMs =
                                state.extras
                                    ?.takeIf { absolutePositionPresent }
                                    ?.getLong(EXTRA_ABSOLUTE_TRACK_POSITION),
                            absolutePositionPresent = absolutePositionPresent,
                            chapterRelativePositionMs = state.currentPlayBackPosition,
                            // The controller's chapter is authoritative for the current physical
                            // track; do not reinterpret a stale session position.
                            chapter = currentlyPlaying.chapter.value,
                            currentTrackId = currentlyPlayingTrackId,
                        )
                    if (resolvedPosition == null) {
                        ProgressDiagnostics.record(
                            event = "POSITION_UNAVAILABLE",
                            trackId = currentlyPlayingTrackId,
                            reason = "book_transition",
                        )
                    } else {
                        progressUpdater.updateProgress(
                            currentlyPlayingTrackId,
                            PLEX_STATE_STOPPED,
                            resolvedPosition.positionMs,
                            true,
                            resolvedPosition.provenance,
                            ProgressWriteReason.TRACK_TRANSITION,
                        )
                    }
                }
            }
        }
    }

    /** Jumps to a chapter starting [offset] milliseconds into the audiobook */
    fun jumpToChapter(
        offset: Long = 0,
        trackId: String = TRACK_NOT_FOUND,
        hasUserConfirmation: Boolean = false,
    ) {
        if (!hasUserConfirmation) {
            showOptionsMenu(
                title =
                    FormattableString.from(
                        R.string.warning_jump_to_chapter_will_clear_progress,
                    ),
                options = listOf(FormattableString.yes, FormattableString.no),
                listener =
                    object : BottomChooserItemListener() {
                        override fun onItemClicked(formattableString: FormattableString) {
                            when (formattableString) {
                                FormattableString.yes -> jumpToChapter(offset, trackId, true)
                                FormattableString.no -> Unit
                                else -> throw NoWhenBranchMatchedException()
                            }
                            hideBottomSheet()
                        }
                    },
            )
            return
        }

        val jumpToChapterAction = {
            audiobook.value?.let { book ->
                ChapterTimelineDiagnostics.chapterTap(
                    bookId = book.id,
                    chapters = book.chapters,
                    tracks = tracks.value.orEmpty(),
                    currentTrackId = currentlyPlaying.track.value.id,
                    currentPositionMs = currentlyPlaying.track.value.progress,
                    targetTrackId = trackId,
                    targetStartMs = offset,
                )
                pausePlay(book.id.toString(), offset, trackId, forcePlayFromMediaId = true)
            }
        }
        if (mediaServiceConnection.isConnected.value != true) {
            mediaServiceConnection.connect(onConnected = jumpToChapterAction)
        } else {
            jumpToChapterAction()
        }
    }

    private fun hideBottomSheet() {
        Timber.i("Hiding bottom sheet?")
        _bottomChooserState.postValue(
            _bottomChooserState.value?.copy(shouldShow = false) ?: EMPTY_BOTTOM_CHOOSER,
        )
    }

    private fun showOptionsMenu(
        title: FormattableString,
        options: List<FormattableString>,
        listener: BottomChooserListener,
    ) {
        _bottomChooserState.postValue(
            BottomChooserState(
                title = title,
                options = options,
                listener = listener,
                shouldShow = true,
            ),
        )
    }

    override fun onCleared() {
        pendingBookPlayJob?.cancel()
        pendingBookPlayJob = null
        pendingBookPlayId = null
        mediaDispatchGeneration++
        plexConfig.isConnected.removeObserver(networkObserver)
        audiobook.removeObserver(storyCompletionBookObserver)
        super.onCleared()
    }

    fun toggleWatched() {
        val notPlayedYet = (audiobook.value?.viewCount ?: 0) == 0L

        val prompt =
            if (notPlayedYet) {
                R.string.prompt_mark_as_played
            } else {
                R.string.prompt_mark_as_unplayed
            }

        showOptionsMenu(
            title = FormattableString.from(prompt),
            options = listOf(FormattableString.yes, FormattableString.no),
            listener =
                object : BottomChooserItemListener() {
                    override fun onItemClicked(formattableString: FormattableString) {
                        if (formattableString == FormattableString.yes) {
                            if (notPlayedYet) {
                                setAudiobookWatched()
                            } else {
                                setAudiobookUnwatched()
                            }
                        }
                        hideBottomSheet()
                    }
                },
        )
    }

    private fun setAudiobookWatched() {
        Timber.i("Marking audiobook as watched")
        viewModelScope.launch {
            // Plex will set tracks as unwatched if their parent becomes unwatched, so no need
            // for [ITrackRepository.setWatched]
            trackRepository.markTracksInBookAsWatched(inputAudiobook.id)
            bookRepository.setWatched(inputAudiobook.id)
        }
        val toast =
            Toast.makeText(
                Injector.get().applicationContext(),
                R.string.marked_as_played,
                Toast.LENGTH_LONG,
            )
        toast.setGravity(Gravity.BOTTOM, 0, 200)
        toast.show()
    }

    private fun setAudiobookUnwatched() {
        Timber.i("Marking audiobook as unwatched")
        viewModelScope.launch {
            bookRepository.setUnwatched(inputAudiobook.id)
        }
        val toast =
            Toast.makeText(
                Injector.get().applicationContext(),
                R.string.marked_as_unplayed,
                Toast.LENGTH_LONG,
            )
        toast.setGravity(Gravity.BOTTOM, 0, 200)
        toast.show()
    }

    private var _forceSyncInProgress = MutableLiveData(false)
    val forceSyncInProgress: LiveData<Boolean>
        get() = _forceSyncInProgress

    fun forceSyncBook(hasUserConfirmation: Boolean = false) {
        viewModelScope.launch {
            if (!hasUserConfirmation) {
                showOptionsMenu(
                    title = FormattableString.from(R.string.prompt_force_sync),
                    options = listOf(FormattableString.yes, FormattableString.no),
                    listener =
                        object : BottomChooserItemListener() {
                            override fun onItemClicked(formattableString: FormattableString) {
                                if (formattableString == FormattableString.yes) {
                                    forceSyncBook(hasUserConfirmation = true)
                                }
                                hideBottomSheet()
                            }
                        },
                )
                return@launch
            } else {
                Timber.i("Refreshing track data!!!")
                if (plexConfig.isConnected.value != true) {
                    showUserMessage(FormattableString.from(R.string.cannot_sync_no_server))
                    return@launch
                }
                val audiobook = audiobook.value
                if (audiobook == null) {
                    showUserMessage(FormattableString.from(R.string.progress_sync_failed))
                    return@launch
                }
                _forceSyncInProgress.value = true
                val updatedTracks =
                    trackRepository.syncTracksInBook(audiobook.id, forceUseNetwork = true)
                val loadSucceeded = bookRepository.syncAudiobook(audiobook, updatedTracks, true)
                if (loadSucceeded) {
                    showUserMessage(FormattableString.from(R.string.progress_sync_successful))
                } else {
                    showUserMessage(FormattableString.from(R.string.progress_sync_failed))
                }
                _forceSyncInProgress.value = false
            }
        }
    }
}
