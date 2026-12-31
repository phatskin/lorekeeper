package local.oss.chronicle.features.currentlyplaying

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.text.format.DateUtils
import android.view.Gravity
import android.widget.Toast
import androidx.lifecycle.*
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import com.github.michaelbull.result.Ok
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import local.oss.chronicle.R
import local.oss.chronicle.application.Injector
import local.oss.chronicle.application.MILLIS_PER_SECOND
import local.oss.chronicle.application.SECONDS_PER_MINUTE
import local.oss.chronicle.data.local.IBookRepository
import local.oss.chronicle.data.local.ITrackRepository
import local.oss.chronicle.data.local.LibraryRepository
import local.oss.chronicle.data.local.ITrackRepository.Companion.TRACK_NOT_FOUND
import local.oss.chronicle.data.local.PrefsRepo
import local.oss.chronicle.data.local.ContinueListeningDismissalStore
import local.oss.chronicle.data.local.BookmarkDao
import local.oss.chronicle.data.model.*
import local.oss.chronicle.data.model.getChapterAt
import local.oss.chronicle.data.sources.plex.PlexConfig
import local.oss.chronicle.data.sources.plex.model.getDuration
import local.oss.chronicle.features.player.*
import local.oss.chronicle.features.player.MediaPlayerService.Companion.ACTIVE_TRACK
import local.oss.chronicle.features.player.MediaPlayerService.Companion.KEY_SEEK_TO_TRACK_WITH_ID
import local.oss.chronicle.features.player.MediaPlayerService.Companion.KEY_START_TIME_TRACK_OFFSET
import local.oss.chronicle.features.player.MediaPlayerService.Companion.USE_SAVED_TRACK_PROGRESS
import local.oss.chronicle.features.player.SleepTimer.Companion.ARG_SLEEP_TIMER_ACTION
import local.oss.chronicle.features.player.SleepTimer.Companion.ARG_SLEEP_TIMER_DURATION_MILLIS
import local.oss.chronicle.features.player.SleepTimer.SleepTimerAction
import local.oss.chronicle.features.player.SleepTimer.SleepTimerAction.*
import local.oss.chronicle.util.*
import local.oss.chronicle.views.BottomSheetChooser.*
import local.oss.chronicle.views.BottomSheetChooser.BottomChooserState.Companion.EMPTY_BOTTOM_CHOOSER
import local.oss.chronicle.features.storycompletion.StoryCompletionCalculator
import local.oss.chronicle.features.storycompletion.StoryCompletionPointStore
import local.oss.chronicle.features.storycompletion.StoryCompletionPreference
import timber.log.Timber
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject

