package local.oss.chronicle.application

import androidx.lifecycle.*
import local.oss.chronicle.application.MainActivityViewModel.BottomSheetState.*
import local.oss.chronicle.data.sources.plex.IPlexLoginRepo
import local.oss.chronicle.data.sources.plex.IPlexLoginRepo.LoginState.LOGGED_IN_FULLY
import local.oss.chronicle.features.currentlyplaying.NowPlayingIntent
import local.oss.chronicle.features.currentlyplaying.NowPlayingPresentation
import local.oss.chronicle.features.currentlyplaying.toNowPlayingPresentation
import local.oss.chronicle.features.player.MediaServiceConnection
import local.oss.chronicle.features.player.isPlaying
import local.oss.chronicle.features.player.PlaybackStateController
import local.oss.chronicle.util.Event
import local.oss.chronicle.util.postEvent
import timber.log.Timber
import javax.inject.Inject

class MainActivityViewModel(
    loginRepo: IPlexLoginRepo,
    private val mediaServiceConnection: MediaServiceConnection,
    playbackStateController: PlaybackStateController,
) : ViewModel(), MainActivity.CurrentlyPlayingInterface {
    @Suppress("UNCHECKED_CAST")
    class Factory
        @Inject
        constructor(
            private val loginRepo: IPlexLoginRepo,
            private val mediaServiceConnection: MediaServiceConnection,
            private val playbackStateController: PlaybackStateController,
        ) : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                if (modelClass.isAssignableFrom(MainActivityViewModel::class.java)) {
                    return MainActivityViewModel(
                        loginRepo,
                        mediaServiceConnection,
                        playbackStateController,
                    ) as T
                } else {
                    throw IllegalArgumentException(
                        "Cannot instantiate $modelClass from MainActivityViewModel.Factory",
                    )
                }
            }
        }

    /** The status of the bottom sheet which contains "currently playing" info */
    enum class BottomSheetState {
        COLLAPSED,
        HIDDEN,
        EXPANDED,
    }

    val isLoggedIn =
        loginRepo.loginEvent.map {
            it.peekContent() == LOGGED_IN_FULLY
        }

    private var _currentlyPlayingLayoutState = MutableLiveData(HIDDEN)
    val currentlyPlayingLayoutState: LiveData<BottomSheetState>
        get() = _currentlyPlayingLayoutState

    /** The only display-state stream consumed by the activity-owned mini-player. */
    val nowPlayingPresentation: LiveData<NowPlayingPresentation> =
        playbackStateController.state
            .asLiveData()
            .map { state -> state.toNowPlayingPresentation() }

    private var _errorMessage = MutableLiveData<Event<String>>()
    val errorMessage: LiveData<Event<String>>
        get() = _errorMessage

    /**
     * React to clicks on the "currently playing" modal, which is shown at the bottom of the
     * R.layout.activity_main view when media is active (can be playing or paused)
     */
    fun handleNowPlayingIntent(intent: NowPlayingIntent) {
        when (intent) {
            NowPlayingIntent.TogglePlayPause -> pausePlayButtonClicked()
            NowPlayingIntent.OpenNowPlaying -> maximizeCurrentlyPlaying()
        }
    }

    fun pausePlayButtonClicked() {
        Timber.i(
            "[PlaybackInput] PLAY_REQUESTED surface=MINI_PLAYER " +
                "controllerReady=${mediaServiceConnection.isControllerReady}",
        )
        if (!mediaServiceConnection.isControllerReady) {
            Timber.i("[PlaybackInput] PLAY_COMMAND_DEFERRED reason=SESSION_NOT_READY surface=MINI_PLAYER")
            mediaServiceConnection.connect(
                onConnected = this::pausePlay,
                onFailed = {
                    Timber.i("[PlaybackInput] PLAY_COMMAND_BLOCKED reason=CONNECTION_FAILED surface=MINI_PLAYER")
                    showUserMessage("Playback is not ready yet")
                },
            )
        } else {
            pausePlay()
        }
    }

    override fun onCleared() {
        Timber.i("[PlaybackLifecycle] MEDIA_CONNECTION_OWNER_CLEARED")
        mediaServiceConnection.disconnect()
        super.onCleared()
    }

    private fun pausePlay() {
        if (!mediaServiceConnection.isControllerReady) {
            Timber.i("[PlaybackInput] PLAY_COMMAND_BLOCKED reason=SESSION_NOT_READY surface=MINI_PLAYER")
            return
        }
        mediaServiceConnection.playbackState.value?.let { playbackState ->
            if (playbackState.isPlaying) {
                Timber.i("Pausing!")
                if (mediaServiceConnection.sendPause()) {
                    Timber.i("[PlaybackInput] PLAY_DISPATCHED surface=MINI_PLAYER command=PAUSE")
                }
            } else {
                Timber.i("Playing!")
                if (mediaServiceConnection.sendPlay()) {
                    Timber.i("[PlaybackInput] PLAY_DISPATCHED surface=MINI_PLAYER command=PLAY")
                }
            }
        }
    }

    override fun setBottomSheetState(state: BottomSheetState) {
        _currentlyPlayingLayoutState.postValue(state)
    }

    fun showUserMessage(errorMessage: String) {
        Timber.i("Showing error message: $errorMessage")
        _errorMessage.postEvent(errorMessage)
    }

    /** Minimize the currently playing modal/overlay if it is expanded */
    fun minimizeCurrentlyPlaying() {
        if (currentlyPlayingLayoutState.value == EXPANDED) {
            _currentlyPlayingLayoutState.postValue(COLLAPSED)
        }
    }

    /** Maximize the currently playing modal/overlay if it is visible, but not expanded yet */
    fun maximizeCurrentlyPlaying() {
        if (currentlyPlayingLayoutState.value != EXPANDED) {
            _currentlyPlayingLayoutState.postValue(EXPANDED)
        }
    }

    fun onCurrentlyPlayingHandleDragged() {
        if (currentlyPlayingLayoutState.value == COLLAPSED) {
            _currentlyPlayingLayoutState.postValue(EXPANDED)
        }
    }
}
