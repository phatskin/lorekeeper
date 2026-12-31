package local.oss.chronicle.features.player

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.support.v4.media.session.MediaControllerCompat
import android.support.v4.media.session.MediaSessionCompat
import android.view.KeyEvent
import android.view.KeyEvent.*
import androidx.core.content.IntentCompat
import androidx.lifecycle.Observer
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.github.michaelbull.result.Ok
import kotlinx.coroutines.*
import local.oss.chronicle.BuildConfig
import local.oss.chronicle.architecture.MigrationBaselineCounters
import local.oss.chronicle.application.Injector
import local.oss.chronicle.application.MILLIS_PER_SECOND
import local.oss.chronicle.data.local.IBookRepository
import local.oss.chronicle.data.local.ITrackRepository
import local.oss.chronicle.data.local.ITrackRepository.Companion.TRACK_NOT_FOUND
import local.oss.chronicle.data.local.PrefsRepo
import local.oss.chronicle.data.model.*
import local.oss.chronicle.data.sources.plex.IPlexLoginRepo
import local.oss.chronicle.data.sources.plex.IPlexLoginRepo.LoginState.*
import local.oss.chronicle.data.sources.plex.ICachedFileManager
import local.oss.chronicle.data.sources.plex.PlexConfig
import local.oss.chronicle.data.sources.plex.RemotePlaybackTiming
import local.oss.chronicle.data.sources.plex.RemotePlaybackTrackContext
import local.oss.chronicle.data.sources.plex.LocalPlaybackTraceContext
import local.oss.chronicle.data.sources.plex.PlexPrefsRepo
import local.oss.chronicle.data.sources.plex.SchemeAwarePlaybackDataSourceFactory
import local.oss.chronicle.data.sources.plex.model.getDuration
import local.oss.chronicle.features.currentlyplaying.CurrentlyPlaying
import local.oss.chronicle.features.player.MediaPlayerService.Companion.ACTIVE_TRACK
import local.oss.chronicle.features.player.MediaPlayerService.Companion.KEY_SEEK_TO_TRACK_WITH_ID
import local.oss.chronicle.features.player.MediaPlayerService.Companion.KEY_START_TIME_TRACK_OFFSET
import local.oss.chronicle.features.player.MediaPlayerService.Companion.USE_SAVED_TRACK_PROGRESS
import local.oss.chronicle.injection.scopes.ServiceScope
import timber.log.Timber
import javax.inject.Inject
import java.util.concurrent.atomic.AtomicLong