@ExperimentalCoroutinesApi
class CurrentlyPlayingViewModel(
    private val bookRepository: IBookRepository,
    private val trackRepository: ITrackRepository,
    private val localBroadcastManager: LocalBroadcastManager,
    private val mediaServiceConnection: MediaServiceConnection,
    private val prefsRepo: PrefsRepo,
    private val plexConfig: PlexConfig,
    private val currentlyPlaying: CurrentlyPlaying,
    sharedPrefs: SharedPreferences,
    private val continueListeningDismissalStore: ContinueListeningDismissalStore? = null,
    private val bookmarkDao: BookmarkDao? = null,
    private val playbackStateController: PlaybackStateController? = null,
    private val libraryRepository: LibraryRepository? = null,
) : ViewModel() {
    private data class PendingPlayRequest(
        val generation: Long,
        val bookId: String,
        val extras: Bundle,
    )

    private var pendingPlayRequest: PendingPlayRequest? = null
    private var pendingPlayTimeoutJob: Job? = null
    private var pendingPlayConnectionRequested = false
    private var pendingPlayReconnectAttempts = 0
    private var playRequestGeneration = 0L
    private val bookmarkSaveInProgress = AtomicBoolean(false)

    @Suppress("UNCHECKED_CAST")
    class Factory
        @Inject
        constructor(
            private val bookRepository: IBookRepository,
            private val trackRepository: ITrackRepository,
            private val localBroadcastManager: LocalBroadcastManager,
            private val mediaServiceConnection: MediaServiceConnection,
            private val prefsRepo: PrefsRepo,
            private val plexConfig: PlexConfig,
            private val currentlyPlaying: CurrentlyPlaying,
            private val sharedPrefs: SharedPreferences,
            private val continueListeningDismissalStore: ContinueListeningDismissalStore,
            private val bookmarkDao: BookmarkDao,
            private val playbackStateController: PlaybackStateController,
            private val libraryRepository: LibraryRepository,
        ) : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                if (modelClass.isAssignableFrom(CurrentlyPlayingViewModel::class.java)) {
                    return CurrentlyPlayingViewModel(
                        bookRepository,
                        trackRepository,
                        localBroadcastManager,
                        mediaServiceConnection,
                        prefsRepo,
                        plexConfig,
                        currentlyPlaying,
                        sharedPrefs,
                        continueListeningDismissalStore,
                        bookmarkDao,
                        playbackStateController,
                        libraryRepository,
                    ) as T
                } else {
                    throw IllegalArgumentException("Incorrect class type provided")
                }
            }
        }

    private var _showUserMessage = MutableLiveData<Event<String>>()
    val showUserMessage: LiveData<Event<String>>
        get() = _showUserMessage

    private val restoredState: LiveData<PlaybackState> = createRestoredStateLiveData()

    private fun createRestoredStateLiveData(): LiveData<PlaybackState> {
        val candidate = runCatching { currentlyPlaying.restoredStateFlow() }.getOrNull()
            ?: return MutableLiveData(PlaybackState.EMPTY)
        val initialValue = runCatching { (candidate as kotlinx.coroutines.flow.StateFlow<*>).value }.getOrNull()
        if (initialValue !is PlaybackState) return MutableLiveData(PlaybackState.EMPTY)
        @Suppress("UNCHECKED_CAST")
        return (candidate as kotlinx.coroutines.flow.StateFlow<PlaybackState>)
            .asLiveData(viewModelScope.coroutineContext)
    }
    private val audiobookId = MutableLiveData(currentlyPlaying.currentBook()?.id ?: EMPTY_AUDIOBOOK.id)
    private val restoredStateObserver = Observer<PlaybackState> { state ->
        val restoredId = state.audiobook?.id
        if (!restoredId.isNullOrEmpty() && restoredId != EMPTY_AUDIOBOOK.id && audiobookId.value != restoredId) {
            audiobookId.value = restoredId
        }
    }

    private val persistedAudiobook: LiveData<Audiobook?> =
        audiobookId.switchMap { id ->
            if (id == EMPTY_AUDIOBOOK.id) {
                MutableLiveData<Audiobook?>(null)
            } else {
                bookRepository.getAudiobook(id)
            }
        }

    /**
     * Uses Room when available, but falls back to the controller's restored local snapshot. The
     * fallback is important for offline mode, where an uncached remote book is intentionally
     * hidden from ordinary library queries but its paused Now Playing state remains presentable.
     */
    val audiobook: MediatorLiveData<Audiobook?> = MediatorLiveData<Audiobook?>().apply {
        val publish = {
            val id = audiobookId.value
            val restoredBook = restoredState.value?.audiobook?.takeIf { it.id == id && id != EMPTY_AUDIOBOOK.id }
            val databaseBook = persistedAudiobook.value
            value = when {
                databaseBook == null -> restoredBook
                restoredBook != null && databaseBook.chapters.isEmpty() && restoredBook.chapters.isNotEmpty() ->
                    databaseBook.copy(chapters = restoredBook.chapters)
                else -> databaseBook
            }
        }
        addSource(persistedAudiobook) { publish() }
        addSource(restoredState) {
            val restoredId = it.audiobook?.id
            if (!restoredId.isNullOrEmpty() && restoredId != EMPTY_AUDIOBOOK.id && audiobookId.value != restoredId) {
                audiobookId.value = restoredId
            }
            publish()
        }
        publish()
    }

    private val persistedTracks: LiveData<List<MediaItemTrack>> =
        audiobookId.switchMap { id ->
            if (id == EMPTY_AUDIOBOOK.id) {
                MutableLiveData(emptyList())
            } else {
                trackRepository.getTracksForAudiobook(id)
            }
        }

    /** Room tracks are preferred during live updates; restored controller tracks cover offline UI. */
    val tracks: MediatorLiveData<List<MediaItemTrack>> = MediatorLiveData<List<MediaItemTrack>>().apply {
        val publish = {
            val id = audiobookId.value
            val state = restoredState.value
            val restoredTracks = state
                ?.takeIf { it.audiobook?.id == id && it.tracks.isNotEmpty() }
                ?.let { playbackState ->
                    playbackState.tracks.mapIndexed { index, track ->
                        if (index == playbackState.currentTrackIndex) {
                            track.copy(progress = playbackState.currentTrackPositionMs)
                        } else {
                            track
                        }
                    }
                }
            value = restoredTracks ?: persistedTracks.value.orEmpty()
        }
        addSource(persistedTracks) { publish() }
        addSource(restoredState) { publish() }
        publish()
    }

    // Used to cache tracks.asChapterList when tracks changes
    private val tracksAsChaptersCache: LiveData<List<Chapter>> =
        DoubleLiveData(
            audiobookId,
            tracks,
        ) { bookId: String?, trackList: List<MediaItemTrack>? ->
            if (bookId != null && trackList != null) {
                trackList.asChapterList(bookId).normalizeCanonical(trackOrder = trackList).chapters
            } else {
                emptyList()
            }
        }

    val chapters: DoubleLiveData<Audiobook?, List<Chapter>, List<Chapter>> =
        DoubleLiveData(
            audiobook,
            tracksAsChaptersCache,
        ) { _audiobook: Audiobook?, _tracksAsChapters: List<Chapter>? ->
            if (_audiobook?.chapters?.isNotEmpty() == true) {
                // We would really prefer this because it doesn't have to be computed
                _audiobook.chapters
                    .normalizeCanonical(trackOrder = tracks.value.orEmpty())
                    .chapters
                    .filterTransitionMarkers()
            } else {
                _tracksAsChapters ?: emptyList()
            }
        }

    private val storyCompletionStore = StoryCompletionPointStore(sharedPrefs)
    private val _storyCompletionPreference = MutableLiveData<StoryCompletionPreference?>(null)
    private val storyCompletionBookObserver = Observer<Audiobook?> { book ->
        if (book == null) {
            _storyCompletionPreference.value = null
        } else {
            viewModelScope.launch(Dispatchers.IO) {
                val serverId = libraryRepository?.getLibraryById(book.libraryId)?.serverId ?: book.libraryId
                _storyCompletionPreference.postValue(storyCompletionStore.get(book, serverId))
            }
        }
    }
    val storyCompletionPreference: LiveData<StoryCompletionPreference?> = _storyCompletionPreference

    fun resetStoryCompletionPoint() {
        val book = audiobook.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val serverId = libraryRepository?.getLibraryById(book.libraryId)?.serverId ?: book.libraryId
            storyCompletionStore.clear(book, serverId)
            _storyCompletionPreference.postValue(null)
            _showUserMessage.postEvent(
                Injector.get().applicationContext().getString(R.string.story_completion_reset_done),
            )
        }
    }

    fun setStoryCompletionChapter(chapter: Chapter) {
        val book = audiobook.value ?: return
        val currentTracks = tracks.value.orEmpty()
        val currentChapters = chapters.value.orEmpty()
        val fullDuration = StoryCompletionCalculator.fullDurationMs(currentTracks)
        val endpoint = StoryCompletionCalculator.chapterCompletionPointMs(
            chapter,
            currentTracks,
            currentChapters,
        )
        if (fullDuration == null || endpoint == null || endpoint > fullDuration) {
            _showUserMessage.postEvent(
                Injector.get().applicationContext().getString(R.string.story_completion_invalid_chapter),
            )
            return
        }
        saveStoryCompletion(
            book,
            StoryCompletionPreference(
                mode = local.oss.chronicle.features.storycompletion.StoryCompletionMode.CHAPTER,
                chapterIdentity = StoryCompletionCalculator.chapterIdentity(chapter),
                targetPositionMs = endpoint,
                sourceDurationMs = fullDuration,
                metadataVersion = StoryCompletionCalculator.metadataVersion(book, currentTracks, currentChapters),
            ),
        )
    }

    fun setStoryCompletionTimestamp(timestampMs: Long) {
        val book = audiobook.value ?: return
        val currentTracks = tracks.value.orEmpty()
        val currentChapters = chapters.value.orEmpty()
        val fullDuration = StoryCompletionCalculator.fullDurationMs(currentTracks)
        if (fullDuration == null || timestampMs <= 0L || timestampMs > fullDuration) {
            _showUserMessage.postEvent(
                Injector.get().applicationContext().getString(R.string.story_completion_invalid_timestamp),
            )
            return
        }
        saveStoryCompletion(
            book,
            StoryCompletionPreference(
                mode = local.oss.chronicle.features.storycompletion.StoryCompletionMode.TIMESTAMP,
                targetPositionMs = timestampMs,
                sourceDurationMs = fullDuration,
                metadataVersion = StoryCompletionCalculator.metadataVersion(book, currentTracks, currentChapters),
            ),
        )
    }

    private fun saveStoryCompletion(
        book: Audiobook,
        preference: StoryCompletionPreference,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val serverId = libraryRepository?.getLibraryById(book.libraryId)?.serverId ?: book.libraryId
            storyCompletionStore.save(book, serverId, preference)
            _storyCompletionPreference.postValue(preference)
            _showUserMessage.postEvent(
                Injector.get().applicationContext().getString(R.string.story_completion_saved),
            )
        }
    }

    val bookmarks: LiveData<List<Bookmark>> = audiobookId.switchMap { id ->
        if (id == EMPTY_AUDIOBOOK.id) MutableLiveData(emptyList())
        else bookmarkDao?.getForBook(id) ?: MutableLiveData(emptyList())
    }

    fun chapterTitleForBookmark(bookmark: Bookmark): String = BookmarkNavigation.chapterTitle(
        bookmark,
        chapters.value.orEmpty(),
        tracks.value.orEmpty(),
    )

    fun addCurrentBookmark(
        title: String = "",
        note: String = "",
    ): Boolean {
        val book = currentlyPlaying.currentBook() ?: audiobook.value ?: return showBookmarkError()
        val track = currentlyPlaying.track.value
        if (track.id == TRACK_NOT_FOUND) return showBookmarkError()
        if (!bookmarkSaveInProgress.compareAndSet(false, true)) return false
        val bookmark = Bookmark(
            bookId = book.id,
            trackId = track.id,
            positionMs = track.progress.coerceAtLeast(0L),
            title = title.trim(),
            note = note.trim(),
        )
        viewModelScope.launch(Injector.get().unhandledExceptionHandler()) {
            try {
                val dao = bookmarkDao ?: throw IllegalStateException("Bookmark storage unavailable")
                dao.insert(bookmark)
                _showUserMessage.postEvent(Injector.get().applicationContext().getString(R.string.bookmark_saved))
            } catch (error: Throwable) {
                Timber.e(error, "[Bookmark] SAVE_FAILED book=${book.id.substringAfterLast(':')}")
                _showUserMessage.postEvent(Injector.get().applicationContext().getString(R.string.bookmark_save_failed))
            } finally {
                bookmarkSaveInProgress.set(false)
            }
        }
        return true
    }

    fun updateBookmark(bookmark: Bookmark) {
        viewModelScope.launch(Injector.get().unhandledExceptionHandler()) {
            try {
                val dao = bookmarkDao ?: throw IllegalStateException("Bookmark storage unavailable")
                dao.update(bookmark.copy(title = bookmark.title.trim(), note = bookmark.note.trim()))
            } catch (error: Throwable) {
                Timber.e(error, "[Bookmark] UPDATE_FAILED id=${bookmark.id}")
                _showUserMessage.postEvent(Injector.get().applicationContext().getString(R.string.bookmark_save_failed))
            }
        }
    }

    fun deleteBookmark(bookmark: Bookmark) {
        viewModelScope.launch(Injector.get().unhandledExceptionHandler()) {
            try {
                val dao = bookmarkDao ?: throw IllegalStateException("Bookmark storage unavailable")
                dao.delete(bookmark)
            } catch (error: Throwable) {
                Timber.e(error, "[Bookmark] DELETE_FAILED id=${bookmark.id}")
                _showUserMessage.postEvent(Injector.get().applicationContext().getString(R.string.bookmark_remove_failed))
            }
        }
    }

    fun jumpToBookmark(bookmark: Bookmark) {
        if (!BookmarkNavigation.canNavigate(bookmark, audiobook.value?.id, tracks.value.orEmpty())) {
            _showUserMessage.postEvent("This bookmark's track is no longer available")
            return
        }
        continueListeningDismissalStore?.clear(bookmark.bookId)
        val dispatch = {
            val extras = Bundle().apply {
                putLong(KEY_START_TIME_TRACK_OFFSET, bookmark.positionMs.coerceAtLeast(0L))
                putString(KEY_SEEK_TO_TRACK_WITH_ID, bookmark.trackId)
            }
            if (!mediaServiceConnection.sendPlayFromMediaId(bookmark.bookId, extras)) {
                _showUserMessage.postEvent("Playback is not ready yet")
            }
        }
        if (mediaServiceConnection.isControllerReady) dispatch()
        else mediaServiceConnection.connect(onConnected = dispatch)
    }

    private fun showBookmarkError(): Boolean {
        _showUserMessage.postEvent(Injector.get().applicationContext().getString(R.string.bookmark_unavailable))
        return false
    }

    val speed =
        FloatPreferenceLiveData(
            PrefsRepo.KEY_PLAYBACK_SPEED,
            PLAYBACK_SPEED_DEFAULT,
            sharedPrefs,
        ).map {
            Timber.i("Speed: %.2f", it)
            return@map it.coerceIn(PLAYBACK_SPEED_MIN, PLAYBACK_SPEED_MAX)
        }

    val playbackSpeedString =
        speed.map { speed ->
            return@map String.format("%.2f", speed) + "x"
        }

    private var _showModalBottomSheetSpeedChooser = MutableLiveData<Event<Unit>>()
    val showModalBottomSheetSpeedChooser: LiveData<Event<Unit>>
        get() = _showModalBottomSheetSpeedChooser

    val activeTrackId: LiveData<String> =
        mediaServiceConnection.nowPlaying.map { metadata ->
            metadata.takeIf { !it.id.isNullOrEmpty() }?.id ?: TRACK_NOT_FOUND
        }

    val currentTrack: LiveData<MediaItemTrack> =
        currentlyPlaying.track.asLiveData(viewModelScope.coroutineContext)

    val storyProgress: LiveData<local.oss.chronicle.features.storycompletion.StoryProgress> =
        storyCompletionPreference.switchMap { preference ->
            chapters.switchMap { chapterList ->
                tracks.switchMap { trackList ->
                    currentTrack.map { track ->
                        StoryCompletionCalculator.calculate(
                            StoryCompletionCalculator.overallPositionMs(trackList, track.id, track.progress),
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
        }

    val currentChapter = currentlyPlaying.chapter.asLiveData(viewModelScope.coroutineContext)

    val chapterProgress =
        currentlyPlaying.chapter.combine(
            currentlyPlaying.track,
        ) { chapter: Chapter, track: MediaItemTrack ->
            track.progress - chapter.startTimeOffset
        }.asLiveData(viewModelScope.coroutineContext)

    val chapterProgressString =
        chapterProgress.map { progress ->
            return@map DateUtils.formatElapsedTime(
                StringBuilder(),
                progress / 1000,
            )
        }

    val chapterProgressForSlider =
        currentlyPlaying.chapter.combine(
            currentlyPlaying.track,
        ) { chapter: Chapter, track: MediaItemTrack ->
            track.progress - chapter.startTimeOffset
        }.filter { !isSliding }.asLiveData(viewModelScope.coroutineContext)

    val trackProgressForSlider =
        currentlyPlaying.track
            .filter { !isSliding }
            .map { it.progress }
            .asLiveData(viewModelScope.coroutineContext)

    val chapterDuration =
        currentChapter.map {
            return@map it.endTimeOffset - it.startTimeOffset
        }

    val chapterDurationString =
        chapterDuration.map { duration ->
            return@map DateUtils.formatElapsedTime(
                StringBuilder(),
                duration / 1000,
            )
        }

    private var _isSliding = false
    val isSliding get() = _isSliding

    fun startSliding() {
        _isSliding = true
    }

    private var _isSleepTimerActive = MutableLiveData(false)
    val isSleepTimerActive: LiveData<Boolean>
        get() = _isSleepTimerActive

    val sleepTimerIconTint: LiveData<Int> =
        isSleepTimerActive.map { isActive ->
            return@map if (isActive) R.attr.lorekeeperAccent else R.attr.lorekeeperPrimaryText
        }

    private var sleepTimerTimeRemaining = MutableLiveData(0L)

    private var _sleepTimerPauseDecision = MutableLiveData<Event<Long>>()
    val sleepTimerPauseDecision: LiveData<Event<Long>>
        get() = _sleepTimerPauseDecision

    val sleepTimerTimeRemainingString =
        sleepTimerTimeRemaining.map {
            return@map DateUtils.formatElapsedTime(StringBuilder(), it / 1000)
        }

    val isPlaying: LiveData<Boolean> =
        mediaServiceConnection.playbackState.map { state ->
            return@map state.isPlaying
        }

    val trackProgress =
        currentTrack.map { track ->
            return@map DateUtils.formatElapsedTime(
                StringBuilder(),
                track.progress / 1000,
            )
        }

    val trackDuration =
        currentTrack.map { track ->
            return@map DateUtils.formatElapsedTime(StringBuilder(), track.duration / 1000)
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

    val progressPercentageString =
        storyProgress.map { progress ->
            return@map when {
                progress.storyComplete -> "Story complete"
                progress.percentage != null -> "Story ${progress.percentage}%"
                else -> "Story progress unavailable"
            }
        }

    private val cachedChapter =
        DoubleLiveData(
            chapters,
            tracks,
        ) { _chapters: List<Chapter>?, _tracks: List<MediaItemTrack>? ->
            Timber.i(
                "Cached chapters: book=${_chapters?.firstOrNull()?.bookId?.substringAfterLast(':') ?: "none"} " +
                    "count=${_chapters?.size ?: 0} downloaded=${_chapters?.count { it.downloaded } ?: 0}",
            )
            Timber.i("Cached progress: ${_tracks?.getProgress()}")

            if (!_tracks.isNullOrEmpty() && !_chapters.isNullOrEmpty()) {
                val activeTrack = _tracks.getActiveTrack()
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
            if (activeChapter != EMPTY_CHAPTER && activeChapter.trackId == cachedChapter.trackId) {
                activeChapter
            } else {
                cachedChapter
            }
        }.asLiveData(viewModelScope.coroutineContext)

    private var _isLoadingTracks = MutableLiveData(false)
    val isLoadingTracks: LiveData<Boolean>
        get() = _isLoadingTracks

    private var _bottomChooserState = MutableLiveData(EMPTY_BOTTOM_CHOOSER)
    val bottomChooserState: LiveData<BottomChooserState>
        get() = _bottomChooserState

    private var _sleepTimerChooserState = MutableLiveData(EMPTY_BOTTOM_CHOOSER)
    val sleepTimerChooserState: LiveData<BottomChooserState>
        get() = _sleepTimerChooserState

    private var _jumpForwardsIcon = MutableLiveData(makeJumpForwardsIcon())
    val jumpForwardsIcon: LiveData<Int>
        get() = _jumpForwardsIcon

    private var _jumpBackwardsIcon = MutableLiveData(makeJumpBackwardsIcon())
    val jumpBackwardsIcon: LiveData<Int>
        get() = _jumpBackwardsIcon

    private val prefsChangeListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                PrefsRepo.KEY_JUMP_FORWARD_SECONDS -> _jumpForwardsIcon.value = makeJumpForwardsIcon()
                PrefsRepo.KEY_JUMP_BACKWARD_SECONDS -> _jumpBackwardsIcon.value = makeJumpBackwardsIcon()
            }
        }

    private val networkObserver =
        Observer<Boolean> { isConnected ->
            // Hydration is local-only. A refresh is still allowed after an actual Media3 session
            // exists, but opening Now Playing must not resolve Plex solely to render saved state.
            val hasMediaSessionMetadata = runCatching {
                mediaServiceConnection.nowPlaying.value?.id?.isNullOrEmpty() == false
            }.getOrDefault(false)
            if (isConnected && hasMediaSessionMetadata) {
                audiobookId.value?.let {
                    refreshTracks(it)
                }
            }
        }

    private val playbackObserver =
        Observer<MediaMetadataCompat> { metadata ->
            if (metadata.id?.isEmpty() == false) {
                setAudiobook(metadata.id!!)
            }
        }

    private fun setAudiobook(trackId: String) {
        val previousAudiobookId = audiobook.value?.id ?: NO_AUDIOBOOK_FOUND_ID
        viewModelScope.launch(Injector.get().unhandledExceptionHandler()) {
            // only update [audiobookId] when we see a new audiobook
            val potentiallyNewAudiobookId = trackRepository.getBookIdForTrack(trackId)
            if (potentiallyNewAudiobookId != previousAudiobookId) {
                audiobookId.postValue(potentiallyNewAudiobookId)
            }
        }
    }

    init {
        restoredState.observeForever(restoredStateObserver)
        mediaServiceConnection.nowPlaying.observeForever(playbackObserver)
        plexConfig.isConnected.observeForever(networkObserver)
        audiobook.observeForever(storyCompletionBookObserver)

        // Listen for changes in SharedPreferences that could effect playback
        prefsRepo.registerPrefsListener(prefsChangeListener)
    }

    private fun refreshTracks(bookId: String) {
        if (bookId == NO_AUDIOBOOK_FOUND_ID) {
            return
        }
        viewModelScope.launch(Injector.get().unhandledExceptionHandler()) {
            try {
                // Only replace track view w/ loading view if we have no tracks
                if (tracks.value?.size == null) {
                    _isLoadingTracks.value = true
                }

                // Get the audiobook first to access libraryId
                val audiobookData = audiobook.value
                if (audiobookData == null) {
                    Timber.w("Cannot refresh tracks for $bookId: audiobook not loaded yet")
                    _isLoadingTracks.value = false
                    return@launch
                }

                val tracks = trackRepository.loadTracksForAudiobook(bookId, audiobookData.libraryId)
                if (tracks is Ok) {
                    bookRepository.updateTrackData(
                        bookId,
                        tracks.value.getProgress(),
                        tracks.value.getDuration(),
                        tracks.value.size,
                    )
                    bookRepository.syncAudiobook(audiobookData, tracks.value)
                }
                _isLoadingTracks.value = false
            } catch (e: Throwable) {
                Timber.e("Failed to load tracks for audiobook $bookId: $e")
                _isLoadingTracks.value = false
            }
        }
    }

    fun play() {
        Timber.i("[PlaybackInput] UI_PLAY_TAP surface=CURRENTLY_PLAYING")
        val audiobookData = audiobook.value
        val logicalBook =
            audiobookData?.takeIf { PlaybackInputPolicy.isPlayableMediaId(it.id) }
                ?: currentlyPlaying.currentBook()
        val hasLogicalNowPlaying = logicalBook != null
        val extras =
            Bundle().apply {
                putLong(KEY_START_TIME_TRACK_OFFSET, USE_SAVED_TRACK_PROGRESS)
                putString(KEY_SEEK_TO_TRACK_WITH_ID, ACTIVE_TRACK)
            }
        val playbackState = mediaServiceConnection.playbackState.value ?: EMPTY_PLAYBACK_STATE
        val metadata = mediaServiceConnection.nowPlaying.value
        Timber.i(
            "[PlaybackInput] PLAY_STATE " +
                "controllerReady=${mediaServiceConnection.isControllerReady} " +
                "mediaBrowserConnected=${mediaServiceConnection.mediaBrowser.isConnected} " +
                "transportControlsPresent=${mediaServiceConnection.transportControls != null} " +
                "state=${playbackState.state} " +
                "hasMetadata=${metadata?.description?.toString()?.isNotEmpty() == true} " +
                "mediaIdPresent=${metadata?.id?.isNullOrEmpty() == false} " +
                "hasLogicalNowPlaying=$hasLogicalNowPlaying",
        )

        if (!hasLogicalNowPlaying) {
            Timber.i("[PlaybackInput] PLAY_COMMAND_BLOCKED reason=NO_LOGICAL_NOW_PLAYING")
            _showUserMessage.postEvent("No audiobook is ready to play")
            return
        }

        continueListeningDismissalStore?.clear(logicalBook.id)

        val request =
            PendingPlayRequest(
                generation = ++playRequestGeneration,
                bookId = logicalBook!!.id.toString(),
                extras = extras,
            )
        when (
            PlaybackInputPolicy.decide(
                controllerReady = mediaServiceConnection.isControllerReady,
                playbackState = playbackState.state,
                hasLogicalNowPlaying = hasLogicalNowPlaying,
            )
        ) {
            PlaybackInputDecision.DEFER -> deferPlay(request)
            else -> dispatchPlay(request, playbackState.state, hasLogicalNowPlaying)
        }
    }

    private fun deferPlay(request: PendingPlayRequest) {
        if (pendingPlayRequest?.generation != request.generation) {
            pendingPlayReconnectAttempts = 0
        }
        pendingPlayRequest = request
        pendingPlayTimeoutJob?.cancel()
        Timber.i("[PlaybackInput] PLAY_COMMAND_DEFERRED reason=CONTROLLER_NOT_READY")

        if (!pendingPlayConnectionRequested) {
            pendingPlayConnectionRequested = true
            val viewModelReference = WeakReference(this)
            mediaServiceConnection.connect(
                onConnected = {
                    viewModelReference.get()?.dispatchPendingPlay()
                },
                onFailed = {
                    viewModelReference.get()?.failPendingPlay(request, "CONNECTION_FAILED")
                },
            )
        }

        pendingPlayTimeoutJob =
            viewModelScope.launch {
                delay(PENDING_PLAY_TIMEOUT_MS)
                if (pendingPlayRequest?.generation == request.generation) {
                    pendingPlayRequest = null
                    pendingPlayConnectionRequested = false
                    Timber.i("[PlaybackInput] PLAY_COMMAND_BLOCKED reason=CONTROLLER_TIMEOUT")
                    _showUserMessage.postEvent("Playback is not ready yet")
                }
            }
    }

    private fun dispatchPendingPlay() {
        pendingPlayConnectionRequested = false
        val request = pendingPlayRequest ?: return
        if (!mediaServiceConnection.isControllerReady) {
            if (pendingPlayReconnectAttempts >= MAX_PENDING_PLAY_RECONNECT_ATTEMPTS) {
                pendingPlayRequest = null
                pendingPlayTimeoutJob?.cancel()
                Timber.i("[PlaybackInput] PLAY_COMMAND_BLOCKED reason=CONTROLLER_NOT_READY_AFTER_RETRY")
                _showUserMessage.postEvent("Playback is not ready yet")
                return
            }
            pendingPlayReconnectAttempts++
            Timber.i(
                "[PlaybackInput] PLAY_COMMAND_DEFERRED " +
                    "reason=CONTROLLER_NOT_READY_AFTER_CONNECT " +
                    "retry=$pendingPlayReconnectAttempts",
            )
            pendingPlayConnectionRequested = true
            val viewModelReference = WeakReference(this)
            mediaServiceConnection.connect(
                onConnected = {
                    viewModelReference.get()?.dispatchPendingPlay()
                },
                onFailed = {
                    viewModelReference.get()?.failPendingPlay(request, "RECONNECT_FAILED")
                },
            )
            return
        }
        val playbackState = mediaServiceConnection.playbackState.value ?: EMPTY_PLAYBACK_STATE
        if (dispatchPlay(request, playbackState.state, hasLogicalNowPlaying = true)) {
            pendingPlayRequest = null
            pendingPlayTimeoutJob?.cancel()
            pendingPlayReconnectAttempts = 0
            Timber.i("[PlaybackInput] PLAY_DISPATCHED surface=CURRENTLY_PLAYING")
        } else if (!pendingPlayConnectionRequested) {
            // The controller can be invalidated between the readiness check and the binder call.
            // Retain this request for one clean reconnect, then fail deterministically.
            if (pendingPlayReconnectAttempts >= MAX_PENDING_PLAY_RECONNECT_ATTEMPTS) {
                pendingPlayRequest = null
                pendingPlayTimeoutJob?.cancel()
                Timber.i("[PlaybackInput] PLAY_COMMAND_BLOCKED reason=PLAY_DISPATCH_FAILED")
                _showUserMessage.postEvent("Playback is not ready yet")
            } else {
                pendingPlayReconnectAttempts++
                pendingPlayConnectionRequested = true
                Timber.i(
                    "[PlaybackInput] PLAY_COMMAND_DEFERRED " +
                        "reason=PLAY_DISPATCH_FAILED retry=$pendingPlayReconnectAttempts",
                )
                val viewModelReference = WeakReference(this)
                mediaServiceConnection.connect(
                    onConnected = {
                        viewModelReference.get()?.dispatchPendingPlay()
                    },
                    onFailed = {
                        viewModelReference.get()?.failPendingPlay(request, "DISPATCH_RECONNECT_FAILED")
                    },
                )
            }
        }
    }

    private fun failPendingPlay(
        request: PendingPlayRequest,
        reason: String,
    ) {
        if (pendingPlayRequest?.generation != request.generation) return
        pendingPlayRequest = null
        pendingPlayConnectionRequested = false
        pendingPlayTimeoutJob?.cancel()
        Timber.i("[PlaybackInput] PLAY_COMMAND_BLOCKED reason=$reason")
        _showUserMessage.postEvent("Playback is not ready yet")
    }

    private fun dispatchPlay(
        request: PendingPlayRequest,
        playbackState: Int,
        hasLogicalNowPlaying: Boolean,
    ): Boolean {
        if (!PlaybackInputPolicy.isPlayableMediaId(request.bookId)) {
            Timber.i("[PlaybackInput] PLAY_COMMAND_BLOCKED reason=NO_VALID_MEDIA_ID")
            return true
        }
        return when (
            PlaybackInputPolicy.decide(
                controllerReady = mediaServiceConnection.isControllerReady,
                playbackState = playbackState,
                hasLogicalNowPlaying = hasLogicalNowPlaying,
            )
        ) {
            PlaybackInputDecision.PAUSE -> mediaServiceConnection.sendPause()
            PlaybackInputDecision.PLAY -> mediaServiceConnection.sendPlay()
            PlaybackInputDecision.RECONSTRUCT ->
                mediaServiceConnection.sendPlayFromMediaId(request.bookId, request.extras)
            PlaybackInputDecision.BLOCK ->
                run {
                    Timber.i("[PlaybackInput] PLAY_COMMAND_BLOCKED reason=NO_LOGICAL_NOW_PLAYING")
                    true
                }
            PlaybackInputDecision.DEFER ->
                run {
                    Timber.i("[PlaybackInput] PLAY_COMMAND_BLOCKED reason=CONTROLLER_LOST")
                    false
                }
        }
    }

    private fun pausePlay(
        bookId: String,
        startTimeOffset: Long = USE_SAVED_TRACK_PROGRESS,
        forcePlay: Boolean = false,
        trackId: String = ACTIVE_TRACK,
    ) {
        val extras =
            Bundle().apply {
                putLong(KEY_START_TIME_TRACK_OFFSET, startTimeOffset)
                putString(KEY_SEEK_TO_TRACK_WITH_ID, trackId)
            }
        val state = mediaServiceConnection.playbackState.value ?: EMPTY_PLAYBACK_STATE
        if (forcePlay) {
            if (!mediaServiceConnection.isControllerReady) {
                Timber.i("[PlaybackInput] PLAY_COMMAND_BLOCKED reason=CONTROLLER_NOT_READY_FOR_CHAPTER")
            } else {
                mediaServiceConnection.sendPlayFromMediaId(bookId, extras)
            }
            return
        }
        dispatchPlay(
            PendingPlayRequest(++playRequestGeneration, bookId, extras),
            state.state,
            bookId != EMPTY_AUDIOBOOK.id,
        )
    }

    fun skipToNext() {
        skipToChapter(SKIP_TO_NEXT, forward = true)
    }

    fun skipToPrevious() {
        skipToChapter(SKIP_TO_PREVIOUS, forward = false)
    }

    private fun skipToChapter(
        action: PlaybackStateCompat.CustomAction,
        forward: Boolean,
    ) {
        val transportControls = mediaServiceConnection.transportControls
        mediaServiceConnection.let { connection ->
            if (connection.nowPlaying.value != NOTHING_PLAYING) {
                // Service will be alive, so we can let it handle the action
                Timber.i("Seeking!")
                transportControls?.sendCustomAction(action, null)
            } else {
                val currentChapterIndex =
                    currentlyPlaying.book.value.chapters.indexOf(
                        currentlyPlaying.chapter.value,
                    )
                var skipToChapterIndex: Int
                if (forward) {
                    skipToChapterIndex = currentChapterIndex + 1
                    if (skipToChapterIndex < currentlyPlaying.book.value.chapters.size) {
                        persistChapterNavigation(ChapterNavigationDirection.NEXT)
                    } else {
                        val toast =
                            Toast.makeText(
                                Injector.get().applicationContext(),
                                R.string.skip_forwards_reached_last_chapter,
                                Toast.LENGTH_LONG,
                            )
                        toast.setGravity(Gravity.BOTTOM, 0, 200)
                        toast.show()
                    }
                } else {
                    persistChapterNavigation(ChapterNavigationDirection.PREVIOUS)
                }
            }
        }
    }

    /**
     * Applies chapter navigation to the durable paused state when the media service is not
     * running. This avoids turning a restored Now Playing command into an implicit playBook call.
     */
    private fun persistChapterNavigation(direction: ChapterNavigationDirection) {
        val book = currentlyPlaying.book.value
        val currentTrack = currentlyPlaying.track.value
        val trackList = tracks.value.orEmpty()
        Timber.i("[ChapterNav] COMMAND direction=$direction")
        Timber.i(
            "[ChapterNav] CURRENT track=${currentTrack.id.substringAfterLast(':')} " +
                "positionMs=${currentTrack.progress} chapter=${currentlyPlaying.chapter.value.title} " +
                "chapterPositionMs=${(currentTrack.progress - currentlyPlaying.chapter.value.startTimeOffset).coerceAtLeast(0L)} " +
                "source=${if (currentTrack.cached) "LocalFile" else "RemoteUrl"}",
        )
        val decision = CanonicalChapterNavigator.decide(
            chapters = book.chapters,
            tracks = trackList,
            currentTrackId = currentTrack.id,
            currentTrackPositionMs = currentTrack.progress,
            direction = direction,
            currentChapter = currentlyPlaying.chapter.value,
        ) ?: return
        Timber.i(
            "[ChapterNav] DECISION direction=$direction currentOrdinal=${decision.currentOrdinal} " +
                "targetOrdinal=${decision.targetOrdinal} target=${decision.targetChapter.title} " +
                "sameTrack=${decision.sameTrack} playerState=PAUSED",
        )
        ChapterTimelineDiagnostics.navigationDecision(
            bookId = book.id,
            action = direction.name,
            currentPositionMs = currentTrack.progress,
            decision = decision,
        )
        Timber.i(
            "[ChapterNav] SEEK targetTrack=${decision.targetTrackId.substringAfterLast(':')} " +
                "targetPositionMs=${decision.targetTrackPositionMs} sameTrack=${decision.sameTrack} " +
                "source=${if (trackList.getOrNull(decision.targetTrackIndex)?.cached == true) "LocalFile" else "RemoteUrl"}",
        )
        viewModelScope.launch(Injector.get().unhandledExceptionHandler()) {
            val now = System.currentTimeMillis()
            val targetTrack = trackList.getOrNull(decision.targetTrackIndex)
            val validation =
                targetTrack?.let {
                    ProgressWritePolicy.validate(
                        expectedTrackId = it.id,
                        trackId = decision.targetTrackId,
                        bookId = book.id,
                        trackPositionMs = decision.targetTrackPositionMs,
                        trackDurationMs = it.duration,
                        bookPositionMs = decision.targetBookPositionMs,
                        bookDurationMs = trackList.getDuration(),
                        provenance = ProgressPositionProvenance.EXPLICIT_USER_NAVIGATION,
                    )
                }
            if (validation == null || !validation.accepted) {
                ProgressDiagnostics.record(
                    event = "POSITION_WRITE_REJECTED",
                    trackId = decision.targetTrackId,
                    bookId = book.id,
                    positionMs = decision.targetTrackPositionMs,
                    reason = validation?.reason ?: "TARGET_TRACK_UNAVAILABLE",
                    provenance = ProgressPositionProvenance.EXPLICIT_USER_NAVIGATION.name,
                )
                return@launch
            }
            trackRepository.updateTrackProgress(
                decision.targetTrackPositionMs,
                decision.targetTrackId,
                now,
            )
            bookRepository.updateProgress(book.id, now, decision.targetBookPositionMs)
            playbackStateController?.updatePosition(decision.targetTrackIndex, decision.targetTrackPositionMs)
            Timber.i("[ChapterNav] COMPLETE target=${decision.targetChapter.title}")
        }
    }

    fun makeJumpForwardsIcon(): Int {
        return when (prefsRepo.jumpForwardSeconds) {
            10L -> R.drawable.ic_forward_10_white
            15L -> R.drawable.ic_forward_15_white
            20L -> R.drawable.ic_forward_20_white
            30L -> R.drawable.ic_forward_30_white
            60L -> R.drawable.ic_forward_60_white
            90L -> R.drawable.ic_forward_90_white
            else -> R.drawable.ic_forward_30_white
        }
    }

    fun makeJumpBackwardsIcon(): Int {
        return when (prefsRepo.jumpBackwardSeconds) {
            10L -> R.drawable.ic_replay_10_white
            15L -> R.drawable.ic_replay_15_white
            20L -> R.drawable.ic_replay_20_white
            30L -> R.drawable.ic_replay_30_white
            60L -> R.drawable.ic_replay_60_white
            90L -> R.drawable.ic_replay_90_white
            else -> R.drawable.ic_replay_10_white
        }
    }

    fun skipForwards() {
        seekRelative(makeSkipForward(prefsRepo), prefsRepo.jumpForwardSeconds * MILLIS_PER_SECOND)
    }

    fun skipBackwards() {
        seekRelative(
            makeSkipBackward(prefsRepo),
            prefsRepo.jumpBackwardSeconds * MILLIS_PER_SECOND * -1,
        )
    }

    private fun seekRelative(
        action: PlaybackStateCompat.CustomAction,
        offset: Long,
    ) {
        val transportControls = mediaServiceConnection.transportControls
        mediaServiceConnection.let { connection ->
            if (connection.nowPlaying.value != NOTHING_PLAYING) {
                // Service will be alive, so we can let it handle the action
                Timber.i("Seeking!")
                transportControls?.sendCustomAction(action, null)
            } else {
                Timber.i("Updating DB progress!")
                tracks.observeOnce { _tracks ->
                    viewModelScope.launch(Injector.get().unhandledExceptionHandler()) {
                        if (_tracks.isEmpty()) return@launch
                        val manager = TrackListStateManager()
                        manager.trackList = _tracks
                        manager.seekToActiveTrack()
                        manager.seekByRelative(offset)
                        val updatedTrack = _tracks[manager.currentTrackIndex]
                        val book = currentlyPlaying.book.value
                        val validation =
                            ProgressWritePolicy.validate(
                                expectedTrackId = updatedTrack.id,
                                trackId = updatedTrack.id,
                                bookId = book.id,
                                trackPositionMs = manager.currentTrackProgress,
                                trackDurationMs = updatedTrack.duration,
                                bookPositionMs = _tracks.getTrackStartTime(updatedTrack) + manager.currentTrackProgress,
                                bookDurationMs = _tracks.getDuration(),
                                provenance = ProgressPositionProvenance.EXPLICIT_USER_NAVIGATION,
                            )
                        if (!validation.accepted) {
                            ProgressDiagnostics.record(
                                event = "POSITION_WRITE_REJECTED",
                                trackId = updatedTrack.id,
                                bookId = book.id,
                                positionMs = manager.currentTrackProgress,
                                reason = validation.reason,
                                provenance = ProgressPositionProvenance.EXPLICIT_USER_NAVIGATION.name,
                            )
                            return@launch
                        }
                        trackRepository.updateTrackProgress(
                            manager.currentTrackProgress,
                            updatedTrack.id,
                            System.currentTimeMillis(),
                        )
                    }
                }
            }
        }
    }

    /** Jumps to a given track with [MediaItemTrack.id] == [trackId] */
    fun jumpToChapter(
        startTimeOffset: Long = 0,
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
                                FormattableString.yes ->
                                    jumpToChapter(
                                        startTimeOffset,
                                        trackId,
                                        true,
                                    )
                                FormattableString.no -> Unit
                                else -> throw NoWhenBranchMatchedException()
                            }
                            hideOptionsMenu()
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
                    targetStartMs = startTimeOffset,
                )
                pausePlay(
                    book.id.toString(),
                    startTimeOffset = startTimeOffset,
                    trackId = trackId,
                    forcePlay = true,
                )
            }
        }
        if (mediaServiceConnection.isConnected.value != true) {
            mediaServiceConnection.connect(onConnected = jumpToChapterAction)
        } else {
            jumpToChapterAction()
        }
    }

    fun showSleepTimerOptions() {
        val title =
            if (isSleepTimerActive.value != true) {
                FormattableString.from(R.string.sleep_timer)
            } else {
                FormattableString.ResourceString(
                    R.string.sleep_timer_active_title,
                    placeHolderStrings = listOf(sleepTimerTimeRemainingString.value ?: "<Error>"),
                )
            }
        val options =
            if (isSleepTimerActive.value == true) {
                listOf(
                    FormattableString.from(R.string.sleep_timer_append),
                    FormattableString.from(R.string.sleep_timer_duration_end_of_chapter),
                    FormattableString.from(R.string.cancel),
                )
            } else {
                listOf(
                    FormattableString.from(R.string.sleep_timer_duration_5_minutes),
                    FormattableString.from(R.string.sleep_timer_duration_15_minutes),
                    FormattableString.from(R.string.sleep_timer_duration_30_minutes),
                    FormattableString.from(R.string.sleep_timer_duration_40_minutes),
                    FormattableString.from(R.string.sleep_timer_duration_60_minutes),
                    FormattableString.from(R.string.sleep_timer_duration_90_minutes),
                    FormattableString.from(R.string.sleep_timer_duration_120_minutes),
                    FormattableString.from(R.string.sleep_timer_duration_end_of_chapter),
                )
            }
        val listener =
            object : BottomChooserListener {
                override fun onItemClicked(formattableString: FormattableString) {
                    check(formattableString is FormattableString.ResourceString)

                    val actionPair: Pair<SleepTimerAction, Long> =
                        when (formattableString.stringRes) {
                            R.string.sleep_timer_duration_5_minutes -> {
                                val duration = 5 * SECONDS_PER_MINUTE * MILLIS_PER_SECOND
                                BEGIN to duration
                            }
                            R.string.sleep_timer_duration_15_minutes -> {
                                val duration = 15 * SECONDS_PER_MINUTE * MILLIS_PER_SECOND
                                BEGIN to duration
                            }
                            R.string.sleep_timer_duration_30_minutes -> {
                                val duration = 30 * SECONDS_PER_MINUTE * MILLIS_PER_SECOND
                                BEGIN to duration
                            }
                            R.string.sleep_timer_duration_40_minutes -> {
                                val duration = 40 * SECONDS_PER_MINUTE * MILLIS_PER_SECOND
                                BEGIN to duration
                            }
                            R.string.sleep_timer_duration_60_minutes -> {
                                val duration = 60 * SECONDS_PER_MINUTE * MILLIS_PER_SECOND
                                BEGIN to duration
                            }
                            R.string.sleep_timer_duration_90_minutes -> {
                                val duration = 90 * SECONDS_PER_MINUTE * MILLIS_PER_SECOND
                                BEGIN to duration
                            }
                            R.string.sleep_timer_duration_120_minutes -> {
                                val duration = 120 * SECONDS_PER_MINUTE * MILLIS_PER_SECOND
                                BEGIN to duration
                            }
                            R.string.sleep_timer_duration_end_of_chapter -> {
                                val duration =
                                    (
                                        (
                                            (chapterDuration.value ?: 0L) - (
                                                chapterProgress.value
                                                    ?: 0L
                                            )
                                        ) / prefsRepo.playbackSpeed
                                    ).toLong()
                                BEGIN to duration
                            }
                            R.string.sleep_timer_append -> {
                                val additionalTime = 5 * SECONDS_PER_MINUTE * MILLIS_PER_SECOND
                                EXTEND to additionalTime
                            }
                            R.string.cancel -> {
                                setSleepTimerTitle(FormattableString.from(R.string.sleep_timer))
                                CANCEL to 0L
                            }
                            else -> throw NoWhenBranchMatchedException(
                                "Unknown duration picked for sleep timer",
                            )
                        }
                    hideSleepTimerChooser()
                    val sleepTimerIntent =
                        Intent(SleepTimer.ACTION_SLEEP_TIMER_CHANGE).apply {
                            putExtra(ARG_SLEEP_TIMER_ACTION, actionPair.first)
                            putExtra(ARG_SLEEP_TIMER_DURATION_MILLIS, actionPair.second)
                        }
                    localBroadcastManager.sendBroadcast(sleepTimerIntent)
                }

                override fun onChooserClosed(wasBackgroundClicked: Boolean) {
                    if (wasBackgroundClicked) {
                        hideSleepTimerChooser()
                    }
                }
            }

        _sleepTimerChooserState.postValue(
            BottomChooserState(
                title = title,
                options = options,
                listener = listener,
                shouldShow = true,
            ),
        )
    }

    fun showPlaybackSpeedChooser() {
        if (!prefsRepo.isPremium) {
            _showUserMessage.postEvent("Error: variable playback speed is a premium feature")
            return
        }
        _showModalBottomSheetSpeedChooser.postEvent(Unit)
    }

    private fun hideSleepTimerChooser() {
        _sleepTimerChooserState.postValue(
            _sleepTimerChooserState.value?.copy(shouldShow = false) ?: EMPTY_BOTTOM_CHOOSER,
        )
    }

    private fun hideOptionsMenu() {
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

    val onUpdateSleepTimer =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context?,
                intent: Intent?,
            ) {
                if (intent == null || !intent.hasExtra(ARG_SLEEP_TIMER_DURATION_MILLIS)) {
                    return
                }
                val timeLeftMillis = intent.getLongExtra(ARG_SLEEP_TIMER_DURATION_MILLIS, 0L)
                val action = intent.getSerializableExtra(ARG_SLEEP_TIMER_ACTION) as? SleepTimerAction
                if (action == PAUSE_DECISION_REQUIRED) {
                    _sleepTimerPauseDecision.postEvent(timeLeftMillis)
                    return
                }
                val shouldSleepSleepTimerBeActive = timeLeftMillis > 0L
                _isSleepTimerActive.postValue(shouldSleepSleepTimerBeActive)
                sleepTimerTimeRemaining.value = timeLeftMillis

                if (shouldSleepSleepTimerBeActive) {
                    setSleepTimerTitle(
                        FormattableString.ResourceString(
                            stringRes = R.string.sleep_timer_active_title,
                            placeHolderStrings =
                                listOf(
                                    sleepTimerTimeRemainingString.value ?: "<Error>",
                                ),
                        ),
                    )
                } else {
                    setSleepTimerTitle(FormattableString.from(R.string.sleep_timer))
                }
            }
        }

    private fun setSleepTimerTitle(formattableString: FormattableString) {
        _sleepTimerChooserState.postValue(
            _sleepTimerChooserState.value?.copy(title = formattableString) ?: EMPTY_BOTTOM_CHOOSER,
        )
    }

    override fun onCleared() {
        pendingPlayTimeoutJob?.cancel()
        pendingPlayRequest = null
        pendingPlayConnectionRequested = false
        restoredState.removeObserver(restoredStateObserver)
        mediaServiceConnection.nowPlaying.removeObserver(playbackObserver)
        prefsRepo.unregisterPrefsListener(prefsChangeListener)
        plexConfig.isConnected.removeObserver(networkObserver)
        audiobook.removeObserver(storyCompletionBookObserver)
        super.onCleared()
    }

    fun seekTo(percentProgress: Double) {
        val id: String = audiobookId.value ?: NO_AUDIOBOOK_FOUND_ID
        if (currentChapter.value == EMPTY_CHAPTER) {
            // Seeking by track length
            currentTrack.value?.let { curr ->
                val extras =
                    Bundle().apply {
                        putString(KEY_SEEK_TO_TRACK_WITH_ID, curr.id)
                    }
                if (PlaybackInputPolicy.isPlayableMediaId(id)) {
                    mediaServiceConnection.sendPlayFromMediaId(id, extras)
                } else {
                    Timber.i("[PlaybackInput] PLAY_COMMAND_BLOCKED reason=NO_VALID_MEDIA_ID")
                }
            }
        } else {
            // Seeking by chapter length
            currentChapter.value?.let { chapter ->
                // Send chapter-relative position (onSeekTo will add the offset)
                val chapterDuration = chapter.endTimeOffset - chapter.startTimeOffset
                val chapterRelativePosition = (percentProgress * chapterDuration).toLong()
                mediaServiceConnection.transportControls?.seekTo(chapterRelativePosition)
            }
        }
        viewModelScope.launch {
            kotlinx.coroutines.delay(1500L)
            _isSliding = false
        }
    }

    companion object {
        private const val PENDING_PLAY_TIMEOUT_MS = 5_000L
        private const val MAX_PENDING_PLAY_RECONNECT_ATTEMPTS = 1

        /** Minimal and maximal allowed playback speed. */
        const val PLAYBACK_SPEED_MIN = 0.5f
        const val PLAYBACK_SPEED_DEFAULT = 1.0f
        const val PLAYBACK_SPEED_MAX = 3.0f
    }
}