@ExperimentalCoroutinesApi
@ServiceScope
class AudiobookMediaSessionCallback
    @Inject
    constructor(
        private val plexPrefsRepo: PlexPrefsRepo,
        private val prefsRepo: PrefsRepo,
        private val plexConfig: PlexConfig,
        private val plexLoginRepo: IPlexLoginRepo,
        private val mediaController: MediaControllerCompat,
        private val dataSourceFactory: local.oss.chronicle.data.sources.plex.PlexHttpDataSourceFactory,
        private val trackRepository: ITrackRepository,
        private val bookRepository: IBookRepository,
        private val serviceScope: CoroutineScope,
        private val trackListStateManager: TrackListStateManager,
        private val foregroundServiceController: ForegroundServiceController,
        private val serviceController: ServiceController,
        private val errorReporter: IPlaybackErrorReporter,
        private val mediaSession: MediaSessionCompat,
        private val appContext: Context,
        private val currentlyPlaying: CurrentlyPlaying,
        private val progressUpdater: ProgressUpdater,
        private val sleepTimer: SleepTimer,
        private val playbackUrlResolver: local.oss.chronicle.data.sources.plex.PlaybackUrlResolver,
        private val playbackStateController: PlaybackStateController,
        private val coroutineExceptionHandler: CoroutineExceptionHandler,
        private val voiceCommandBridgeAudio: VoiceCommandBridgeAudio,
        private val plexProgressReporter: local.oss.chronicle.data.sources.plex.PlexProgressReporter,
        private val playbackSourcePlanner: PlaybackSourcePlanner = PlaybackSourcePlanner(prefsRepo),
        private val playbackSourceRegistry: PlaybackSourceRegistry = PlaybackSourceRegistry(),
        private val plexPlaybackSessionStarter: PlexPlaybackSessionStarter =
            PlexPlaybackSessionStarter(plexProgressReporter, serviceScope),
        defaultPlayer: ExoPlayer,
        private val cachedFileManager: ICachedFileManager? = null,
    ) : MediaSessionCompat.Callback() {
        // Default to ExoPlayer to prevent having a nullable field
        var currentPlayer: Player = defaultPlayer

        /**
         * Timestamp (in milliseconds) when a voice command was received via onPlayFromSearch().
         * Used to measure voice command latency. Null when no voice command is pending.
         */
        var voiceCommandStartTime: Long? = null

        private val playbackRequestCounter = AtomicLong(0L)
        private var playbackStartTiming: PlaybackStartTiming? = null
        private val playbackStartCoordinator = PlaybackStartCoordinator()

        companion object {
            const val ACTION_SEEK = "seek"
            const val OFFSET_MS = "offset"

            // Timeout for resuming from empty state
            private const val RESUME_TIMEOUT_MILLIS = 10_000L // 10 seconds
            private const val REMOTE_SOURCE_RESOLVE_TIMEOUT_MILLIS = 15_000L
        }

        fun markPlaybackFirstReady() {
            playbackStartTiming?.firstReady()
        }

        fun markPlaybackPlayerReady() {
            playbackStartTiming?.playerReady()
        }

        fun markPlaybackPlaying() {
            playbackStartTiming?.playing()
            playbackStartTiming?.audioOutputStartedProxy()
        }

        fun markPlaybackPlayWhenReady(playWhenReady: Boolean, reason: Int) {
            playbackStartTiming?.mark(
                "MEDIA3_PLAY_WHEN_READY_CHANGED",
                "playWhenReady=$playWhenReady reason=$reason",
            )
        }

        fun markPlaybackTrackFormat(detail: String) {
            playbackStartTiming?.mark("MEDIA3_TRACK_FORMAT", detail)
        }

        fun markPlaybackAnalytics(event: String, detail: String? = null) {
            playbackStartTiming?.mark(event, detail)
        }

        /**
         * Detects whether a command originates from an Android Auto voice command.
         *
         * This is critical for determining when to trigger bridge audio. We ONLY want to
         * speak TTS for actual voice commands from Android Auto, not for:
         * - Regular UI playback (taps in the app)
         * - Resume from notification
         * - Bluetooth media button presses
         * - Android Auto UI taps (browsing and selecting from lists)
         *
         * The primary indicator is [voiceCommandStartTime] being non-null, which is set
         * in [onPlayFromSearch] - the method that ONLY gets called for voice commands.
         *
         * @return true if this is an Android Auto voice command requiring bridge audio
         */
        private fun isAndroidAutoVoiceCommand(): Boolean {
            // voiceCommandStartTime is ONLY set in onPlayFromSearch(), which is the
            // MediaSession callback specifically for voice search commands.
            // If it's null, this is NOT a voice command.
            return voiceCommandStartTime != null
        }

        /**
         * Checks if the user is authenticated and in the LOGGED_IN_FULLY state.
         * If not, sets an appropriate error via MediaPlayerService and returns false.
         *
         * @return true if authentication is valid, false otherwise
         */
        private fun checkAuthenticationOrError(): Boolean {
            val loginState = plexLoginRepo.loginEvent.value?.peekContent()

            return when (loginState) {
                NOT_LOGGED_IN -> {
                    onSetPlaybackError(
                        android.support.v4.media.session.PlaybackStateCompat.ERROR_CODE_AUTHENTICATION_EXPIRED,
                        appContext.getString(local.oss.chronicle.R.string.auto_access_error_not_logged_in),
                    )
                    false
                }
                LOGGED_IN_NO_SERVER_CHOSEN -> {
                    onSetPlaybackError(
                        android.support.v4.media.session.PlaybackStateCompat.ERROR_CODE_NOT_SUPPORTED,
                        appContext.getString(local.oss.chronicle.R.string.auto_access_error_no_server_chosen),
                    )
                    false
                }
                LOGGED_IN_NO_USER_CHOSEN -> {
                    onSetPlaybackError(
                        android.support.v4.media.session.PlaybackStateCompat.ERROR_CODE_NOT_SUPPORTED,
                        appContext.getString(local.oss.chronicle.R.string.auto_access_error_no_user_chosen),
                    )
                    false
                }
                LOGGED_IN_NO_LIBRARY_CHOSEN -> {
                    onSetPlaybackError(
                        android.support.v4.media.session.PlaybackStateCompat.ERROR_CODE_NOT_SUPPORTED,
                        appContext.getString(local.oss.chronicle.R.string.auto_access_error_no_library_chosen),
                    )
                    false
                }
                LOGGED_IN_FULLY -> true
                else -> {
                    onSetPlaybackError(
                        android.support.v4.media.session.PlaybackStateCompat.ERROR_CODE_APP_ERROR,
                        "Please open Lorekeeper on the phone to complete setup",
                    )
                    false
                }
            }
        }

        /**
         * Checks authentication for voice commands and provides TTS feedback on errors.
         * This variant is used in onPlayFromSearch to provide immediate audio feedback
         * when authentication fails during a voice command.
         *
         * **CRITICAL FIX**: When bridge audio is enabled, TTS is spoken FIRST, and the error
         * state is set AFTER TTS completes (or after 3 second timeout). This prevents Android Auto
         * from canceling the audio session before the user hears the error message.
         *
         * @return true if authentication is valid, false otherwise
         */
        private fun checkAuthenticationOrErrorWithVoiceFeedback(): Boolean {
            val loginState = plexLoginRepo.loginEvent.value?.peekContent()
            val shouldPlayBridgeAudio = prefsRepo.bridgeAudioEnabled

            return when (loginState) {
                NOT_LOGGED_IN -> {
                    val errorMessage = appContext.getString(local.oss.chronicle.R.string.error_not_logged_in_voice)
                    if (shouldPlayBridgeAudio) {
                        // Speak FIRST, then set error state AFTER TTS completes
                        voiceCommandBridgeAudio.speakErrorMessage(errorMessage) {
                            onSetPlaybackError(
                                android.support.v4.media.session.PlaybackStateCompat.ERROR_CODE_AUTHENTICATION_EXPIRED,
                                appContext.getString(local.oss.chronicle.R.string.auto_access_error_not_logged_in),
                            )
                        }
                    } else {
                        // No bridge audio - set error immediately
                        onSetPlaybackError(
                            android.support.v4.media.session.PlaybackStateCompat.ERROR_CODE_AUTHENTICATION_EXPIRED,
                            appContext.getString(local.oss.chronicle.R.string.auto_access_error_not_logged_in),
                        )
                    }
                    false
                }
                LOGGED_IN_NO_SERVER_CHOSEN -> {
                    val errorMessage = appContext.getString(local.oss.chronicle.R.string.auto_access_error_no_server_chosen)
                    if (shouldPlayBridgeAudio) {
                        // Speak FIRST, then set error state AFTER TTS completes
                        voiceCommandBridgeAudio.speakErrorMessage(errorMessage) {
                            onSetPlaybackError(
                                android.support.v4.media.session.PlaybackStateCompat.ERROR_CODE_NOT_SUPPORTED,
                                errorMessage,
                            )
                        }
                    } else {
                        // No bridge audio - set error immediately
                        onSetPlaybackError(
                            android.support.v4.media.session.PlaybackStateCompat.ERROR_CODE_NOT_SUPPORTED,
                            errorMessage,
                        )
                    }
                    false
                }
                LOGGED_IN_NO_USER_CHOSEN -> {
                    val errorMessage = appContext.getString(local.oss.chronicle.R.string.auto_access_error_no_user_chosen)
                    if (shouldPlayBridgeAudio) {
                        // Speak FIRST, then set error state AFTER TTS completes
                        voiceCommandBridgeAudio.speakErrorMessage(errorMessage) {
                            onSetPlaybackError(
                                android.support.v4.media.session.PlaybackStateCompat.ERROR_CODE_NOT_SUPPORTED,
                                errorMessage,
                            )
                        }
                    } else {
                        // No bridge audio - set error immediately
                        onSetPlaybackError(
                            android.support.v4.media.session.PlaybackStateCompat.ERROR_CODE_NOT_SUPPORTED,
                            errorMessage,
                        )
                    }
                    false
                }
                LOGGED_IN_NO_LIBRARY_CHOSEN -> {
                    val errorMessage = appContext.getString(local.oss.chronicle.R.string.auto_access_error_no_library_chosen)
                    if (shouldPlayBridgeAudio) {
                        // Speak FIRST, then set error state AFTER TTS completes
                        voiceCommandBridgeAudio.speakErrorMessage(errorMessage) {
                            onSetPlaybackError(
                                android.support.v4.media.session.PlaybackStateCompat.ERROR_CODE_NOT_SUPPORTED,
                                errorMessage,
                            )
                        }
                    } else {
                        // No bridge audio - set error immediately
                        onSetPlaybackError(
                            android.support.v4.media.session.PlaybackStateCompat.ERROR_CODE_NOT_SUPPORTED,
                            errorMessage,
                        )
                    }
                    false
                }
                LOGGED_IN_FULLY -> true
                else -> {
                    val errorMessage = "Please open Lorekeeper on the phone to complete setup"
                    if (shouldPlayBridgeAudio) {
                        // Speak FIRST, then set error state AFTER TTS completes
                        voiceCommandBridgeAudio.speakErrorMessage(errorMessage) {
                            onSetPlaybackError(
                                android.support.v4.media.session.PlaybackStateCompat.ERROR_CODE_APP_ERROR,
                                errorMessage,
                            )
                        }
                    } else {
                        // No bridge audio - set error immediately
                        onSetPlaybackError(
                            android.support.v4.media.session.PlaybackStateCompat.ERROR_CODE_APP_ERROR,
                            errorMessage,
                        )
                    }
                    false
                }
            }
        }

        /**
         * Sets a playback error via the IPlaybackErrorReporter interface.
         * This method bridges the callback to the service's error handling.
         */
        private fun onSetPlaybackError(
            errorCode: Int,
            message: String,
        ) {
            errorReporter.setPlaybackStateError(errorCode, message)
        }

        override fun onPrepareFromSearch(
            query: String?,
            extras: Bundle?,
        ) {
            Timber.i("[AndroidAuto] Prepare from search: $query")
            serviceScope.launch(coroutineExceptionHandler) {
                try {
                    handleSearchSuspend(query, false)
                } catch (e: Exception) {
                    Timber.e(e, "[AndroidAuto] Error in onPrepareFromSearch")
                }
            }
        }

        override fun onPlayFromSearch(
            query: String?,
            extras: Bundle?,
        ) {
            Timber.d("[VoiceCommandTrace] onPlayFromSearch ENTER - query: '$query', extras: $extras")

            // Record timestamp for voice command latency measurement
            voiceCommandStartTime = System.currentTimeMillis()
            Timber.i("[AndroidAuto] Play from search: $query (voice command received at $voiceCommandStartTime)")

            // Pre-flight authentication check BEFORE speaking bridge audio
            // This prevents speaking "Getting ready..." when user isn't logged in
            if (!checkAuthenticationOrErrorWithVoiceFeedback()) {
                Timber.d("[VoiceCommandTrace] onPlayFromSearch early return - reason: authentication check failed")
                voiceCommandStartTime = null // Clear on error
                return
            }

            // Check bridge audio eligibility
            Timber.d("[VoiceCommandTrace] Checking bridge audio eligibility - voiceCommandStartTime: $voiceCommandStartTime")

            // IMMEDIATELY speak bridge message for Android Auto voice commands
            // This provides instant audio feedback while the audiobook loads
            val shouldPlayBridgeAudio = prefsRepo.bridgeAudioEnabled
            Timber.d("[VoiceCommandTrace] Bridge audio check result - will play: $shouldPlayBridgeAudio")

            if (shouldPlayBridgeAudio) {
                // Pass a completion callback to resume playback after TTS completes
                voiceCommandBridgeAudio.speakBridgeMessage {
                    // This callback runs after TTS completes (or after 3 second timeout)
                    // CRITICAL: TTS audio focus causes ExoPlayer to set playWhenReady=false
                    // We must restore it to true since the user commanded playback via voice
                    Timber.d(
                        "[VoiceCommandBridge] TTS completed, player state: playWhenReady=${currentPlayer.playWhenReady}, isPlaying=${currentPlayer.isPlaying}",
                    )

                    // Force playWhenReady=true since this was a voice command to play
                    currentPlayer.playWhenReady = true
                    Timber.i("[VoiceCommandBridge] Restored playWhenReady=true after TTS completion")

                    // Ensure player actually starts playing
                    if (!currentPlayer.isPlaying) {
                        currentPlayer.play()
                        Timber.i("[VoiceCommandBridge] Called play() to start playback")
                    }
                }
                Timber.i("[VoiceCommandBridge] Speaking bridge audio for voice command")
            }

            serviceScope.launch(coroutineExceptionHandler) {
                try {
                    handleSearchSuspend(query, true)
                    Timber.d("[VoiceCommandTrace] onPlayFromSearch EXIT - success")
                } catch (e: Exception) {
                    Timber.e(e, "[VoiceCommandTrace] Exception in onPlayFromSearch: ${e.message}")
                    Timber.e(e, "[AndroidAuto] Error in onPlayFromSearch")
                    onSetPlaybackError(
                        android.support.v4.media.session.PlaybackStateCompat.ERROR_CODE_APP_ERROR,
                        appContext.getString(local.oss.chronicle.R.string.auto_error_playback_failed),
                    )
                    voiceCommandStartTime = null // Clear on error to prevent stale state
                }
            }
        }

        private suspend fun handleSearchSuspend(
            query: String?,
            playWhenReady: Boolean,
        ) {
            Timber.d("[VoiceCommandTrace] Starting search for query: '$query'")

            if (query.isNullOrEmpty()) {
                // take most recently played book, start that
                try {
                    val mostRecentlyPlayed = bookRepository.getMostRecentlyPlayed()
                    val bookToPlay =
                        if (mostRecentlyPlayed == EMPTY_AUDIOBOOK) {
                            bookRepository.getRandomBookAsync()
                        } else {
                            mostRecentlyPlayed
                        }

                    if (bookToPlay == EMPTY_AUDIOBOOK) {
                        Timber.w("[AndroidAuto] No book available for empty search query")
                        onSetPlaybackError(
                            android.support.v4.media.session.PlaybackStateCompat.ERROR_CODE_NOT_AVAILABLE_IN_REGION,
                            appContext.getString(local.oss.chronicle.R.string.auto_error_library_empty),
                        )
                        return
                    }

                    if (playWhenReady) {
                        Timber.d("[VoiceCommandTrace] Calling onPlayFromMediaId with bookId: ${bookToPlay.id}")
                        onPlayFromMediaId(bookToPlay.id.toString(), null)
                    } else {
                        onPrepareFromMediaId(bookToPlay.id.toString(), null)
                    }
                } catch (e: Exception) {
                    Timber.e(e, "[VoiceCommandTrace] Exception in handleSearchSuspend (empty query): ${e.message}")
                    Timber.e(e, "[AndroidAuto] Error handling empty search query")
                    onSetPlaybackError(
                        android.support.v4.media.session.PlaybackStateCompat.ERROR_CODE_APP_ERROR,
                        appContext.getString(local.oss.chronicle.R.string.auto_error_playback_failed),
                    )
                }
                return
            }

            try {
                val matchingBooks = bookRepository.searchAsync(query)
                Timber.d(
                    "[VoiceCommandTrace] Search results - found: ${matchingBooks.size} books, first: ${matchingBooks.firstOrNull()?.title}",
                )
                if (matchingBooks.isNotEmpty()) {
                    val result = matchingBooks.first().id.toString()
                    if (playWhenReady) {
                        Timber.d("[VoiceCommandTrace] Calling onPlayFromMediaId with bookId: $result")
                        onPlayFromMediaId(result, null)
                    } else
                        {
                            onPrepareFromMediaId(result, null)
                        }
                } else {
                    Timber.w("[AndroidAuto] No matching books found for query: $query")

                    // Check if voice search fallback is enabled
                    if (prefsRepo.voiceSearchFallbackEnabled) {
                        Timber.i("[AndroidAuto] Voice search fallback enabled, attempting to play most recently played book")
                        try {
                            val mostRecentlyPlayed = bookRepository.getMostRecentlyPlayed()
                            val bookToPlay =
                                if (mostRecentlyPlayed == EMPTY_AUDIOBOOK) {
                                    bookRepository.getRandomBookAsync()
                                } else {
                                    mostRecentlyPlayed
                                }

                            if (bookToPlay == EMPTY_AUDIOBOOK) {
                                Timber.w("[AndroidAuto] No book available for fallback")
                                onSetPlaybackError(
                                    android.support.v4.media.session.PlaybackStateCompat.ERROR_CODE_NOT_AVAILABLE_IN_REGION,
                                    appContext.getString(local.oss.chronicle.R.string.auto_error_library_empty),
                                )
                                return
                            }

                            Timber.i("[AndroidAuto] Fallback playing book: ${bookToPlay.title}")
                            if (playWhenReady) {
                                Timber.d("[VoiceCommandTrace] Calling onPlayFromMediaId with bookId: ${bookToPlay.id} (fallback)")
                                onPlayFromMediaId(bookToPlay.id.toString(), null)
                            } else {
                                onPrepareFromMediaId(bookToPlay.id.toString(), null)
                            }
                        } catch (e: Exception) {
                            Timber.e(e, "[VoiceCommandTrace] Exception in handleSearchSuspend (fallback): ${e.message}")
                            Timber.e(e, "[AndroidAuto] Error during voice search fallback")
                            onSetPlaybackError(
                                android.support.v4.media.session.PlaybackStateCompat.ERROR_CODE_APP_ERROR,
                                appContext.getString(local.oss.chronicle.R.string.auto_error_playback_failed),
                            )
                        }
                    } else {
                        onSetPlaybackError(
                            android.support.v4.media.session.PlaybackStateCompat.ERROR_CODE_NOT_AVAILABLE_IN_REGION,
                            appContext.getString(local.oss.chronicle.R.string.auto_error_no_results_for_query, query),
                        )
                    }
                }
            } catch (e: Exception) {
                Timber.e(e, "[VoiceCommandTrace] Exception in handleSearchSuspend (search): ${e.message}")
                Timber.e(e, "[AndroidAuto] Error searching for query: $query")
                onSetPlaybackError(
                    android.support.v4.media.session.PlaybackStateCompat.ERROR_CODE_APP_ERROR,
                    appContext.getString(local.oss.chronicle.R.string.auto_error_playback_failed),
                )
            }
        }

        override fun onPause() {
            sleepTimer.onUserPaused()
            if (!hasUsablePlayerQueue()) {
                Timber.i("[PlaybackLifecycle] RESTORED_QUEUE_MISSING command=pause")
                resumePlayFromEmpty(false)
            } else {
                currentPlayer.playWhenReady = false
            }
        }

        override fun onSkipToNext() {
            skipToNext()
        }

        override fun onSkipToPrevious() {
            skipToPrevious()
        }

        private fun skipToNext() {
            currentPlayer.skipToNext(trackListStateManager, currentlyPlaying, progressUpdater)
        }

        private fun skipToPrevious() {
            currentPlayer.skipToPrevious(trackListStateManager, currentlyPlaying, progressUpdater)
        }

        private fun skipForwards() {
            Timber.i("Track manager is $trackListStateManager")
            currentPlayer.seekRelative(
                trackListStateManager,
                prefsRepo.jumpForwardSeconds * MILLIS_PER_SECOND,
            )
        }

        private fun skipBackwards() {
            Timber.i("Track manager is $trackListStateManager")
            currentPlayer.seekRelative(
                trackListStateManager,
                prefsRepo.jumpBackwardSeconds * MILLIS_PER_SECOND * -1,
            )
        }

        override fun onMediaButtonEvent(mediaButtonEvent: Intent?): Boolean {
            if (mediaButtonEvent == null) {
                return false
            }
            val ke: KeyEvent? = IntentCompat.getParcelableExtra(mediaButtonEvent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
            Timber.i("Media button event: $ke")
            // Media button events usually come in either an "ACTION_DOWN" + "ACTION_UP" pair, or
            // as a single ACTION_DOWN. Just take ACTION_DOWNs
            if (ke?.action == ACTION_DOWN) {
                // These really handle bluetooth media actions only, but the framework handles
                // pause/play for inline wired headphones
                return when (ke.keyCode) {
                    KEYCODE_MEDIA_NEXT, KEYCODE_MEDIA_SKIP_FORWARD -> {
                        skipForwards()
                        true
                    }
                    KEYCODE_MEDIA_PREVIOUS, KEYCODE_MEDIA_SKIP_BACKWARD -> {
                        skipBackwards()
                        true
                    }
                    KEYCODE_MEDIA_PAUSE -> {
                        onPause()
                        true
                    }
                    KEYCODE_MEDIA_PLAY -> {
                        onPlay()
                        true
                    }
                    KEYCODE_MEDIA_STOP -> {
                        onStop()
                        true
                    }
                    else -> false
                }
            }
            return false
        }

        override fun onPlay() {
            sleepTimer.onPlaybackResumed()
            Timber.i("[PlaybackInput] MEDIASESSION_ON_PLAY")
            Timber.i("[PlaybackInput] PLAY_HANDLER_ENTER")
            val logicalState = playbackStateController.currentState
            val hasPlayerQueue = hasUsablePlayerQueue()
            Timber.i(
                "[PlaybackLifecycle] RESTORED_PLAY_REQUEST hasPlayerQueue=$hasPlayerQueue " +
                    "hasLogicalMedia=${logicalState.hasMedia} sessionState=${mediaController.playbackState.state}",
            )

            // MediaSession state is a presentation/restoration surface. It can correctly report
            // STATE_PAUSED while the newly-created ExoPlayer is still empty. Inspect the actual
            // player queue before deciding whether this is a normal resume or a reconstruction.
            if (!hasPlayerQueue) {
                Timber.i("[PlaybackLifecycle] RESTORED_QUEUE_MISSING hasLogicalMedia=${logicalState.hasMedia}")
                // Preserve the immediate authentication error for remote/unknown resume requests,
                // while allowing a restored all-local queue to play fully offline.
                if (!logicalState.hasMedia && !checkAuthenticationOrError()) return
                resumePlayFromEmpty(true)
            } else {
                // An already prepared local player can be resumed without consulting Plex.
                if (currentPlayer is ExoPlayer) {
                    // The queue decision above already established that the player is usable.
                    // Keep this optional diagnostic branch off legacy Player implementations.
                    val currentTrackId = mediaController.metadata?.id ?: "unknown"
                    val resumeTiming = PlaybackStartTiming(playbackRequestCounter.incrementAndGet())
                    playbackStartTiming = resumeTiming
                    val currentSource = playbackSourceRegistry.sourceFor(currentTrackId)
                    resumeTiming.request(
                        source = if (currentSource is PlaybackSource.LocalFile) "LOCAL" else "REMOTE",
                        trackId = currentTrackId,
                    )
                    resumeTiming.mark(
                        "PLAYBACK_RECONSTRUCTION_CLASSIFICATION",
                        "classification=${classifyPlaybackStart(PlaybackStartClassificationInput(
                            playerHasMedia = true,
                            requestedMediaMatchesCurrent = true,
                            playerIsPrepared = true,
                            rebuildsMediaSource = false,
                            restoredFromDurableState = false,
                        ))}",
                    )
                }
                currentPlayer.playWhenReady = true
                Timber.i("[PlaybackInput] PLAY_HANDLER_STARTED mode=RESUME_EXISTING_QUEUE")
            }
        }

        /** True only when ExoPlayer, rather than MediaSession, owns a usable prepared queue. */
        private fun hasUsablePlayerQueue(): Boolean {
            // Chronicle uses ExoPlayer in production. Keep the MediaSession fallback for the
            // small number of alternate Player implementations used by legacy integrations and
            // unit tests; the restored-play fix applies to the real ExoPlayer queue.
            val player = currentPlayer as? ExoPlayer ?: return mediaController.playbackState.isPrepared
            return player.mediaItemCount > 0 &&
                player.currentMediaItem != null &&
                player.playbackState != Player.STATE_IDLE
        }

        override fun onSeekTo(pos: Long) {
            // pos is chapter-relative from MediaSession seekbar (published by buildPlaybackState())
            val chapter = currentlyPlaying.chapter.value
            val absolutePosition =
                if (chapter != null && chapter != EMPTY_CHAPTER) {
                    // Convert chapter-relative to absolute track position
                    chapter.startTimeOffset + pos
                } else {
                    // Fallback when no chapter data
                    pos
                }

            Timber.i("Seeking: chapter-relative=${pos}ms → absolute=${absolutePosition}ms (chapter=${chapter?.title ?: "none"})")
            currentPlayer.seekTo(absolutePosition)
        }

        override fun onCustomAction(
            action: String?,
            extras: Bundle?,
        ) {
            Timber.i("Custom action")
            when (action) {
                // onSeekTo doesn't appear to be called by transportControls.seekTo, so use a custom
                // action instead...
                ACTION_SEEK -> {
                    val offsetMs =
                        extras?.getLong(OFFSET_MS)
                            ?: throw IllegalStateException("Received ACTION_SEEK without an offset")
                    trackListStateManager.seekByRelativeBlocking(offsetMs)
                    currentPlayer.seekTo(
                        trackListStateManager.currentTrackIndex,
                        trackListStateManager.currentTrackProgress,
                    )
                }
                SKIP_FORWARDS_STRING -> skipForwards()
                SKIP_BACKWARDS_STRING -> skipBackwards()
                SKIP_TO_NEXT_STRING -> skipToNext()
                SKIP_TO_PREVIOUS_STRING -> skipToPrevious()
            }
        }

        /**
         * Assume mediaId refers to the audiobook as a whole, and there is an option string in the
         * extras bundle referring to the specific track at key [KEY_START_TIME_TRACK_OFFSET]
         */
        override fun onPlayFromMediaId(
            bookId: String?,
            extras: Bundle?,
        ) {
            Timber.i(
                "[PlaybackInput] MEDIASESSION_ON_PLAY_FROM_MEDIA_ID " +
                    "mediaId=${bookId?.substringAfterLast(':') ?: "<null>"}",
            )
            Timber.i("[PlaybackInput] PLAY_HANDLER_ENTER")
            Timber.d(
                "[VoiceCommandTrace] onPlayFromMediaId ENTER - bookId: '$bookId', extras: ${if (extras == null) "null" else "Bundle"}",
            )

            // Early return for non-playable message items (from Android Auto error/info display)
            // These items use FLAG_PLAYABLE to ensure Android Auto displays them, but should not trigger playback
            if (bookId?.startsWith("__error") == true || bookId?.startsWith("__message") == true) {
                Timber.d("[AndroidAuto] Ignoring click on message item: $bookId")
                // Set error state to dismiss Android Auto's "Now Playing" screen
                // This signals Android Auto to abort the playback attempt and return to browse view
                onSetPlaybackError(
                    android.support.v4.media.session.PlaybackStateCompat.ERROR_CODE_AUTHENTICATION_EXPIRED,
                    appContext.getString(local.oss.chronicle.R.string.auto_error_complete_required_steps_on_phone),
                    // "" // Empty message - we don't want to show a toast, just dismiss the UI
                )
                return
            }

            try {
                // Bridge audio already spoken in onPlayFromSearch - don't speak again
                // This prevents double-speaking and audio focus conflicts
                // Clear voice command flag to prevent stale state
                voiceCommandStartTime = null

                if (bookId.isNullOrEmpty()) {
                    Timber.d("[VoiceCommandTrace] onPlayFromMediaId early return - reason: null/empty bookId")
                    Timber.e("[AndroidAuto] onPlayFromMediaId called with null/empty bookId")
                    onSetPlaybackError(
                        android.support.v4.media.session.PlaybackStateCompat.ERROR_CODE_APP_ERROR,
                        appContext.getString(local.oss.chronicle.R.string.auto_error_audiobook_not_available),
                    )
                    return
                }
                Timber.i("[PLAYBACK_REQUEST_RECEIVED] book=${bookId.substringAfterLast(':')}")
                if (!PlaybackInputPolicy.isPlayableMediaId(bookId)) {
                    Timber.i("[PlaybackInput] PLAY_COMMAND_BLOCKED reason=NO_VALID_MEDIA_ID")
                    onSetPlaybackError(
                        android.support.v4.media.session.PlaybackStateCompat.ERROR_CODE_APP_ERROR,
                        appContext.getString(local.oss.chronicle.R.string.auto_error_audiobook_not_available),
                    )
                    return
                }
                Timber.i("[AndroidAuto] Playing media from ID: $bookId")
                Timber.d("[VoiceCommandTrace] Calling playBook with bookId: $bookId")
                val requestExtras = extras ?: Bundle()
                val request =
                    requestPlaybackStart(
                        bookId = bookId,
                        extras = requestExtras,
                        trigger = PlaybackStartCoordinator.Trigger.MEDIA_SESSION_PLAY,
                        wantsPlayWhenReady = true,
                    )
                if (request.joined) {
                    request.session.requestPlay()
                    if (request.session.completed) currentPlayer.playWhenReady = true
                    return
                }
                playBook(bookId, requestExtras, true, startSession = request.session, superseded = request.superseded)
                Timber.d("[VoiceCommandTrace] onPlayFromMediaId EXIT - success")
            } catch (e: Exception) {
                Timber.e(e, "[VoiceCommandTrace] Exception in onPlayFromMediaId: ${e.message}")
                Timber.e(e, "[AndroidAuto] Error in onPlayFromMediaId for bookId=$bookId")
                onSetPlaybackError(
                    android.support.v4.media.session.PlaybackStateCompat.ERROR_CODE_APP_ERROR,
                    appContext.getString(local.oss.chronicle.R.string.auto_error_playback_failed),
                )
            }
        }

        override fun onPrepareFromMediaId(
            bookId: String?,
            extras: Bundle?,
        ) {
            try {
                if (bookId.isNullOrEmpty()) {
                    Timber.e("[AndroidAuto] onPrepareFromMediaId called with null/empty bookId")
                    return
                }
                Timber.i("[AndroidAuto] Preparing media from ID: $bookId")
                val requestExtras = extras ?: Bundle()
                val request =
                    requestPlaybackStart(
                        bookId = bookId,
                        extras = requestExtras,
                        trigger = PlaybackStartCoordinator.Trigger.MEDIA_SESSION_PREPARE,
                        wantsPlayWhenReady = false,
                    )
                if (request.joined) return
                playBook(bookId, requestExtras, false, startSession = request.session, superseded = request.superseded)
            } catch (e: Exception) {
                Timber.e(e, "[AndroidAuto] Error in onPrepareFromMediaId for bookId=$bookId")
            }
        }

        private fun playBook(
            bookId: String,
            extras: Bundle,
            playWhenReady: Boolean,
            restoredPlay: Boolean = false,
            restoredTracks: List<MediaItemTrack>? = null,
            startSession: PlaybackStartCoordinator.Session,
            superseded: PlaybackStartCoordinator.Session? = null,
        ) {
            // Clear thumbnail failure cache when starting a new book playback session
            // This allows thumbnail requests to be retried for the new book
            plexConfig.clearThumbnailFailureCache()

            // The [MediaItemTrack.id] of the track to be played, either a unique ID from
            // the DB, or default to ACTIVE_TRACK, the most recently listened track in [bookId]
            val startingTrackId = extras.getString(KEY_SEEK_TO_TRACK_WITH_ID, ACTIVE_TRACK)

            // [startTimeOffsetMillis] is an offset in milliseconds from start of the track where
            // [MediaItemTrack.id] == [startingTrackId] from the local repo
            //
            // Default to [USE_SAVED_TRACK_PROGRESS], which uses the current progress of track where
            // [MediaItemTrack.id] == [startingTrackId] in the local repo
            val startTimeOffsetMillis =
                extras.getLong(KEY_START_TIME_TRACK_OFFSET, USE_SAVED_TRACK_PROGRESS)

            if (bookId == EMPTY_AUDIOBOOK.id.toString()) {
                Timber.d("[VoiceCommandTrace] playBook early return - reason: attempted to play empty audiobook")
                throw IllegalStateException("Attempted to play empty audiobook")
            }

            if (BuildConfig.DEBUG) {
                val debugTrackIdString =
                    if (startingTrackId == ACTIVE_TRACK) "ACTIVE_TRACK" else startingTrackId
                val readableOffset =
                    startTimeOffsetMillis.takeIf { it != USE_SAVED_TRACK_PROGRESS }
                        ?: "USE_SAVED_TRACK_PROGRESS"
                Timber.i(
                    "Starting playback for book=$bookId track=$debugTrackIdString at offset $readableOffset",
                )
            }
            val requestId = playbackRequestCounter.incrementAndGet()
            startSession.requestId = requestId
            val startupTiming = PlaybackStartTiming(requestId)
            playbackStartTiming = startupTiming
            startupTiming.mark(
                "PLAY_REQUEST",
                "book=${PlaybackStartTiming.safeTrackId(bookId)} track=${PlaybackStartTiming.safeTrackId(startingTrackId)}",
            )
            Timber.d("[PlaybackSource] PLAY_REQUEST id=$requestId book=$bookId")
            Timber.i(
                "[PlaybackLifecycle] PLAYBACK_REQUEST_CREATED logicalStartId=${startSession.logicalStartId} " +
                    "requestId=$requestId caller=AudiobookMediaSessionCallback trigger=${startSession.trigger} " +
                    "book=$bookId track=$startingTrackId",
            )
            superseded?.let { oldSession ->
                Timber.i(
                    "[PlaybackLifecycle] PLAYBACK_REQUEST_SUPERSEDED oldRequestId=${oldSession.requestId ?: "pending"} " +
                        "newRequestId=$requestId reason=new_logical_playback_start",
                )
            }
            val startupJob = serviceScope.launch {
                if (!playbackStartCoordinator.isCurrent(startSession)) {
                    Timber.i(
                        "[PlaybackLifecycle] PLAYBACK_REQUEST_SUPERSEDED requestId=$requestId " +
                            "reason=before_startup book=$bookId",
                    )
                    return@launch
                }
                val tracks =
                    restoredTracks ?: withContext(Dispatchers.IO) {
                        trackRepository.getTracksForAudiobookAsync(bookId)
                    }
                if (tracks.isEmpty()) {
                    Timber.d("[VoiceCommandTrace] playBook - no tracks found, attempting to fetch from network")
                    handlePlayBookWithNoTracks(bookId, tracks, extras, playWhenReady, startSession)
                    return@launch
                }

                if (!playbackStartCoordinator.isCurrent(startSession)) return@launch

                val preferredTrackId =
                    if (startingTrackId == ACTIVE_TRACK) tracks.getActiveTrack().id else startingTrackId
                startupTiming.mark("LOCAL_FILE_VALIDATION_START", "phase=PlaybackSourcePlanner")
                startupTiming.mark(
                    "PLAYBACK_RECONSTRUCTION_CLASSIFICATION",
                    "classification=${classifyPlaybackStart(PlaybackStartClassificationInput(
                        playerHasMedia = currentPlayer.currentMediaItem != null,
                        requestedMediaMatchesCurrent = currentPlayer.currentMediaItem?.mediaId == preferredTrackId,
                        playerIsPrepared = currentPlayer.playbackState != Player.STATE_IDLE,
                        rebuildsMediaSource = true,
                        restoredFromDurableState = restoredPlay,
                    ))}",
                )
                Timber.i(
                    "[PlaybackInput] PLAY_HANDLER_PLAN_START id=$requestId target=$preferredTrackId",
                )
                val localPlan = playbackSourcePlanner.planLocalSources(tracks, preferredTrackId)
                val normalizedTracks = localPlan.tracks
                ChapterTimelineDiagnostics.trackOrder(bookId, normalizedTracks)
                startupTiming.mark(
                    "LOCAL_FILE_VALIDATION_COMPLETE",
                    "candidates=${localPlan.candidates.size} validLocal=${localPlan.candidates.count { it.localFile != null }}",
                )
                Timber.d(
                    "[PlaybackSource] Local classification id=$requestId " +
                        "local=${localPlan.candidates.count { it.localFile != null }} " +
                        "remote=${localPlan.remoteTracks.size}",
                )
                Timber.i("[PlaybackInput] PLAY_HANDLER_PLAN_COMPLETE id=$requestId")
                if (restoredPlay) {
                    Timber.i(
                        "[PlaybackLifecycle] RESTORED_SOURCE_RECONCILE id=$requestId book=$bookId " +
                            "trackCount=${localPlan.candidates.size}",
                    )
                    localPlan.candidates.forEach { candidate ->
                        Timber.d(
                            "[PlaybackLifecycle] RESTORED_TRACK_FOUND id=$requestId book=$bookId " +
                                "track=${candidate.track.id} cachedDb=${candidate.databaseCached} " +
                                "fileExists=${candidate.fileExists} " +
                                "fileReadable=${candidate.fileReadable} " +
                                "nonEmpty=${candidate.fileNonEmpty}",
                        )
                        val fileEvent =
                            if (candidate.localFile != null) {
                                "RESTORED_LOCAL_FILE_VALID"
                            } else {
                                "RESTORED_LOCAL_FILE_MISSING"
                            }
                        Timber.i(
                            "[PlaybackLifecycle] $fileEvent id=$requestId book=$bookId " +
                                "track=${candidate.track.id}",
                        )
                    }
                    localPlan.cacheReconciliations.forEach { reconciliation ->
                        Timber.i(
                            "[PlaybackLifecycle] RESTORED_CACHE_STATE_PENDING id=$requestId book=$bookId " +
                                "track=${reconciliation.trackId} cached=${reconciliation.cached}",
                        )
                    }
                }

                val startingTrack =
                    if (startingTrackId == ACTIVE_TRACK) {
                        normalizedTracks.getActiveTrack()
                    } else {
                        normalizedTracks.find { it.id == startingTrackId }
                    }
                checkNotNull(startingTrack) { "No starting track provided for $startingTrackId" }

                val startingCandidate = localPlan.candidates.firstOrNull { it.track.id == startingTrack.id }
                startupTiming.request(
                    source = if (startingCandidate?.localFile != null) "LOCAL" else "REMOTE",
                    trackId = startingTrack.id,
                )
                if (startingCandidate?.localFile != null) {
                    startupTiming.mark("LOCAL_SOURCE_SELECTED", "track=${PlaybackStartTiming.safeTrackId(startingTrack.id)}")
                }
                startupTiming.sourceResolved()
                if (startingCandidate?.localFile == null && !checkAuthenticationOrError()) {
                    Timber.d(
                        "[PlaybackLifecycle] REMOTE_PLAY_BLOCKED id=$requestId " +
                            "reason=authentication check failed",
                    )
                    return@launch
                }
                if (
                    OfflinePlaybackPolicy.shouldBlockMissingLocalSource(
                        hasLocalSource = startingCandidate?.localFile != null,
                        networkAvailable = plexConfig.isNetworkAvailable,
                    )
                ) {
                    Timber.i(
                        "[PlaybackLifecycle] OFFLINE_LOCAL_SOURCE_MISSING " +
                            "book=$bookId track=${startingTrack.id}",
                    )
                    onSetPlaybackError(
                        android.support.v4.media.session.PlaybackStateCompat.ERROR_CODE_APP_ERROR,
                        appContext.getString(local.oss.chronicle.R.string.auto_error_offline_track_not_downloaded),
                    )
                    return@launch
                }
                val networkAvailable = plexConfig.isNetworkAvailable
                val streamingTracks = localPlan.remoteTracks.filter { networkAvailable }
                var startupDecisionFailed = false
                val directServerUrlCache = mutableMapOf<String, String?>()
                val remoteTiming =
                    if (streamingTracks.isNotEmpty()) {
                        RemotePlaybackTiming(requestId, startingTrack.id).also {
                            dataSourceFactory.remotePlaybackTiming = it
                            it.mark("REMOTE_PLAY_REQUEST")
                        }
                    } else {
                        dataSourceFactory.remotePlaybackTiming = null
                        null
                    }
                if (streamingTracks.isNotEmpty()) {
                    val connectionState = plexConfig.connectionState.value ?: PlexConfig.ConnectionState.NOT_CONNECTED
                    val hasLibraryFastPath =
                        withContext(Dispatchers.IO) {
                            playbackUrlResolver.hasReusableConnection(streamingTracks.first().libraryId)
                        }
                    if (connectionState == PlexConfig.ConnectionState.CONNECTING && !hasLibraryFastPath) {
                        remoteTiming?.mark("REMOTE_CONNECTION_WAIT_START")
                        Timber.i(
                            "[PlaybackLifecycle] REMOTE_PLAY_WAIT_CONNECTION id=$requestId state=$connectionState",
                        )
                        val ready = plexConfig.awaitConnectionReady(RESUME_TIMEOUT_MILLIS / 2)
                        Timber.i(
                            "[PlaybackLifecycle] REMOTE_PLAY_CONNECTION_${if (ready) "READY" else "FAILED"} " +
                                "id=$requestId state=${plexConfig.connectionState.value}",
                        )
                        remoteTiming?.mark(if (ready) "REMOTE_CONNECTION_READY" else "REMOTE_CONNECTION_FAILED")
                    } else {
                        Timber.d(
                            "[PlaybackLifecycle] REMOTE_PLAY_CONNECTION_READY id=$requestId " +
                                "state=$connectionState libraryFastPath=$hasLibraryFastPath",
                        )
                        remoteTiming?.mark(
                            if (connectionState == PlexConfig.ConnectionState.CONNECTED || hasLibraryFastPath) {
                                "REMOTE_CONNECTION_READY"
                            } else {
                                "REMOTE_CONNECTION_FAILED"
                            },
                        )
                    }
                    val startingTrackNeedsDecision = !startingTrack.isDirectPlaybackCompatible()
                    remoteTiming?.mark("REMOTE_SOURCE_RESOLVE_START")
                    if (startingTrackNeedsDecision) {
                        try {
                            val startupTracks = streamingTracks.filter { it.id == startingTrack.id }
                            Timber.d("[PlaybackSource] REMOTE_DECISION_REQUIRED id=$requestId count=${startupTracks.size}")
                            val resolveResult =
                                withTimeoutOrNull(REMOTE_SOURCE_RESOLVE_TIMEOUT_MILLIS) {
                                    withContext(Dispatchers.IO) {
                                        playbackUrlResolver.preResolveUrls(startupTracks)
                                    }
                                }
                            if (resolveResult == null) {
                                startupDecisionFailed = true
                                remoteTiming?.mark("REMOTE_SOURCE_RESOLVE_TIMEOUT")
                                Timber.w(
                                    "[PlaybackSource] REMOTE_URL_RESOLVE_TIMEOUT id=$requestId " +
                                        "timeoutMs=$REMOTE_SOURCE_RESOLVE_TIMEOUT_MILLIS",
                                )
                            } else {
                                startupDecisionFailed = resolveResult.failedTracks.isNotEmpty()
                                Timber.d("[PlaybackSource] REMOTE_URL_RESOLVED id=$requestId count=${resolveResult.successCount}")
                            }
                        } catch (e: Exception) {
                            startupDecisionFailed = true
                            Timber.w(e, "[PlaybackSource] REMOTE_URL_RESOLVE_FAILED id=$requestId")
                        }
                    } else {
                        Timber.d("[PlaybackSource] REMOTE_DIRECT_FAST_PATH id=$requestId track=${startingTrack.id}")
                        remoteTiming?.mark(
                            "PLEX_PLAYBACK_DECISION",
                            "decision=UNKNOWN reason=direct_compatibility_fast_path",
                        )
                    }
                } else {
                    Timber.d("[PlaybackSource] REMOTE_URL_RESOLVE_SKIPPED id=$requestId reason=all_local")
                }

                val sourcePlan =
                    playbackSourcePlanner.completePlan(
                        requestId = requestId,
                        bookId = bookId,
                        localPlan = localPlan,
                        networkAvailable = networkAvailable,
                        remoteUrlProvider = { track ->
                            resolveRemoteSource(
                                track = track,
                                useDecisionEndpoint =
                                    track.id == startingTrack.id &&
                                        !startingTrack.isDirectPlaybackCompatible() &&
                                        !startupDecisionFailed,
                                directServerUrlCache = directServerUrlCache,
                            )
                        },
                    )
                if (sourcePlan.incompleteLocalCount > 0) {
                    Timber.i(
                        "[PlaybackLifecycle] LOCAL_MEDIA_INCOMPLETE " +
                            "book=$bookId track=${startingTrack.id} count=${sourcePlan.incompleteLocalCount}",
                    )
                    onSetPlaybackError(
                        android.support.v4.media.session.PlaybackStateCompat.ERROR_CODE_APP_ERROR,
                        appContext.getString(local.oss.chronicle.R.string.auto_error_download_incomplete),
                    )
                    return@launch
                }
                remoteTiming?.mark(
                    "REMOTE_SOURCE_RESOLVE_COMPLETE",
                    "remoteEntries=${sourcePlan.remoteCount}",
                )
                Timber.d(
                    "[PlaybackSource] SOURCE_PLAN id=$requestId local=${sourcePlan.localCount} " +
                        "remote=${sourcePlan.remoteCount} unavailable=${sourcePlan.unavailableOfflineCount}",
                )
                val downloadState = cachedFileManager?.downloadStates?.value?.get(bookId)
                sourcePlan.entries.forEach { entry ->
                    val candidate = localPlan.candidates.firstOrNull { it.track.id == entry.track.id }
                    val sourceName =
                        when (entry.source) {
                            is PlaybackSource.LocalFile -> "LOCAL"
                            is PlaybackSource.RemoteUrl -> "REMOTE"
                            is PlaybackSource.UnavailableOffline -> "UNAVAILABLE"
                            is PlaybackSource.IncompleteLocal -> "INCOMPLETE_LOCAL"
                        }
                    Timber.d(
                        "[PlaybackSource] SOURCE_POLICY id=$requestId track=${entry.track.id} " +
                            "localIntegrity=${candidate?.integrity ?: "UNKNOWN"} " +
                            "fileExists=${candidate?.fileExists ?: false} " +
                            "authoritativeReference=${candidate?.authoritativeReferencePresent ?: false} " +
                            "authoritativeInvalid=${candidate?.authoritativeInvalid ?: false} " +
                            "downloadState=${downloadState?.status ?: "UNKNOWN"} " +
                            "networkAvailable=$networkAvailable selected=$sourceName",
                    )
                    Timber.d("[PlaybackSource] SOURCE_$sourceName id=$requestId track=${entry.track.id}")
                }
                playbackSourceRegistry.replace(sourcePlan, restoredPlay)
                if (restoredPlay) {
                    val restoredSource = sourcePlan.entries.firstOrNull { it.track.id == startingTrack.id }?.source
                    Timber.i(
                        "[PlaybackLifecycle] RESTORED_SOURCE_${if (restoredSource is PlaybackSource.LocalFile) "LOCAL" else "REMOTE"} " +
                            "id=$requestId book=$bookId track=${startingTrack.id}",
                    )
                }

                if (!playbackStartCoordinator.isCurrent(startSession)) return@launch
                trackListStateManager.trackList = normalizedTracks
                val metadataList = buildPlaylist(sourcePlan, plexConfig)

                val queueItems =
                    metadataList.zip(normalizedTracks).map { (metadata, track) ->
                        val numericTrackId = track.id.removePrefix("plex:").toLongOrNull() ?: track.id.hashCode().toLong()
                        MediaSessionCompat.QueueItem(
                            metadata.fullDescription,
                            numericTrackId,
                        )
                    }
                mediaSession.setQueue(queueItems)

                // startingTrackId is already a String
                check(
                    startingTrackId == ACTIVE_TRACK || startingTrackId in normalizedTracks.map { it.id },
                ) { "Track not found! " }

                // Keep the selected index in the exact list used to build the Media3 queue.
                // Sorting only this lookup can seek to a different physical file when metadata
                // arrives in an order different from the Room query.
                val startingTrackIndex = normalizedTracks.indexOf(startingTrack)
                val trueStartTimeOffsetMillis =
                    if (startTimeOffsetMillis != USE_SAVED_TRACK_PROGRESS) {
                        startTimeOffsetMillis
                    } else {
                        startingTrack.progress
                    }
                startupTiming.positionReady()
                Timber.d(
                    "[ProgressSaveRestoreDebug] READ: bookId=$bookId, trackId=${startingTrack.id}, " +
                        "trackProgress=${startingTrack.progress}, lastViewedAt=${startingTrack.lastViewedAt}, " +
                        "usingSavedProgress=${startTimeOffsetMillis == USE_SAVED_TRACK_PROGRESS}",
                )
                Timber.i(
                    "Starting at index: $startingTrackIndex, offset by $trueStartTimeOffsetMillis",
                )
                trackListStateManager.updatePosition(startingTrackIndex, trueStartTimeOffsetMillis)

                if (!playbackStartCoordinator.isCurrent(startSession)) return@launch

                val book =
                    withContext(Dispatchers.IO) {
                        return@withContext bookRepository.getAudiobookAsync(bookId)
                    }
                if (book == null || book.id == NO_AUDIOBOOK_FOUND_ID) {
                    Timber.d("[VoiceCommandTrace] playBook early return - reason: no book found with id $bookId")
                    // Return if no book found- no reason to setup playback if there's no book
                    return@launch
                }

                val traceChapters =
                    book.chapters
                        .ifEmpty { normalizedTracks.asChapterList(book.id) }
                        .normalizeCanonical(trackOrder = normalizedTracks)
                        .chapters
                        .filterTransitionMarkers()
                val persistedAbsoluteBookPositionMs =
                    if (restoredPlay || startTimeOffsetMillis == USE_SAVED_TRACK_PROGRESS) {
                        normalizedTracks.take(startingTrackIndex).sumOf { it.duration } +
                            trueStartTimeOffsetMillis.coerceAtLeast(0L)
                    } else {
                        null
                    }
                val selectedChapter =
                    chapterAtForTrace(
                        chapters = traceChapters,
                        trackId = startingTrack.id,
                        trackPositionMs = trueStartTimeOffsetMillis,
                    )
                startupTiming.positionAuthoritySelected(
                    persistedAbsoluteBookPositionMs = persistedAbsoluteBookPositionMs,
                    selectedTrackId = startingTrack.id,
                    selectedTrackIndex = startingTrackIndex,
                    calculatedTrackRelativePositionMs = trueStartTimeOffsetMillis,
                    canonicalChapterId = selectedChapter?.id,
                    canonicalChapterIndex = selectedChapter?.index,
                    calculatedChapterRelativePositionMs = selectedChapter?.let {
                        (trueStartTimeOffsetMillis - it.startTimeOffset).coerceAtLeast(0L)
                    },
                    authority =
                        if (restoredPlay) {
                            "DURABLE_RESTORED_POSITION"
                        } else if (startTimeOffsetMillis == USE_SAVED_TRACK_PROGRESS) {
                            "DURABLE_TRACK_PROGRESS"
                        } else {
                            "EXPLICIT_REQUEST"
                        },
                )

                // Only remote or mixed queues need library-aware HTTP token resolution. An all-local
                // queue must not trigger resolver prewarming merely because the book has a library ID.
                if (!sourcePlan.isAllLocal) {
                    val playbackContext =
                        runCatching {
                            withContext(Dispatchers.IO) {
                                playbackUrlResolver.resolvePlaybackRequestContext(book.libraryId)
                            }
                        }.getOrNull()
                    if (playbackContext != null) {
                        dataSourceFactory.setPlaybackRequestContext(book.libraryId, playbackContext)
                    } else {
                        Timber.e("[PlaybackSource] REMOTE_CONTEXT_UNAVAILABLE library=${book.libraryId}")
                        return@launch
                    }
                    Timber.d("[PlaybackSource] REMOTE_CONTEXT_SET id=$requestId library=${book.libraryId}")
                } else {
                    dataSourceFactory.clearPlaybackRequestContext()
                    Timber.d("[PlaybackSource] REMOTE_CONTEXT_SKIPPED id=$requestId reason=all_local")
                }

                // Auto-rewind depending on last listened time for the book. Don't rewind if we're
                // starting a new chapter/track of a book
                if (startTimeOffsetMillis == USE_SAVED_TRACK_PROGRESS) {
                    val rewindDecision = calculateRewindDecision(book)
                    val rewindClaimed =
                        playbackStartCoordinator.claimAutoRewind(
                            session = startSession,
                            savedProgressRequested = true,
                        )
                    remoteTiming?.mark(
                        "AUTO_REWIND_DECISION",
                        "savedProgressRequested=true restoredPlay=$restoredPlay " +
                            "appliedRewindMs=${if (rewindClaimed) rewindDecision.durationMs else 0L} " +
                            "reason=${if (rewindClaimed) rewindDecision.reason else "duplicate_logical_start_suppressed"}",
                    )
                    if (rewindClaimed) {
                        trackListStateManager.seekByRelative(-1L * rewindDecision.durationMs)
                    }
                } else {
                    remoteTiming?.mark(
                        "AUTO_REWIND_DECISION",
                        "savedProgressRequested=false restoredPlay=$restoredPlay " +
                            "appliedRewindMs=0 reason=explicit_position",
                    )
                }
                // Note: We do NOT seek forward when jumping to a specific chapter/position
                // to avoid interfering with accurate chapter seeking

                val player = currentPlayer

                val appliedTrackIndex = trackListStateManager.currentTrackIndex
                val appliedTrack = normalizedTracks[appliedTrackIndex]
                val appliedTrackPositionMs = trackListStateManager.currentTrackProgress
                val appliedBookPositionMs =
                    normalizedTracks.take(appliedTrackIndex).sumOf { it.duration } +
                        appliedTrackPositionMs.coerceAtLeast(0L)
                val appliedChapter =
                    chapterAtForTrace(
                        chapters = traceChapters,
                        trackId = appliedTrack.id,
                        trackPositionMs = appliedTrackPositionMs,
                    )
                val appliedChapterPositionMs = appliedChapter?.let {
                    (appliedTrackPositionMs - it.startTimeOffset).coerceAtLeast(0L)
                }

                val traceContexts =
                    sourcePlan.entries.mapIndexed { index, entry ->
                        val trackPosition =
                            appliedTrackPositionMs.takeIf { index == appliedTrackIndex }
                        val chapter =
                            trackPosition?.let {
                                chapterAtForTrace(traceChapters, entry.track.id, it)
                            }
                        RemotePlaybackTrackContext(
                            sourceUri = entry.source.uri,
                            bookId = book.id,
                            trackId = entry.track.id,
                            mediaItemId = metadataList[index].id ?: entry.track.id,
                            trackSequenceIndex = index,
                            libraryId = book.libraryId,
                            resourceSize = entry.track.size.takeIf { it > 0L },
                            resourceUpdatedAt = entry.track.updatedAt.takeIf { it > 0L },
                            durationMs = entry.track.duration.takeIf { it > 0L },
                            container = entry.track.media.substringBefore('?').substringAfterLast('.').lowercase(),
                            requestedAbsoluteBookPositionMs =
                                appliedBookPositionMs.takeIf { index == appliedTrackIndex },
                            requestedTrackRelativePositionMs = trackPosition,
                            canonicalChapterId = chapter?.id?.toString(),
                            canonicalChapterIndex = chapter?.index,
                            requestedChapterRelativePositionMs = chapter?.let {
                                (trackPosition!! - it.startTimeOffset).coerceAtLeast(0L)
                            },
                        )
                    }
                val localTraceContexts =
                    traceContexts
                        .filter { it.sourceUri.substringBefore(':').lowercase() !in setOf("http", "https") }
                        .associate { context ->
                            context.sourceUri to LocalPlaybackTraceContext(
                                bookId = context.bookId,
                                trackId = context.trackId,
                                mediaItemId = context.mediaItemId,
                                trackSequenceIndex = context.trackSequenceIndex,
                            )
                        }
                if (traceContexts.any { it.sourceUri.startsWith("http://") || it.sourceUri.startsWith("https://") }) {
                    dataSourceFactory.setRemotePlaybackTrackContexts(traceContexts)
                } else {
                    dataSourceFactory.clearRemotePlaybackTrackContexts()
                }

                val positionAuthority =
                    if (restoredPlay) {
                        "DURABLE_RESTORED_POSITION"
                    } else if (startTimeOffsetMillis == USE_SAVED_TRACK_PROGRESS) {
                        "DURABLE_TRACK_PROGRESS"
                    } else {
                        "EXPLICIT_REQUEST"
                    }
                startupTiming.positionApplyRequest(
                    persistedAbsoluteBookPositionMs = persistedAbsoluteBookPositionMs,
                    selectedTrackId = appliedTrack.id,
                    selectedTrackIndex = appliedTrackIndex,
                    calculatedTrackRelativePositionMs = appliedTrackPositionMs,
                    canonicalChapterId = appliedChapter?.id,
                    canonicalChapterIndex = appliedChapter?.index,
                    calculatedChapterRelativePositionMs = appliedChapterPositionMs,
                    authority = positionAuthority,
                )

                if (!playbackStartCoordinator.isCurrent(startSession)) {
                    Timber.i(
                        "[PlaybackLifecycle] PLAYBACK_REQUEST_SUPERSEDED requestId=$requestId " +
                            "reason=before_player_apply book=$bookId",
                    )
                    return@launch
                }

                // NOTE: We used to refresh the auth token here by calling setDefaultRequestProperties,
                // but that method REPLACES all headers (including X-Plex-Platform, X-Plex-Client-Identifier,
                // X-Plex-Client-Profile-Extra, etc.) which causes 500 errors from Plex server.
                // Phase 3: The token is now library-aware via currentLibraryId set above.
                // PlexHttpDataSourceFactory reads the library-specific token on each createDataSource() call.
                val factory =
                    SchemeAwarePlaybackDataSourceFactory(
                        context = appContext,
                        remoteFactory = dataSourceFactory,
                        localTiming = startupTiming,
                        localTraceContexts = localTraceContexts,
                    )
                when (player) {
                    is ExoPlayer -> {
                        Timber.i("[PlaybackInput] PLAY_HANDLER_PLAYER_PREPARE id=$requestId")
                        Timber.d("[PlaybackSource] PLAYER_PREPARE id=$requestId")
                        if (restoredPlay) Timber.i("[PlaybackLifecycle] RESTORED_PLAYER_PREPARE id=$requestId")
                        val mediaSources =
                            metadataList.toMediaSources(
                                dataSourceFactory = factory,
                                extractorDiagnostics = { event, detail ->
                                    remoteTiming?.markExtractor(event, detail)
                                },
                                extractorPosition = { position ->
                                    remoteTiming?.recordExtractorInputPosition(position)
                                },
                                localExtractorDiagnostics = { event, detail ->
                                    startupTiming.mark(event, detail)
                                },
                                localExtractorPosition = { position ->
                                    startupTiming.mark(
                                        "MEDIA3_EXTRACTOR_INPUT_POSITION",
                                        "position=$position",
                                    )
                                },
                            )
                        startupTiming.mediaItemReady()
                        if (startingCandidate?.localFile != null) startupTiming.localMediaItemCreated()
                        remoteTiming?.mark("PLAYER_PREPARE")
                        startupTiming.playerPrepare()
                        MigrationBaselineCounters.increment(MigrationBaselineCounters.Key.PLAYER_QUEUE_BUILDS)
                        player.setMediaSources(mediaSources)
                        player.prepare()
                        if (restoredPlay) {
                            Timber.i("[PlaybackLifecycle] RESTORED_QUEUE_READY id=$requestId items=${mediaSources.size}")
                        }
                    }
                    else -> throw NoWhenBranchMatchedException("Unknown media player")
                }

                // Load the audiobook into PlaybackStateController
                val chapters = book.chapters.ifEmpty { tracks.asChapterList(book.id) }
                playbackStateController.loadAudiobook(
                    audiobook = book,
                    tracks = normalizedTracks,
                    chapters = chapters,
                    startTrackIndex = startingTrackIndex,
                    startPositionMs = trackListStateManager.currentTrackProgress,
                )

                // Keep calling currentlyPlaying.update() for backward compatibility
                currentlyPlaying.update(
                    book = book,
                    tracks = normalizedTracks,
                    track = startingTrack.copy(progress = trackListStateManager.currentTrackProgress),
                )

                mediaSession.setQueueTitle(book.title)
                mediaSession.setMetadata(metadataList[startingTrackIndex])

                player.seekTo(
                    appliedTrackIndex,
                    appliedTrackPositionMs,
                )
                startupTiming.positionApplied(
                    persistedAbsoluteBookPositionMs = persistedAbsoluteBookPositionMs,
                    selectedTrackId = appliedTrack.id,
                    selectedTrackIndex = appliedTrackIndex,
                    calculatedTrackRelativePositionMs = appliedTrackPositionMs,
                    canonicalChapterId = appliedChapter?.id,
                    canonicalChapterIndex = appliedChapter?.index,
                    calculatedChapterRelativePositionMs = appliedChapterPositionMs,
                    authority = positionAuthority,
                )
                if (restoredPlay) {
                    Timber.i(
                        "[PlaybackLifecycle] RESTORED_SEEK id=$requestId track=${startingTrack.id} " +
                            "positionMs=${trackListStateManager.currentTrackProgress}",
                    )
                }

                // Set playWhenReady AFTER player is prepared and seeked
                val effectivePlayWhenReady = startSession.shouldPlayWhenReady() || playWhenReady
                currentPlayer.playWhenReady = effectivePlayWhenReady
                Timber.d("[PlaybackSource] PLAYER_PLAY_REQUESTED id=$requestId ready=$effectivePlayWhenReady")
                if (restoredPlay && playWhenReady) {
                    Timber.i("[PlaybackLifecycle] RESTORED_PLAY id=$requestId")
                }
                if (effectivePlayWhenReady) Timber.i("[PlaybackInput] PLAY_HANDLER_STARTED id=$requestId")

                // Cache-flag repair is local bookkeeping, not a prerequisite for opening a
                // validated file. Complete it after Media3 has been allowed to start.
                serviceScope.launch(Dispatchers.IO) {
                    playbackSourcePlanner.reconcileCacheState(localPlan, trackRepository::updateCachedStatus)
                }

                // Inform Plex asynchronously. This preserves dashboard reporting without putting
                // server resolution or /playQueues on the player initialization critical path.
                plexPlaybackSessionStarter.start(
                    requestId = requestId,
                    bookId = book.id,
                    libraryId = book.libraryId,
                )

                Timber.d("[VoiceCommandTrace] playBook EXIT - success")
            }
            startupJob.invokeOnCompletion { playbackStartCoordinator.complete(startSession) }
        }

        private fun requestPlaybackStart(
            bookId: String,
            extras: Bundle,
            trigger: PlaybackStartCoordinator.Trigger,
            wantsPlayWhenReady: Boolean,
        ): PlaybackStartCoordinator.RequestResult {
            val result =
                playbackStartCoordinator.request(
                    key =
                        PlaybackStartCoordinator.RequestKey(
                            bookId = bookId,
                            trackId = extras.getString(KEY_SEEK_TO_TRACK_WITH_ID, ACTIVE_TRACK),
                            startOffsetMs = extras.getLong(KEY_START_TIME_TRACK_OFFSET, USE_SAVED_TRACK_PROGRESS),
                        ),
                    trigger = trigger,
                    wantsPlayWhenReady = wantsPlayWhenReady,
                )
            if (result.joined) {
                Timber.i(
                    "[PlaybackLifecycle] PLAYBACK_REQUEST_JOINED logicalStartId=${result.session.logicalStartId} " +
                        "trigger=$trigger book=$bookId track=${result.session.key.trackId}",
                )
            }
            return result
        }

        private suspend fun resolveRemoteSource(
            track: MediaItemTrack,
            useDecisionEndpoint: Boolean = true,
            directServerUrlCache: MutableMap<String, String?> = mutableMapOf(),
        ): String =
            withContext(Dispatchers.IO) {
                MediaItemTrack.streamingUrlCache[track.id]?.let { return@withContext it }
                if (useDecisionEndpoint) {
                    playbackUrlResolver.resolveStreamingUrl(track)?.let { return@withContext it }
                }

                if (!directServerUrlCache.containsKey(track.libraryId)) {
                    directServerUrlCache[track.libraryId] = playbackUrlResolver.resolveServerUrl(track.libraryId)
                }
                directServerUrlCache[track.libraryId]?.let { serverUrl ->
                    return@withContext track.getRemoteTrackSource(serverUrl)
                }

                throw IllegalStateException("Remote source unavailable without an explicit Plex context for ${track.id}")
            }

        private suspend fun handlePlayBookWithNoTracks(
            bookId: String,
            tracks: List<MediaItemTrack>,
            extras: Bundle,
            playWhenReady: Boolean,
            startSession: PlaybackStartCoordinator.Session,
        ) {
            Timber.d("[VoiceCommandTrace] handlePlayBookWithNoTracks ENTER - bookId: $bookId")
            Timber.i("No known tracks for book: $bookId, attempting to fetch them")

            // Get the audiobook first to access libraryId
            val audiobook = bookRepository.getAudiobookAsync(bookId)
            if (audiobook == null) {
                Timber.e("[VoiceCommandTrace] handlePlayBookWithNoTracks EXIT - audiobook not found")
                return
            }

            // Tracks haven't been loaded by UI for this track, so load it here
            val networkTracks =
                withContext(Dispatchers.IO) {
                    trackRepository.loadTracksForAudiobook(bookId, audiobook.libraryId)
                }
            if (networkTracks is Ok) {
                bookRepository.updateTrackData(
                    bookId,
                    networkTracks.value.getProgress(),
                    networkTracks.value.getDuration(),
                    networkTracks.value.size,
                )
                bookRepository.syncAudiobook(audiobook, tracks)
                playBook(bookId, extras, playWhenReady, startSession = startSession)
                Timber.d("[VoiceCommandTrace] handlePlayBookWithNoTracks EXIT - success, retrying playBook")
            } else {
                Timber.d("[VoiceCommandTrace] handlePlayBookWithNoTracks EXIT - failed to fetch tracks")
            }
        }

        private fun chapterAtForTrace(
            chapters: List<Chapter>,
            trackId: String,
            trackPositionMs: Long,
        ): Chapter? {
            val trackChapters = chapters.filter { it.trackId == trackId }
            return trackChapters.firstOrNull {
                trackPositionMs >= it.startTimeOffset && trackPositionMs < it.endTimeOffset
            } ?: trackChapters
                .filter { it.startTimeOffset <= trackPositionMs }
                .maxByOrNull { it.startTimeOffset }
        }

        private data class RewindDecision(
            val durationMs: Long,
            val reason: String,
        )

        private fun calculateRewindDecision(book: Audiobook?): RewindDecision {
            if (!prefsRepo.autoRewind) return RewindDecision(0L, "preference_disabled")
            val millisSinceLastListen = System.currentTimeMillis() - (book?.lastViewedAt ?: 0L)
            val secondsSinceLastListen = millisSinceLastListen / (1000)
            return when {
                secondsSinceLastListen in 15..60 -> RewindDecision(5 * 1000L, "last_listen_age_15_to_60s")
                secondsSinceLastListen in 60..(60 * 60) -> RewindDecision(10 * 1000L, "last_listen_age_60s_to_1h")
                secondsSinceLastListen > (60 * 60 * 24) -> RewindDecision(20 * 1000L, "last_listen_age_over_24h")
                else -> RewindDecision(0L, "last_listen_age_outside_rewind_windows")
            }
        }

        /**
         * Resume playback, assuming that service is starting from death. We cannot assume that
         * UI exists or that the requisite setup has happened, including connecting to a server or
         * refreshing data.
         */
        private fun resumePlayFromEmpty(playWhenReady: Boolean) {
            serviceScope.launch {
                try {
                    Timber.i("[NowPlaying] RESUME_REQUEST playWhenReady=$playWhenReady")
                    Timber.i("[PlaybackInput] PLAY_HANDLER_RESTORE_START")

                    // Restore from the durable logical state first. This path reads Room and uses
                    // PlaybackSourcePlanner, so a downloaded book can resume while Plex is
                    // disconnected and without waiting for a connection observer.
                    playbackStateController.restorePersistedState()
                    val restoredState = playbackStateController.currentState
                    Timber.i("[PlaybackInput] PLAY_HANDLER_RESTORE_COMPLETE hasMedia=${restoredState.hasMedia}")
                    val restoredBook = restoredState.audiobook
                    if (restoredState.hasMedia && restoredBook != null) {
                        val restoredTracks =
                            withContext(Dispatchers.IO) {
                                trackRepository.getTracksForAudiobookAsync(restoredBook.id)
                            }
                        Timber.i(
                            "[PlaybackLifecycle] RESTORED_QUEUE_REBUILD book=${restoredBook.id} " +
                                "track=${restoredState.currentTrack?.id} positionMs=${restoredState.currentTrackPositionMs}",
                        )
                        Timber.d(
                            "[PlaybackLifecycle] RESTORED_TRACK_FOUND book=${restoredBook.id} " +
                                "count=${restoredTracks.size} source=ROOM",
                        )
                        val extras =
                            Bundle().apply {
                                putString(KEY_SEEK_TO_TRACK_WITH_ID, restoredState.currentTrack?.id ?: ACTIVE_TRACK)
                                putLong(KEY_START_TIME_TRACK_OFFSET, restoredState.currentTrackPositionMs)
                            }
                        val request =
                            requestPlaybackStart(
                                bookId = restoredBook.id,
                                extras = extras,
                                trigger = PlaybackStartCoordinator.Trigger.RESTORE,
                                wantsPlayWhenReady = playWhenReady,
                            )
                        playBook(
                            restoredBook.id,
                            extras,
                            playWhenReady,
                            restoredPlay = true,
                            restoredTracks = restoredTracks,
                            startSession = request.session,
                            superseded = request.superseded,
                        )
                        return@launch
                    }

                    // Legacy fallback for an incomplete local record. It remains bounded by the
                    // normal command path, but no longer waits for Plex connectivity before it can
                    // attempt reconstruction.
                    val mostRecentBook = bookRepository.getMostRecentlyPlayed()
                    if (mostRecentBook == EMPTY_AUDIOBOOK) {
                        onSetPlaybackError(
                            android.support.v4.media.session.PlaybackStateCompat.ERROR_CODE_APP_ERROR,
                            appContext.getString(local.oss.chronicle.R.string.auto_error_library_empty),
                        )
                        return@launch
                    }
                    if (playWhenReady && !checkAuthenticationOrError()) {
                        return@launch
                    }
                    Timber.i("[NowPlaying] RESUME_SOURCE_REMOTE book=${mostRecentBook.id}")
                    val fallbackExtras = Bundle()
                    val request =
                        requestPlaybackStart(
                            bookId = mostRecentBook.id,
                            extras = fallbackExtras,
                            trigger = PlaybackStartCoordinator.Trigger.RESTORE,
                            wantsPlayWhenReady = playWhenReady,
                        )
                    if (playWhenReady) {
                        playBook(
                            mostRecentBook.id,
                            fallbackExtras,
                            true,
                            startSession = request.session,
                            superseded = request.superseded,
                        )
                    } else {
                        playBook(
                            mostRecentBook.id,
                            fallbackExtras,
                            false,
                            startSession = request.session,
                            superseded = request.superseded,
                        )
                    }
                } catch (e: Exception) {
                    Timber.e(e, "[AndroidAuto] Error in resumePlayFromEmpty")
                    Timber.e(e, "[PlaybackLifecycle] NOW_PLAYING_RESTORE_FAILED reason=exception")
                    onSetPlaybackError(
                        android.support.v4.media.session.PlaybackStateCompat.ERROR_CODE_APP_ERROR,
                        appContext.getString(local.oss.chronicle.R.string.auto_error_playback_failed),
                    )
                }
            }
        }

        // Kill the playback service when stop() is called, so Service can be recreated when needed
        // with the correct info from global storage
        override fun onStop() {
            sleepTimer.cancel()
            val physicalTrackId = currentPlayer.currentMediaItem?.mediaId
                ?: mediaController.metadata?.id
                ?: TRACK_NOT_FOUND
            val physicalTrackPositionMs = currentPlayer.currentPosition.coerceAtLeast(0L)
            Timber.i(
                "[PlaybackLifecycle] MEDIA_STOP_RECEIVED source=EXPLICIT_STOP " +
                    "track=$physicalTrackId position=$physicalTrackPositionMs",
            )
            if (physicalTrackId != TRACK_NOT_FOUND) {
                // Queue the remote stop snapshot before the player is torn down. This is separate
                // from the controller-owned final local snapshot below.
                progressUpdater.updateProgressWithoutParameters(MediaPlayerService.PLEX_STATE_STOPPED)
            }
            playbackStateController.persistFinalPositionAndClear(
                trackId = physicalTrackId,
                trackPositionMs = physicalTrackPositionMs,
                source = PlaybackStateController.FINAL_SNAPSHOT_SOURCE_EXPLICIT_STOP,
            )

            Timber.i("Stopping media playback")
            currentPlayer.stop()
            mediaSession.setPlaybackState(EMPTY_PLAYBACK_STATE)

            // Clear streaming URL cache when stopping playback
            playbackUrlResolver.clearCache()

            // Clear play queue item cache to prevent stale IDs
            plexProgressReporter.clearPlayQueueCache()

            foregroundServiceController.stopForegroundService(true)
            serviceController.stopService()
        }

        /**
         * Logs and clears the voice command latency if a voice command is pending.
         * Should be called when playback actually starts.
         */
        fun logVoiceCommandLatencyIfPending() {
            voiceCommandStartTime?.let { startTime ->
                val latencyMs = System.currentTimeMillis() - startTime
                Timber.i("[VoiceCommandLatency] Voice command latency: ${latencyMs}ms (from command received to playback started)")
                voiceCommandStartTime = null // Clear after logging
            }
        }
    }
