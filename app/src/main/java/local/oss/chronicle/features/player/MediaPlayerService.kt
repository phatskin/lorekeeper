@file:Suppress("UnsafeOptInUsageError")

package local.oss.chronicle.features.player

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaDescriptionCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaControllerCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.view.KeyEvent
import android.view.KeyEvent.KEYCODE_MEDIA_STOP
import androidx.core.content.IntentCompat
import androidx.lifecycle.Observer
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import androidx.media.MediaBrowserServiceCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import kotlinx.coroutines.*
import local.oss.chronicle.BuildConfig
import local.oss.chronicle.R
import local.oss.chronicle.application.ChronicleApplication
import local.oss.chronicle.application.Injector
import local.oss.chronicle.data.local.IBookRepository
import local.oss.chronicle.data.local.ITrackRepository
import local.oss.chronicle.data.local.ITrackRepository.Companion.TRACK_NOT_FOUND
import local.oss.chronicle.data.local.LibrarySyncRepository
import local.oss.chronicle.data.local.PrefsRepo
import local.oss.chronicle.data.model.EMPTY_AUDIOBOOK
import local.oss.chronicle.data.model.EMPTY_CHAPTER
import local.oss.chronicle.data.model.MediaItemTrack
import local.oss.chronicle.data.model.getActiveTrack
import local.oss.chronicle.data.model.getProgress
import local.oss.chronicle.data.model.toMediaItem
import local.oss.chronicle.data.sources.plex.*
import local.oss.chronicle.data.sources.plex.IPlexLoginRepo.LoginState.*
import local.oss.chronicle.data.sources.plex.model.getDuration
import local.oss.chronicle.features.currentlyplaying.CurrentlyPlaying
import local.oss.chronicle.features.player.SleepTimer.Companion.ARG_SLEEP_TIMER_ACTION
import local.oss.chronicle.features.player.SleepTimer.Companion.ARG_SLEEP_TIMER_DURATION_MILLIS
import local.oss.chronicle.features.player.SleepTimer.SleepTimerAction
import local.oss.chronicle.injection.components.DaggerServiceComponent
import local.oss.chronicle.injection.modules.ServiceModule
import local.oss.chronicle.util.Event
import local.oss.chronicle.util.PackageValidator
import local.oss.chronicle.util.ServiceUtils
import timber.log.Timber
import javax.inject.Inject
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime

/** The service responsible for media playback, notification */
@ExperimentalCoroutinesApi
@OptIn(ExperimentalTime::class)
class MediaPlayerService :
    MediaBrowserServiceCompat(),
    ForegroundServiceController,
    ServiceController,
    IPlaybackErrorReporter,
    SleepTimer.SleepTimerBroadcaster,
    local.oss.chronicle.features.currentlyplaying.OnChapterChangeListener {
    val serviceJob: CompletableJob = SupervisorJob()
    val serviceScope = CoroutineScope(Dispatchers.Main + serviceJob)

    @Inject
    lateinit var onMediaChangedCallback: OnMediaChangedCallback

    @Inject
    lateinit var packageValidator: PackageValidator

    @Inject
    lateinit var notificationBuilder: NotificationBuilder

    @Inject
    lateinit var plexConfig: PlexConfig

    @Inject
    lateinit var becomingNoisyReceiver: BecomingNoisyReceiver

    @Inject
    lateinit var mediaSession: MediaSessionCompat

    @Inject
    lateinit var mediaController: MediaControllerCompat

    @Inject
    lateinit var exoPlayer: ExoPlayer

    @Inject
    lateinit var currentlyPlaying: CurrentlyPlaying

    @Inject
    lateinit var bookRepository: IBookRepository

    @Inject
    lateinit var trackRepository: ITrackRepository

    @Inject
    lateinit var trackListManager: TrackListStateManager

    @Inject
    lateinit var mediaSessionCallback: AudiobookMediaSessionCallback

    @Inject
    lateinit var prefsRepo: PrefsRepo

    @Inject
    lateinit var plexPrefs: PlexPrefsRepo

    @Inject
    lateinit var plexLoginRepo: IPlexLoginRepo

    @Inject
    lateinit var playbackStateController: PlaybackStateController

    @Inject
    lateinit var playbackSourceRegistry: PlaybackSourceRegistry

    @Inject
    lateinit var downloadedMediaLocator: DownloadedMediaLocator

    @Inject
    lateinit var voiceCommandBridgeAudio: VoiceCommandBridgeAudio

    @Inject
    lateinit var librarySyncRepository: LibrarySyncRepository

    private var lastRetainedLocalTrackId: String? = null

    companion object {
        /** Strings used by plex to indicate playback state */
        const val PLEX_STATE_PLAYING = "playing"
        const val PLEX_STATE_STOPPED = "stopped"
        const val PLEX_STATE_PAUSED = "paused"

        /** Strings used to indicate playback errors */
        const val ACTION_PLAYBACK_ERROR = "playback error action intent"
        const val PLAYBACK_ERROR_MESSAGE = "playback error message"

        /**
         * Boolean extra on [ACTION_PLAYBACK_ERROR] indicating the error is being recovered from
         * (fix #3). When `true`, UI should show a transient "Reconnecting…" state; on success a
         * [ACTION_PLAYBACK_RECOVERED] broadcast follows, on failure the same
         * [ACTION_PLAYBACK_ERROR] action is re-sent with this extra set to `false`. Defaults to
         * `false` for receivers that don't read it (backwards-compatible).
         */
        const val EXTRA_IS_RECOVERING = "playback error is recovering"

        /**
         * Broadcast sent by [PlaybackErrorRecoveryHandler] after a recoverable network failure has
         * been successfully recovered (cache flushed, player re-prepared). UI can dismiss the
         * "Reconnecting…" affordance on receipt.
         */
        const val ACTION_PLAYBACK_RECOVERED = "playback recovered action intent"

        /**
         * Key for storing absolute track position in PlaybackStateCompat extras.
         * This is used to avoid confusion with chapter-relative position stored in PlaybackStateCompat.position
         */
        const val EXTRA_ABSOLUTE_TRACK_POSITION = "ABSOLUTE_TRACK_POSITION"

        /**
         * Key indicating playback start time offset relative to the start of the track being
         * played (only use for, m4b chapters, as mp3 durations are generally too imprecise)
         */
        const val KEY_START_TIME_TRACK_OFFSET = "track index bundle 2939829 tubers"

        // Key indicating the ID of the track to begin playback at
        const val KEY_SEEK_TO_TRACK_WITH_ID = "MediaPlayerService.key_seek_to_track_with_id"

        // Value indicating to begin playback at the most recently listened position
        const val ACTIVE_TRACK = "__ACTIVE_TRACK__"
        const val USE_SAVED_TRACK_PROGRESS = Long.MIN_VALUE + 22250L

        private const val CHRONICLE_MEDIA_ROOT_ID = "chronicle_media_root_id"
        private const val CHRONICLE_MEDIA_EMPTY_ROOT = "empty root"
        private const val CHRONICLE_MEDIA_SEARCH_SUPPORTED = "android.media.browse.SEARCH_SUPPORTED"

        /**
         * Exoplayer back-buffer (millis to keep of playback prior to current location)
         *
         * @see DefaultLoadControl.Builder.setBufferDurationsMs
         */
        val EXOPLAYER_BACK_BUFFER_DURATION_MILLIS: Int = 120.seconds.inWholeMilliseconds.toInt()

        /**
         * Exoplayer min-buffer (the minimum millis of buffer which exo will attempt to keep in
         * memory)
         *
         * @see DefaultLoadControl.Builder.setBufferDurationsMs
         */
        val EXOPLAYER_MIN_BUFFER_DURATION_MILLIS: Int = 10.seconds.inWholeMilliseconds.toInt()

        /**
         * Exoplayer max-buffer (the maximum duration of buffer which Exoplayer will store in memory)
         *
         * @see DefaultLoadControl.Builder.setBufferDurationsMs
         */
        val EXOPLAYER_MAX_BUFFER_DURATION_MILLIS: Int = 360.seconds.inWholeMilliseconds.toInt()

        /** Ignore sub-second state churn when deciding whether buffering was user-visible. */
        private const val MIN_BUFFERING_INCIDENT_DURATION_MS = 1_500L
    }

    @Inject
    lateinit var sleepTimer: SleepTimer

    @Inject
    lateinit var progressUpdater: ProgressUpdater

    private fun mediaBrowserCompatStringField(name: String): String? {
        return runCatching { MediaBrowserCompat::class.java.getField(name).get(null) as? String }
            .getOrElse {
                runCatching {
                    MediaBrowserCompat.MediaItem::class.java.getField(name).get(null) as? String
                }.getOrNull()
            }
    }

    private fun mediaBrowserCompatIntField(name: String): Int? {
        return runCatching { MediaBrowserCompat::class.java.getField(name).getInt(null) }
            .getOrElse {
                runCatching { MediaBrowserCompat.MediaItem::class.java.getField(name).getInt(null) }.getOrNull()
            }
    }

    @Inject
    lateinit var mediaSource: PlexMediaRepository

    @Inject
    lateinit var localBroadcastManager: LocalBroadcastManager

    @Inject
    lateinit var connectionRefreshCoordinator: ConnectionRefreshCoordinator

    @Inject
    lateinit var playbackUrlResolver: PlaybackUrlResolver

    @Inject
    lateinit var plexDataSourceFactory: PlexHttpDataSourceFactory

    /**
     * Recovery handler for network-y playback errors (fix #3). Built lazily after Dagger injection
     * because it needs access to the injected fields + [serviceScope] + [currentPlayer].
     */
    private val recoveryHandler: PlaybackErrorRecoveryHandler by lazy { buildRecoveryHandler() }

    var currentPlayer: Player? = null

    /** Rolling diagnostics enabled only for debug and beta builds. */
    private var audioStutterDiagnostics: AudioStutterDiagnostics? = null
    private var mainThreadStallDetector: DebugMainThreadStallDetector? = null
    private var bufferingStartedElapsedMs: Long? = null

    private var sessionErrorMessage: String? = null
    private var isErrorState: Boolean = false
    private var sessionCustomActions: List<PlaybackStateCompat.CustomAction> = emptyList()
    private val timelineWindow = Timeline.Window()

    /** Track last pause update time for debouncing */
    private var lastPauseUpdateTime = 0L
    private val PAUSE_UPDATE_DEBOUNCE_MS = 500L

    override fun onCreate() {
        super.onCreate()

        Timber.d("[TokenInjection] MediaPlayerService.onCreate() starting - about to inject dependencies")

        DaggerServiceComponent.builder()
            .appComponent((application as ChronicleApplication).appComponent)
            .serviceModule(ServiceModule(this))
            .build()
            .inject(this)

        Timber.d("[TokenInjection] MediaPlayerService.onCreate() - dependencies injected")

        if (BuildConfig.DIAGNOSTICS_ENABLED) {
            val diagnostics =
                AudioStutterDiagnostics(
                    store = AudioStutterDiagnosticsStore.from(applicationContext),
                    snapshotProvider = ::playbackDiagnosticSnapshot,
                )
            audioStutterDiagnostics = diagnostics
            AudioStutterDiagnosticsRegistry.attach(diagnostics)
            diagnostics.startAudioRouteMonitoring(applicationContext)
            mainThreadStallDetector =
                DebugMainThreadStallDetector(
                    recorder = diagnostics,
                    snapshotProvider = ::playbackDiagnosticSnapshot,
                ).also { it.start() }
        }

        // Verify tokens after injection
        Timber.d(
            "[TokenInjection] Post-injection token check: " +
                "serverTokenPresent=${!plexPrefs.server?.accessToken.isNullOrBlank()}, " +
                "userTokenPresent=${!plexPrefs.user?.authToken.isNullOrBlank()}, " +
                "accountTokenPresent=${plexPrefs.accountAuthToken.isNotBlank()}",
        )

        ServiceUtils.notifyServiceStarted(this)

        Timber.i("Service created! $this")

        // Initialize TTS early so it's ready for voice commands
        voiceCommandBridgeAudio.initialize()

        updateAudioAttrs(exoPlayer)

        prefsRepo.registerPrefsListener(prefsListener)

        serviceScope.launch(Injector.get().unhandledExceptionHandler()) { mediaSource.load() }

        mediaSession.setPlaybackState(PlaybackStateCompat.Builder().build())
        mediaSession.setCallback(mediaSessionCallback)

        updateCustomActions()
        switchToPlayer(exoPlayer)

        mediaController.registerCallback(onMediaChangedCallback)

        // Register chapter change listener to update metadata when chapter changes
        currentlyPlaying.setOnChapterChangeListener(this)

        // Observe PlaybackStateController to keep MediaSession in sync
        // This ensures Android Auto and other media clients always have current state
        serviceScope.launch(Injector.get().unhandledExceptionHandler()) {
            playbackStateController.state.collect { state ->
                Timber.d(
                    "[AndroidAuto] PlaybackStateController state changed: hasMedia=${state.hasMedia}, " +
                        "isPlaying=${state.isPlaying}, trackIndex=${state.currentTrackIndex}",
                )
                if (state.hasMedia && exoPlayer.playbackState == Player.STATE_IDLE) {
                    updateSessionMetadataFromState(state)
                    mediaSession.setQueueTitle(state.audiobook?.title)
                }
                // Trigger MediaSession update when controller state changes
                updateSessionPlaybackState()
            }
        }

        // startForeground has to be called within 5 seconds of starting the service or the app
        // will ANR (on Android 9.0 and above, maybe earlier). Call it SYNCHRONOUSLY with an
        // art-free notification so we never miss the window behind a blocking network image
        // fetch, then refresh with artwork asynchronously.
        startForegroundSafely()
        serviceScope.launch(Injector.get().unhandledExceptionHandler()) {
            val notification = notificationBuilder.buildNotification(mediaSession.sessionToken)
            if (notification != null) {
                // Update the existing foreground notification with artwork.
                startForeground(NOW_PLAYING_NOTIFICATION, notification)
            }
        }

        localBroadcastManager.registerReceiver(
            sleepTimerBroadcastReceiver,
            IntentFilter(SleepTimer.ACTION_SLEEP_TIMER_CHANGE),
        )

        invalidatePlaybackParams()
        progressUpdater.startRegularProgressUpdates()

        plexConfig.connectionState.observeForever(serverChangedListener)
        plexLoginRepo.loginEvent.observeForever(loginStateObserver)
        librarySyncRepository.isRefreshing.observeForever(librarySyncObserver)
    }

    private fun updateAudioAttrs(exoPlayer: ExoPlayer) {
        exoPlayer.setAudioAttributes(
            AudioAttributes.Builder()
                .setContentType(
                    if (prefsRepo.pauseOnFocusLost) C.AUDIO_CONTENT_TYPE_SPEECH else C.AUDIO_CONTENT_TYPE_MUSIC,
                )
                .setUsage(C.USAGE_MEDIA)
                .build(),
            true,
        )
    }

    private fun playbackDiagnosticSnapshot(): PlaybackDiagnosticSnapshot {
        val player = currentPlayer
        val trackId = player?.currentMediaItem?.mediaId ?: playbackStateController.currentState.currentTrack?.id
        val source =
            when (trackId?.let(playbackSourceRegistry::sourceFor)) {
                is PlaybackSource.LocalFile -> "LOCAL"
                is PlaybackSource.RemoteUrl -> "REMOTE"
                is PlaybackSource.IncompleteLocal -> "INCOMPLETE_LOCAL"
                is PlaybackSource.UnavailableOffline -> "UNAVAILABLE_OFFLINE"
                null -> "UNKNOWN"
            }
        return PlaybackDiagnosticSnapshot(
            bookId = playbackStateController.currentState.audiobook?.id,
            trackId = trackId,
            source = source,
            positionMs = player?.currentPosition,
            bufferedPositionMs = player?.bufferedPosition,
            durationMs = player?.duration,
            playbackState = player?.playbackState,
            isPlaying = player?.isPlaying,
            playWhenReady = player?.playWhenReady,
            suppressionReason = player?.playbackSuppressionReason,
            playbackSpeed = player?.playbackParameters?.speed,
            mediaItemIndex = player?.currentMediaItemIndex,
        )
    }

    private fun recordAudioDiagnostic(
        type: String,
        detail: String = "",
        automaticReason: String? = null,
    ) {
        val diagnostics = audioStutterDiagnostics ?: return
        val snapshot = playbackDiagnosticSnapshot()
        diagnostics.record(type, snapshot, detail)
        automaticReason?.let { diagnostics.captureAutomatic(it, snapshot, detail) }
    }

    private fun playbackStateName(state: Int): String =
        when (state) {
            Player.STATE_IDLE -> "IDLE"
            Player.STATE_BUFFERING -> "BUFFERING"
            Player.STATE_READY -> "READY"
            Player.STATE_ENDED -> "ENDED"
            else -> state.toString()
        }

    private fun playWhenReadyReasonName(reason: Int): String =
        when (reason) {
            Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST -> "USER_REQUEST"
            Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS -> "AUDIO_FOCUS_LOSS"
            Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY -> "AUDIO_BECOMING_NOISY"
            Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE -> "REMOTE"
            Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM -> "END_OF_MEDIA_ITEM"
            Player.PLAY_WHEN_READY_CHANGE_REASON_SUPPRESSED_TOO_LONG -> "SUPPRESSED_TOO_LONG"
            else -> reason.toString()
        }

    private fun suppressionReasonName(reason: Int): String =
        when (reason) {
            Player.PLAYBACK_SUPPRESSION_REASON_NONE -> "NONE"
            Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS -> "TRANSIENT_AUDIO_FOCUS_LOSS"
            Player.PLAYBACK_SUPPRESSION_REASON_UNSUITABLE_AUDIO_ROUTE -> "UNSUITABLE_AUDIO_ROUTE"
            Player.PLAYBACK_SUPPRESSION_REASON_UNSUITABLE_AUDIO_OUTPUT -> "UNSUITABLE_AUDIO_OUTPUT"
            else -> reason.toString()
        }

    private fun discontinuityReasonName(reason: Int): String =
        when (reason) {
            Player.DISCONTINUITY_REASON_AUTO_TRANSITION -> "AUTO_TRANSITION"
            Player.DISCONTINUITY_REASON_SEEK -> "SEEK"
            Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT -> "SEEK_ADJUSTMENT"
            Player.DISCONTINUITY_REASON_SKIP -> "SKIP"
            Player.DISCONTINUITY_REASON_REMOVE -> "REMOVE"
            Player.DISCONTINUITY_REASON_INTERNAL -> "INTERNAL"
            Player.DISCONTINUITY_REASON_SILENCE_SKIP -> "SILENCE_SKIP"
            else -> reason.toString()
        }

    private fun updateCustomActions() {
        sessionCustomActions = buildCustomActions(prefsRepo)
        updateSessionPlaybackState()
    }

    private fun setSessionCustomErrorMessage(message: String?, notifyUi: Boolean = true) {
        if (message != null) {
            // When setting error message, also set STATE_ERROR
            setPlaybackStateError(PlaybackStateCompat.ERROR_CODE_APP_ERROR, message, notifyUi)
        } else {
            // Clear error state
            sessionErrorMessage = null
            isErrorState = false
            updateSessionPlaybackState()
        }
    }

    /**
     * Sets the MediaSession playback state to STATE_ERROR with appropriate error code and message.
     * This ensures Android Auto displays the error to the user instead of failing silently.
     *
     * @param errorCode PlaybackStateCompat error code (e.g., ERROR_CODE_AUTHENTICATION_EXPIRED)
     * @param errorMessage User-facing error message to display in Android Auto
     */
    override fun setPlaybackStateError(
        errorCode: Int,
        errorMessage: String,
    ) = setPlaybackStateError(errorCode, errorMessage, notifyUi = true)

    private fun setPlaybackStateError(
        errorCode: Int,
        errorMessage: String,
        notifyUi: Boolean,
    ) {
        Timber.e("[AndroidAuto] Setting error state: code=$errorCode, message=$errorMessage")

        // Stop current playback when entering error state
        currentPlayer?.playWhenReady = false

        isErrorState = true
        sessionErrorMessage = errorMessage

        val errorState =
            PlaybackStateCompat.Builder()
                .setActions(basePlaybackActions())
                .setState(
                    PlaybackStateCompat.STATE_ERROR,
                    PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN,
                    0f,
                )
                .setErrorMessage(errorCode, errorMessage)
                .build()

        mediaSession.setPlaybackState(errorState)
        if (notifyUi) {
            localBroadcastManager.sendBroadcast(
                Intent(ACTION_PLAYBACK_ERROR).apply {
                    putExtra(PLAYBACK_ERROR_MESSAGE, errorMessage)
                    putExtra(EXTRA_IS_RECOVERING, false)
                },
            )
            Timber.i("[UI_ERROR_EMITTED] source=MediaPlayerService code=$errorCode")
        }
    }

    /**
     * Clears the error state when playback starts successfully.
     */
    override fun clearPlaybackError() {
        if (isErrorState) {
            Timber.d("[AndroidAuto] Clearing error state")
            isErrorState = false
            sessionErrorMessage = null
            updateSessionPlaybackState()
        }
    }

    override fun broadcastUpdate(
        sleepTimerAction: SleepTimerAction,
        durationMillis: Long,
    ) {
        val broadcastIntent =
            Intent(SleepTimer.ACTION_SLEEP_TIMER_STATE).apply {
                putExtra(ARG_SLEEP_TIMER_ACTION, sleepTimerAction)
                putExtra(ARG_SLEEP_TIMER_DURATION_MILLIS, durationMillis)
            }
        localBroadcastManager.sendBroadcast(broadcastIntent)
    }

    private val sleepTimerBroadcastReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context?,
                intent: Intent?,
            ) {
                if (intent != null) {
                    val durationMillis = intent.getLongExtra(ARG_SLEEP_TIMER_DURATION_MILLIS, 0L)
                    val action =
                        IntentCompat.getSerializableExtra(
                            intent,
                            ARG_SLEEP_TIMER_ACTION,
                            SleepTimerAction::class.java,
                        )
                    if (action != null) {
                        sleepTimer.handleAction(action, durationMillis)
                    }
                }
            }
        }

    private val prefsListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                PrefsRepo.KEY_SKIP_SILENCE, PrefsRepo.KEY_PLAYBACK_SPEED -> {
                    invalidatePlaybackParams()
                }
                PrefsRepo.KEY_PAUSE_ON_FOCUS_LOST -> {
                    updateAudioAttrs(exoPlayer)
                }
                PrefsRepo.KEY_JUMP_FORWARD_SECONDS, PrefsRepo.KEY_JUMP_BACKWARD_SECONDS -> {
                    updateCustomActions()
                    serviceScope.launch {
                        withContext(Dispatchers.IO) {
                            sessionToken?.let {
                                val notification = notificationBuilder.buildNotification(it)
                                startForeground(NOW_PLAYING_NOTIFICATION, notification)
                            }
                        }
                    }
                }
            }
        }

    private val serverChangedListener =
        Observer<PlexConfig.ConnectionState> {
            if (mediaController.playbackState.isPrepared) {
                // Only can change server when playback is prepared because otherwise we would be
                // attempting to load data on a null/empty tracklist
                onChangeConnection()
            }
        }

    private val loginStateObserver =
        Observer<Event<IPlexLoginRepo.LoginState>> { event ->
            event.peekContent().let { loginState ->
                Timber.d("[AndroidAuto] Login state changed: $loginState")

                // Clear Android Auto error messages when login completes successfully
                if (loginState == LOGGED_IN_FULLY && isErrorState) {
                    Timber.d("[AndroidAuto] Login successful - clearing error state")
                    // Set playback state to STOPPED to clear any displayed error messages
                    mediaSession.setPlaybackState(
                        PlaybackStateCompat.Builder()
                            .setState(
                                PlaybackStateCompat.STATE_STOPPED,
                                PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN,
                                0f,
                            )
                            .build(),
                    )
                    isErrorState = false
                    sessionErrorMessage = null
                }

                notifyChildrenChanged(CHRONICLE_MEDIA_ROOT_ID)
            }
        }

    private val librarySyncObserver =
        Observer<Boolean> { isRefreshing ->
            if (!isRefreshing) {
                Timber.d("[AndroidAuto] Library sync completed, refreshing browse tree")
                notifyChildrenChanged(CHRONICLE_MEDIA_ROOT_ID)
                notifyChildrenChanged(getString(R.string.auto_category_recently_added))
                notifyChildrenChanged(getString(R.string.auto_category_library))
                notifyChildrenChanged(getString(R.string.auto_category_recently_listened))
                notifyChildrenChanged(getString(R.string.auto_category_offline))
            }
        }

    /**
     * Change the tracks in the player to refer to the new server url. Because [PlexConfig] is a
     * Singleton we don't need to keep track of state here
     */
    private fun onChangeConnection() {
        val logicalState = playbackStateController.currentState
        val logicalBookId = logicalState.audiobook?.id
        val logicalTrackId = logicalState.currentTrack?.id
            ?: trackListManager.trackList.getOrNull(trackListManager.currentTrackIndex)?.id
        val currentTrackId = logicalTrackId ?: mediaController.metadata?.id
        if (currentTrackId != null && playbackSourceRegistry.sourceFor(currentTrackId) is PlaybackSource.LocalFile) {
            if (lastRetainedLocalTrackId != currentTrackId) {
                Timber.i("[PlaybackSource] LOCAL_SOURCE_RETAINED reason=network_change track=$currentTrackId")
                lastRetainedLocalTrackId = currentTrackId
            } else {
                Timber.v("[PlaybackSource] LOCAL_SOURCE_RETAINED_DUPLICATE_SUPPRESSED track=$currentTrackId")
            }
            return
        }
        if (logicalBookId.isNullOrBlank()) {
            Timber.w("[PlaybackSource] CONNECTION_REPLAY_SKIPPED reason=NO_LOGICAL_BOOK")
            return
        }
        lastRetainedLocalTrackId = null
        val extras = Bundle().apply {
            putString(KEY_SEEK_TO_TRACK_WITH_ID, logicalTrackId ?: ACTIVE_TRACK)
            putLong(
                KEY_START_TIME_TRACK_OFFSET,
                if (logicalTrackId != null) logicalState.currentTrackPositionMs else USE_SAVED_TRACK_PROGRESS,
            )
        }
        Timber.i(
            "[PlaybackSource] CONNECTION_REPLAY book=${logicalBookId.substringAfterLast(':')} " +
                "track=${logicalTrackId?.substringAfterLast(':') ?: "active"} state=${mediaController.playbackState.state}",
        )
        when (mediaController.playbackState.state) {
            PlaybackStateCompat.STATE_PLAYING -> {
                mediaSessionCallback.onPlayFromMediaId(
                    logicalBookId,
                    extras,
                )
            }
            PlaybackStateCompat.STATE_PAUSED, PlaybackStateCompat.STATE_BUFFERING -> {
                mediaSessionCallback.onPrepareFromMediaId(
                    logicalBookId,
                    extras,
                )
            }
            else -> {
                // if there isn't playback, there's nothing to change
            }
        }
    }

    private fun invalidatePlaybackParams() {
        Timber.i(
            "Playback params: speed = ${prefsRepo.playbackSpeed}, skip silence = ${prefsRepo.skipSilence}",
        )
        currentPlayer?.setPlaybackParameters(PlaybackParameters(prefsRepo.playbackSpeed, 1.0f))
        (currentPlayer as? ExoPlayer)?.skipSilenceEnabled = prefsRepo.skipSilence
    }

    private fun updateSessionPlaybackState() {
        val player = currentPlayer
        val playbackState =
            if (player != null) {
                buildPlaybackState(player)
            } else {
                buildEmptyPlaybackState()
            }
        mediaSession.setPlaybackState(playbackState)
    }

    private fun buildPlaybackState(player: Player): PlaybackStateCompat {
        // If in error state, return error PlaybackState
        if (isErrorState && sessionErrorMessage != null) {
            val builder =
                PlaybackStateCompat.Builder()
                    .setActions(basePlaybackActions())
                    .setState(PlaybackStateCompat.STATE_ERROR, 0L, 0f)
                    .setErrorMessage(PlaybackStateCompat.ERROR_CODE_APP_ERROR, sessionErrorMessage)

            sessionCustomActions.forEach(builder::addCustomAction)
            return builder.build()
        }

        val logicalState = playbackStateController.state.value
        val playbackState =
            if (player.playbackState == Player.STATE_IDLE && logicalState.hasMedia) {
                // The service can be recreated with a durable Now Playing record but no prepared
                // ExoPlayer. Publish it as paused so clients can render it without autoplay.
                PlaybackStateCompat.STATE_PAUSED
            } else {
                mapPlayerState(player)
            }
        val playbackSpeed = player.playbackParameters.speed

        // Calculate chapter-relative position for the progress bar
        val trackPosition =
            if (player.playbackState == Player.STATE_IDLE && logicalState.hasMedia) {
                logicalState.currentTrackPositionMs
            } else if (player.playbackState == Player.STATE_IDLE) {
                0L
            } else {
                player.currentPosition
            }
        // Read from synchronous state source to avoid race condition with async updates
        val chapter = playbackStateController.state.value.currentChapter ?: EMPTY_CHAPTER
        val position =
            if (chapter != EMPTY_CHAPTER) {
                // Chapter-scoped position: current position minus chapter start
                kotlin.math.max(0L, trackPosition - chapter.startTimeOffset)
            } else {
                // Fallback to track position when no chapter data
                trackPosition
            }

        // Calculate chapter-relative buffered position
        val trackBufferedPosition = player.bufferedPosition
        val bufferedPosition =
            if (chapter != EMPTY_CHAPTER) {
                kotlin.math.max(0L, trackBufferedPosition - chapter.startTimeOffset)
            } else {
                trackBufferedPosition
            }

        // Store absolute track position in extras to avoid confusion with chapter-relative position
        val extras =
            Bundle().apply {
                putLong(EXTRA_ABSOLUTE_TRACK_POSITION, trackPosition)
            }

        val builder =
            PlaybackStateCompat.Builder()
                .setActions(basePlaybackActions())
                .setBufferedPosition(bufferedPosition)
                .setState(playbackState, position, playbackSpeed)
                .setExtras(extras)

        sessionCustomActions.forEach(builder::addCustomAction)
        sessionErrorMessage?.let {
            builder.setErrorMessage(PlaybackStateCompat.ERROR_CODE_APP_ERROR, it)
        }

        return builder.build()
    }

    private fun basePlaybackActions(): Long =
        PlaybackStateCompat.ACTION_PLAY or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
            PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_STOP or
            PlaybackStateCompat.ACTION_SEEK_TO or
            PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
            PlaybackStateCompat.ACTION_PLAY_FROM_MEDIA_ID or
            PlaybackStateCompat.ACTION_PREPARE or
            PlaybackStateCompat.ACTION_PREPARE_FROM_MEDIA_ID or
            PlaybackStateCompat.ACTION_PLAY_FROM_SEARCH or
            PlaybackStateCompat.ACTION_PREPARE_FROM_SEARCH or
            PlaybackStateCompat.ACTION_SET_PLAYBACK_SPEED

    private fun buildEmptyPlaybackState(): PlaybackStateCompat {
        val builder =
            PlaybackStateCompat.Builder()
                .setActions(basePlaybackActions())
                .setState(PlaybackStateCompat.STATE_NONE, 0L, 0f)
        sessionCustomActions.forEach(builder::addCustomAction)
        sessionErrorMessage?.let {
            builder.setErrorMessage(PlaybackStateCompat.ERROR_CODE_APP_ERROR, it)
        }
        return builder.build()
    }

    private fun mapPlayerState(player: Player): Int =
        when (player.playbackState) {
            Player.STATE_IDLE -> PlaybackStateCompat.STATE_NONE
            Player.STATE_BUFFERING -> PlaybackStateCompat.STATE_BUFFERING
            Player.STATE_READY ->
                if (player.playWhenReady) {
                    PlaybackStateCompat.STATE_PLAYING
                } else {
                    PlaybackStateCompat.STATE_PAUSED
                }
            Player.STATE_ENDED -> PlaybackStateCompat.STATE_STOPPED
            else -> PlaybackStateCompat.STATE_NONE
        }

    private fun updateSessionMetadataFromPlayer(player: Player) {
        val description =
            player.currentMediaItem?.localConfiguration?.tag as? MediaDescriptionCompat
                ?: extractDescriptionFromTimeline(player)

        if (description != null) {
            // Read from synchronous state source to avoid race condition with async updates
            // This ensures metadata is always up-to-date, even during multi-library playback
            val state = playbackStateController.state.value
            val chapter = state.currentChapter ?: EMPTY_CHAPTER
            val book = state.audiobook ?: EMPTY_AUDIOBOOK
            val track = state.currentTrack ?: MediaItemTrack.EMPTY_TRACK

            // Build metadata with chapter-scoped information
            val metadata =
                if (chapter != EMPTY_CHAPTER) {
                    // Chapter exists: use chapter title and duration
                    val metadataBuilder =
                        MediaMetadataCompat.Builder()
                            .putString(MediaMetadataCompat.METADATA_KEY_MEDIA_ID, description.mediaId)
                            .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE, "${chapter.title} - ${book.title}")
                            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, chapter.title)
                            .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, book.title)
                            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, book.author)
                            .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, book.title)
                            .putLong(
                                MediaMetadataCompat.METADATA_KEY_DURATION,
                                chapter.endTimeOffset - chapter.startTimeOffset,
                            )

                    // Copy album art if available
                    description.iconUri?.toString()?.let {
                        metadataBuilder.putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON_URI, it)
                        metadataBuilder.putString(MediaMetadataCompat.METADATA_KEY_ALBUM_ART_URI, it)
                    }

                    metadataBuilder.build()
                } else {
                    // No chapter data: fallback to standard track-based metadata
                    description.toMediaMetadataCompat()
                }

            mediaSession.setMetadata(metadata)
        }
    }

    /** Publishes metadata from durable logical state before a player queue is reconstructed. */
    private fun updateSessionMetadataFromState(state: PlaybackState) {
        val book = state.audiobook ?: return
        val track = state.currentTrack ?: return
        val chapter = state.currentChapter
        val artUri = plexConfig.makeThumbUri(book.thumb).toString()
        val builder =
            MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_MEDIA_ID, track.id)
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, chapter?.title ?: track.title)
                .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE, "${chapter?.title ?: track.title} - ${book.title}")
                .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, book.title)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, book.author)
                .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, book.title)
                .putString(MediaMetadataCompat.METADATA_KEY_ALBUM_ART_URI, artUri)
                .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON_URI, artUri)
                .putLong(
                    MediaMetadataCompat.METADATA_KEY_DURATION,
                    chapter?.let { it.endTimeOffset - it.startTimeOffset } ?: track.duration,
                )
        mediaSession.setMetadata(builder.build())
    }

    private fun extractDescriptionFromTimeline(player: Player): MediaDescriptionCompat? {
        val timeline = player.currentTimeline
        if (timeline.isEmpty) {
            return null
        }
        timeline.getWindow(player.currentMediaItemIndex, timelineWindow)
        return timelineWindow.mediaItem?.localConfiguration?.tag as? MediaDescriptionCompat
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)

        // Ensures that players will not block being removed as a foreground service
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
    }

    override fun onDestroy() {
        Timber.i("Service destroyed")
        Timber.i("[PlaybackLifecycle] SERVICE_DESTROYED")

        // Release TTS resources
        voiceCommandBridgeAudio.release()

        plexLoginRepo.loginEvent.removeObserver(loginStateObserver)
        librarySyncRepository.isRefreshing.removeObserver(librarySyncObserver)

        // Capture the final local position before teardown. The controller persists this snapshot
        // on its longer-lived scope and clears logical state only after the write completes.
        val metadata = mediaController.metadata
        val trackId = metadata?.id
        Timber.d("onDestroy: metadata=${if (metadata != null) "present" else "null"}, trackId=$trackId")
        if (trackId != null && trackId != TRACK_NOT_FOUND) {
            val finalPosition =
                currentPlayer?.currentPosition
                    ?: playbackStateController.state.value
                        .takeIf { it.hasMedia && it.currentTrack?.id == trackId }
                        ?.currentTrackPositionMs
            if (finalPosition == null) {
                ProgressDiagnostics.record(
                    event = "POSITION_UNAVAILABLE",
                    trackId = trackId,
                    reason = "service_destroyed_player_state_missing",
                )
            } else {
                Timber.d(
                    "onDestroy: Capturing final local progress for trackId=$trackId, " +
                        "position=$finalPosition",
                )
                playbackStateController.persistFinalPositionAndClear(
                    trackId = trackId,
                    trackPositionMs = finalPosition,
                    source = PlaybackStateController.FINAL_SNAPSHOT_SOURCE_ON_DESTROY,
                )
            }
        } else {
            Timber.d("onDestroy: Skipping final progress - no valid track metadata available")
            // Use the same non-cancellable controller-owned cleanup path even when the player
            // has no valid media metadata to contribute a fresher position.
            playbackStateController.persistFinalPositionAndClear(
                trackId = TRACK_NOT_FOUND,
                trackPositionMs = 0L,
                source = PlaybackStateController.FINAL_SNAPSHOT_SOURCE_ON_DESTROY,
            )
        }

        progressUpdater.cancel()
        mainThreadStallDetector?.stop()
        mainThreadStallDetector = null
        audioStutterDiagnostics?.let {
            AudioStutterDiagnosticsRegistry.detach(it)
            it.close()
        }
        audioStutterDiagnostics = null
        serviceJob.cancel()

        plexConfig.connectionState.removeObserver(serverChangedListener)
        prefsRepo.unregisterPrefsListener(prefsListener)
        localBroadcastManager.unregisterReceiver(sleepTimerBroadcastReceiver)
        sleepTimer.cancel()

        mediaSession.run {
            isActive = false
            release()
            val intent = Intent(Intent.ACTION_MEDIA_BUTTON)
            intent.setPackage(packageName)
            intent.component =
                ComponentName(
                    packageName,
                    MediaPlayerService::class.qualifiedName
                        ?: "local.oss.chronicle.features.player.MediaPlayerService",
                )
            intent.putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, 312202))
            // Allow the system to restart app past death on media button click. See onStartCommand
            setMediaButtonReceiver(
                PendingIntent.getService(
                    this@MediaPlayerService,
                    KeyEvent.KEYCODE_MEDIA_PLAY,
                    intent,
                    PendingIntent.FLAG_IMMUTABLE,
                ),
            )
        }
        mediaSession.setCallback(null)
        mediaController.unregisterCallback(onMediaChangedCallback)
        playbackSourceRegistry.clear()
        becomingNoisyReceiver.unregister()
        serviceJob.cancel()

        exoPlayer.removeListener(playerEventListener)
        exoPlayer.removeAnalyticsListener(playerAnalyticsListener)

        ServiceUtils.notifyServiceStopped(this)
        super.onDestroy()
    }

    /** Handle hardware commands from notifications and custom actions from UI as intents */
    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        // No need to parse actions if none were provided
        Timber.i("Start command!")

        // Handle intents sent from notification clicks as media button events
        val ke: KeyEvent? =
            intent?.let { IntentCompat.getParcelableExtra(it, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java) }
        Timber.i("Key event: $ke")
        if (ke != null) {
            mediaSessionCallback.onMediaButtonEvent(intent)
        }

        // startForeground has to be called within 5 seconds of starting the service or the app
        // will ANR (on Android 9.0+). Even if we don't have full metadata here for unknown reasons,
        // we should launch with whatever it is we have, assuming the event isn't the notification
        // itself being removed (KEYCODE_MEDIA_STOP)
        if (ke?.keyCode != KEYCODE_MEDIA_STOP) {
            // Promote to foreground SYNCHRONOUSLY with an art-free notification to guarantee we
            // meet the OS deadline, then refresh with artwork asynchronously.
            startForegroundSafely()
            serviceScope.launch(Injector.get().unhandledExceptionHandler()) {
                val notification = notificationBuilder.buildNotification(mediaSession.sessionToken)
                if (notification != null) {
                    // Update the existing foreground notification with artwork.
                    startForeground(NOW_PLAYING_NOTIFICATION, notification)
                }
            }
        }

        /**
         * Return [START_NOT_STICKY] to instruct the system not to restart the
         * service upon death by the OS. This will prevent an empty notification
         * from appearing on service restart
         */
        return START_NOT_STICKY
    }

    /**
     * Promote the service to the foreground immediately using a notification that requires no
     * network I/O. This must complete quickly to satisfy the OS foreground-service start deadline
     * (otherwise [android.app.RemoteServiceException.ForegroundServiceDidNotStartInTimeException]
     * is thrown). Any failure to start (e.g. background-start restrictions on API 31+) is caught
     * and logged rather than crashing the process.
     */
    private fun startForegroundSafely() {
        try {
            val notification = notificationBuilder.buildNotificationWithoutArt(mediaSession.sessionToken)
            startForeground(NOW_PLAYING_NOTIFICATION, notification)
        } catch (e: Exception) {
            // Includes ForegroundServiceStartNotAllowedException (API 31+) and any other
            // start-time failures. Nothing actionable for the user; avoid crashing.
            Timber.e(e, "Failed to start foreground service")
        }
    }

    override fun onLoadChildren(
        parentId: String,
        result: Result<MutableList<MediaBrowserCompat.MediaItem>>,
    ) {
        Timber.d("[AndroidAuto] onLoadChildren: parentId=$parentId")

        // Handle error/message items - these are not browsable, return empty
        if (parentId.startsWith("__error_") || parentId.startsWith("__message_")) {
            Timber.d("[AndroidAuto] Message item requested, returning empty (not browsable)")
            result.sendResult(mutableListOf())
            return
        }

        if (parentId == CHRONICLE_MEDIA_EMPTY_ROOT || !prefsRepo.allowAuto) {
            Timber.d("[AndroidAuto] Returning empty result (empty root or auto disabled)")
            result.sendResult(mutableListOf())
            return
        }

        result.detach()
        serviceScope.launch(Injector.get().unhandledExceptionHandler()) {
            try {
                withContext(Dispatchers.IO) {
                    when (parentId) {
                        CHRONICLE_MEDIA_ROOT_ID -> {
                            // Check login state and display appropriate message if not fully logged in
                            val loginState = plexLoginRepo.loginEvent.value?.peekContent()
                            if (loginState != LOGGED_IN_FULLY) {
                                Timber.w("[AndroidAuto] Not logged in fully, showing message. State: $loginState")
                                val errorMessage =
                                    when (loginState) {
                                        NOT_LOGGED_IN -> {
                                            makeMessageItem(
                                                title = getString(R.string.auto_access_error_not_logged_in),
                                                subtitle = "Open Lorekeeper on your phone to log in",
                                                iconRes = R.drawable.ic_lock_white_24dp,
                                                mediaId = "__error_not_logged_in__",
                                            )
                                        }
                                        LOGGED_IN_NO_USER_CHOSEN -> {
                                            makeMessageItem(
                                                title = getString(R.string.auto_access_error_no_user_chosen),
                                                iconRes = R.drawable.ic_error_outline_white,
                                                mediaId = "__error_no_user__",
                                            )
                                        }
                                        LOGGED_IN_NO_SERVER_CHOSEN -> {
                                            makeMessageItem(
                                                title = getString(R.string.auto_access_error_no_server_chosen),
                                                iconRes = R.drawable.ic_error_outline_white,
                                                mediaId = "__error_no_server__",
                                            )
                                        }
                                        LOGGED_IN_NO_LIBRARY_CHOSEN -> {
                                            makeMessageItem(
                                                title = getString(R.string.auto_access_error_no_library_chosen),
                                                iconRes = R.drawable.ic_error_outline_white,
                                                mediaId = "__error_no_library__",
                                            )
                                        }
                                        else -> {
                                            makeMessageItem(
                                                title = "Please open Lorekeeper on the phone to complete setup",
                                                iconRes = R.drawable.ic_error_outline_white,
                                                mediaId = "__error_unknown__",
                                            )
                                        }
                                    }
                                result.sendResult(mutableListOf(errorMessage))
                                return@withContext
                            }

                            // Query content to determine tab visibility
                            val recentlyListened = bookRepository.getRecentlyListenedAsync()
                            val cachedBooks = bookRepository.getCachedAudiobooksAsync()

                            // Build tab list conditionally based on content
                            val tabs = mutableListOf<MediaBrowserCompat.MediaItem>()

                            if (recentlyListened.isNotEmpty()) {
                                tabs.add(
                                    makeBrowsable(
                                        getString(R.string.auto_category_recently_listened),
                                        R.drawable.ic_recent,
                                    ),
                                )
                            }

                            if (cachedBooks.isNotEmpty()) {
                                tabs.add(
                                    makeBrowsable(
                                        getString(R.string.auto_category_offline),
                                        R.drawable.ic_cloud_download_white,
                                    ),
                                )
                            }

                            tabs.add(
                                makeBrowsable(
                                    getString(R.string.auto_category_recently_added),
                                    R.drawable.ic_add,
                                ),
                            )

                            tabs.add(
                                makeBrowsable(
                                    getString(R.string.auto_category_library),
                                    R.drawable.nav_library,
                                ),
                            )

                            Timber.d(
                                "[AndroidAuto] Loading root categories: " +
                                    "recentlyListened=${recentlyListened.size}, " +
                                    "cachedBooks=${cachedBooks.size}, " +
                                    "tabs=${tabs.size}",
                            )
                            result.sendResult(tabs)
                        }
                        getString(R.string.auto_category_recently_listened) -> {
                            Timber.d("[AndroidAuto] Loading recently listened")
                            val recentlyListened = bookRepository.getRecentlyListenedAsync()
                            val items =
                                recentlyListened
                                    .filterNotNull()
                                    .map { it.toMediaItem(plexConfig) }
                                    .toMutableList()
                            Timber.d("[AndroidAuto] Loaded ${items.size} recently listened items")
                            result.sendResult(items)
                        }
                        getString(R.string.auto_category_recently_added) -> {
                            Timber.d("[AndroidAuto] Loading recently added")
                            val recentlyAdded = bookRepository.getRecentlyAddedAsync()
                            val items =
                                recentlyAdded
                                    .filterNotNull()
                                    .map { it.toMediaItem(plexConfig) }
                                    .toMutableList()
                            Timber.d("[AndroidAuto] Loaded ${items.size} recently added items")
                            result.sendResult(items)
                        }
                        getString(R.string.auto_category_library) -> {
                            Timber.d("[AndroidAuto] Loading full library")
                            val books = bookRepository.getAllBooksAsync()
                            val items =
                                books
                                    .filterNotNull()
                                    .map { it.toMediaItem(plexConfig) }
                                    .toMutableList()
                            Timber.d("[AndroidAuto] Loaded ${items.size} library items")
                            result.sendResult(items)
                        }
                        getString(R.string.auto_category_offline) -> {
                            Timber.d("[AndroidAuto] Loading offline content")
                            val offline = bookRepository.getCachedAudiobooksAsync()
                            val items =
                                offline
                                    .filterNotNull()
                                    .map { it.toMediaItem(plexConfig) }
                                    .toMutableList()
                            Timber.d("[AndroidAuto] Loaded ${items.size} offline items")
                            result.sendResult(items)
                        }
                        else -> {
                            Timber.w("[AndroidAuto] Unknown parentId in onLoadChildren: $parentId")
                            result.sendResult(mutableListOf())
                        }
                    }
                }
            } catch (e: Exception) {
                Timber.e(e, "[AndroidAuto] Error loading children for parentId: $parentId")
                result.sendResult(mutableListOf())
            }
        }
    }

    override fun onSearch(
        query: String,
        extras: Bundle?,
        result: Result<MutableList<MediaBrowserCompat.MediaItem>>,
    ) {
        Timber.i("[AndroidAuto] onSearch: query='$query'")

        if (!prefsRepo.allowAuto) {
            Timber.w("[AndroidAuto] Search rejected - Android Auto is disabled")
            result.sendResult(mutableListOf())
            return
        }

        if (query.isBlank()) {
            Timber.w("[AndroidAuto] Empty search query")
            result.sendResult(mutableListOf())
            return
        }

        result.detach()
        serviceScope.launch(Injector.get().unhandledExceptionHandler()) {
            try {
                withContext(Dispatchers.IO) {
                    val books = bookRepository.searchAsync(query)
                    val items =
                        books
                            .filterNotNull()
                            .map { it.toMediaItem(plexConfig) }
                            .toMutableList()
                    Timber.d("[AndroidAuto] Search found ${items.size} results for: $query")
                    result.sendResult(items)
                }
            } catch (e: Exception) {
                Timber.e(e, "[AndroidAuto] Error searching for: $query")
                result.sendResult(mutableListOf())
            }
        }
    }

    override fun onGetRoot(
        clientPackageName: String,
        clientUid: Int,
        rootHints: Bundle?,
    ): BrowserRoot? {
        Timber.i("[AndroidAuto] onGetRoot: package=$clientPackageName, uid=$clientUid")

        // The phone UI uses the same MediaBrowserService as Android Auto. Keep the app's own
        // browser connection independent from the Android Auto opt-in, while still requiring the
        // package/UID pair to identify this process before bypassing the external-client gate.
        val isOwnPhoneClient =
            MediaBrowserAccessPolicy.isOwnPhoneClient(
                clientPackageName = clientPackageName,
                clientUid = clientUid,
                ownPackageName = packageName,
                ownUid = applicationInfo.uid,
            )
        val isClientLegal =
            isOwnPhoneClient ||
                packageValidator.isKnownCaller(clientPackageName, clientUid) ||
                BuildConfig.DEBUG ||
                !prefsRepo.strictAutoValidation
        val allowBrowserAccess =
            MediaBrowserAccessPolicy.allowsBrowserAccess(
                isOwnPhoneClient = isOwnPhoneClient,
                isClientLegal = isClientLegal,
                allowAuto = prefsRepo.allowAuto,
            )

        val extras =
            Bundle().apply {
                putBoolean(
                    CHRONICLE_MEDIA_SEARCH_SUPPORTED,
                    isClientLegal && allowBrowserAccess && plexLoginRepo.loginEvent.value?.peekContent() == LOGGED_IN_FULLY,
                )
                mediaBrowserCompatStringField("EXTRA_MEDIA_SEARCH_SUPPORTED")?.let { putBoolean(it, true) }
                mediaBrowserCompatStringField("EXTRA_SUGGESTED_PRESENTATION_DISPLAY_HINT")?.let { putBoolean(it, true) }
                val focusKey = mediaBrowserCompatStringField("EXTRA_MEDIA_FOCUS")
                val focusValue = mediaBrowserCompatIntField("FOCUS_FULL")
                if (focusKey != null && focusValue != null) {
                    putInt(focusKey, focusValue)
                }
            }

        return when {
            !isClientLegal -> {
                Timber.w("[AndroidAuto] Access denied - invalid client: $clientPackageName")
                // As above, an external browser denial must not affect the active phone session.
                BrowserRoot(CHRONICLE_MEDIA_EMPTY_ROOT, extras)
            }
            !allowBrowserAccess -> {
                Timber.w("[AndroidAuto] Access denied - Android Auto is disabled")
                // Browser access policy is per-client. Do not put the shared MediaSession into an
                // error state or stop phone playback when an external client is denied.
                BrowserRoot(CHRONICLE_MEDIA_EMPTY_ROOT, extras)
            }
            else -> {
                // Return normal root even if not logged in - onLoadChildren() will display appropriate message
                if (plexLoginRepo.loginEvent.value?.peekContent() != LOGGED_IN_FULLY) {
                    Timber.w("[AndroidAuto] Not fully logged in - will show message in browse tree")
                } else {
                    Timber.d("[AndroidAuto] Access granted")
                    setSessionCustomErrorMessage(null)
                }
                BrowserRoot(CHRONICLE_MEDIA_ROOT_ID, extras)
            }
        }
    }

    private val playerEventListener =
        object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                val trackId = currentPlayer?.currentMediaItem?.mediaId
                val source = trackId?.let(playbackSourceRegistry::sourceFor)
                recordAudioDiagnostic(
                    type = "PLAYBACK_ERROR",
                    detail = "errorCode=${error.errorCodeName} source=${source?.javaClass?.simpleName ?: "UNKNOWN"}",
                    automaticReason = "PLAYBACK_ERROR",
                )
                Timber.e(PlaybackDiagnostics.format(error, trackId, source))
                Timber.e("[PLAYBACK_FAILED] track=${trackId?.substringAfterLast(':') ?: "unknown"} source=${source?.javaClass?.simpleName ?: "unknown"}")
                if (source is PlaybackSource.LocalFile) {
                    serviceScope.launch(Dispatchers.IO) {
                        val track = trackId?.let { trackRepository.getTrackAsync(it) }
                        val integrity = track?.let { downloadedMediaLocator.locate(it).integrity }
                        Timber.e(
                            PlaybackDiagnostics.format(
                                error = error,
                                trackId = trackId,
                                source = source,
                                integrity = integrity,
                            ),
                        )
                    }
                }
                // Fix #3: delegate to the recovery handler. It broadcasts ACTION_PLAYBACK_ERROR
                // itself (with EXTRA_IS_RECOVERING reflecting whether it intends to attempt
                // recovery), so we no longer broadcast here. The handler will also send
                // ACTION_PLAYBACK_RECOVERED on success or a follow-up ACTION_PLAYBACK_ERROR with
                // EXTRA_IS_RECOVERING=false if recovery fails.
                recoveryHandler.handleError(error)
                setSessionCustomErrorMessage(error.message, notifyUi = false)
                updateSessionPlaybackState()
            }

            override fun onPlayWhenReadyChanged(
                playWhenReady: Boolean,
                reason: Int,
            ) {
                recordAudioDiagnostic(
                    "PLAY_WHEN_READY_CHANGED",
                    "playWhenReady=$playWhenReady reason=${playWhenReadyReasonName(reason)}",
                )
                mediaSessionCallback.markPlaybackPlayWhenReady(playWhenReady, reason)
                // Update playing state in controller
                serviceScope.launch {
                    playbackStateController.updatePlayingState(playWhenReady)
                }
                updateSessionPlaybackState()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                recordAudioDiagnostic("IS_PLAYING_CHANGED", "isPlaying=$isPlaying")
                // Update playing state in controller
                serviceScope.launch {
                    playbackStateController.updatePlayingState(isPlaying)
                }
                updateSessionPlaybackState()

                if (isPlaying) {
                    plexDataSourceFactory.remotePlaybackTiming?.markPlaybackStarted()
                    mediaSessionCallback.markPlaybackPlaying()
                    if (playbackSourceRegistry.markRestoredStartedLogged()) {
                        Timber.i(
                            "[PlaybackLifecycle] RESTORED_PLAYBACK_STARTED " +
                                "id=${playbackSourceRegistry.currentRequestId}",
                        )
                    }
                }

                // When playback actually starts, stop TTS bridge audio and log latency
                if (isPlaying) {
                    voiceCommandBridgeAudio.stop()
                    mediaSessionCallback.logVoiceCommandLatencyIfPending()
                } else {
                    // Playback paused - send immediate update to Plex
                    // Only send if user explicitly paused (playWhenReady = false), not during buffering
                    if (!exoPlayer.playWhenReady) {
                        sendImmediatePauseUpdate()
                    }
                }
            }

            override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
                recordAudioDiagnostic(
                    "PLAYBACK_SUPPRESSION_CHANGED",
                    "reason=${suppressionReasonName(playbackSuppressionReason)}",
                    automaticReason =
                        playbackSuppressionReason.takeIf { it != Player.PLAYBACK_SUPPRESSION_REASON_NONE }
                            ?.let { "PLAYBACK_SUPPRESSION" },
                )
            }

            override fun onMediaItemTransition(
                mediaItem: MediaItem?,
                reason: Int,
            ) {
                recordAudioDiagnostic(
                    "MEDIA_ITEM_TRANSITION",
                    "reason=$reason mediaItemPresent=${mediaItem != null}",
                )
                currentPlayer?.let {
                    updateSessionMetadataFromPlayer(it)
                    updateSessionPlaybackState()
                }
            }

            @SuppressLint("UnsafeOptInUsageError")
            override fun onTracksChanged(tracks: Tracks) {
                val format =
                    tracks.groups
                        .asSequence()
                        .filter { it.isSelected }
                        .mapNotNull { group ->
                            (0 until group.length)
                                .firstOrNull(group::isTrackSelected)
                                ?.let(group::getTrackFormat)
                        }
                        .firstOrNull()
                if (format != null) {
                    plexDataSourceFactory.remotePlaybackTiming?.mark(
                        "MEDIA3_TRACK_FORMAT",
                        "containerMimeType=${format.containerMimeType ?: "unknown"} " +
                            "sampleMimeType=${format.sampleMimeType ?: "unknown"} " +
                            "codecs=${format.codecs ?: "unknown"} " +
                        "bitrate=${format.bitrate} averageBitrate=${format.averageBitrate} " +
                            "channelCount=${format.channelCount} sampleRate=${format.sampleRate}",
                    )
                    mediaSessionCallback.markPlaybackTrackFormat(
                        "containerMimeType=${format.containerMimeType ?: "unknown"} " +
                            "sampleMimeType=${format.sampleMimeType ?: "unknown"} " +
                            "codecs=${format.codecs ?: "unknown"} bitrate=${format.bitrate} " +
                            "averageBitrate=${format.averageBitrate} channelCount=${format.channelCount} " +
                            "sampleRate=${format.sampleRate}",
                    )
                }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                recordAudioDiagnostic(
                    "POSITION_DISCONTINUITY",
                    "reason=${discontinuityReasonName(reason)} oldPosition=${oldPosition.positionMs} " +
                        "newPosition=${newPosition.positionMs} oldIndex=${oldPosition.mediaItemIndex} " +
                        "newIndex=${newPosition.mediaItemIndex}",
                )
                serviceScope.launch(Injector.get().unhandledExceptionHandler()) {
                    if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) {
                        Timber.i("Playing next track")
                        // Persist the track that just ended. MediaSession metadata may already
                        // describe the new item by the time this callback runs; using it here
                        // incorrectly writes the new physical track as fully complete.
                        val trackId =
                            oldPosition.mediaItem?.mediaId
                                ?: trackListManager.trackList.getOrNull(oldPosition.mediaItemIndex)?.id
                        if (trackId != null && trackId != TRACK_NOT_FOUND) {
                            val plexState = PLEX_STATE_PLAYING
                            withContext(Dispatchers.IO) {
                                val bookId = trackRepository.getBookIdForTrack(trackId)
                                val track = trackRepository.getTrackAsync(trackId)
                                val tracks = trackRepository.getTracksForAudiobookAsync(bookId)

                                if (tracks.getDuration() == tracks.getProgress()) {
                                    mediaController.transportControls.stop()
                                }
                                if (track == null) {
                                    ProgressDiagnostics.record(
                                        event = "POSITION_UNAVAILABLE",
                                        trackId = trackId,
                                        reason = "track_transition_track_metadata_missing",
                                    )
                                } else {
                                    progressUpdater.updateProgress(
                                        trackId,
                                        plexState,
                                        track.duration,
                                        true,
                                        ProgressPositionProvenance.TRACK_END,
                                        ProgressWriteReason.TRACK_TRANSITION,
                                    )
                                }
                            }
                        }
                    }
                }
                currentPlayer?.let { updateSessionMetadataFromPlayer(it) }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                recordAudioDiagnostic(
                    "PLAYBACK_STATE",
                    "state=${playbackStateName(playbackState)}",
                )
                val nowElapsed = android.os.SystemClock.elapsedRealtime()
                if (playbackState == Player.STATE_BUFFERING) {
                    if (bufferingStartedElapsedMs == null) bufferingStartedElapsedMs = nowElapsed
                } else {
                    bufferingStartedElapsedMs?.let { started ->
                        val durationMs = (nowElapsed - started).coerceAtLeast(0L)
                        bufferingStartedElapsedMs = null
                        recordAudioDiagnostic(
                            "BUFFERING_END",
                            "durationMs=$durationMs state=${playbackStateName(playbackState)}",
                            automaticReason =
                                durationMs.takeIf { it >= MIN_BUFFERING_INCIDENT_DURATION_MS }
                                    ?.let { "BUFFERING" },
                        )
                    }
                }
                if (playbackState != Player.STATE_IDLE) {
                    setSessionCustomErrorMessage(null)
                }
                if (playbackState == Player.STATE_READY) {
                    plexDataSourceFactory.remotePlaybackTiming?.mark("PLAYER_READY")
                    mediaSessionCallback.markPlaybackPlayerReady()
                    mediaSessionCallback.markPlaybackFirstReady()
                    if (playbackSourceRegistry.markRestoredReadyLogged()) {
                        Timber.i(
                            "[PlaybackLifecycle] RESTORED_PLAYER_READY " +
                                "id=${playbackSourceRegistry.currentRequestId}",
                        )
                    }
                    Timber.d("[PlaybackSource] PLAYER_READY id=${playbackSourceRegistry.currentRequestId ?: "unknown"}")
                    // Fix #3: a successful track start clears the retry budget so the next
                    // off-network handover can attempt recovery again from scratch.
                    recoveryHandler.onPlayerReady()
                }
                if (playbackState == Player.STATE_BUFFERING) {
                    plexDataSourceFactory.remotePlaybackTiming?.mark("PLAYER_BUFFERING")
                }
                updateSessionPlaybackState()
                if (playbackState != Player.STATE_ENDED) {
                    return
                }
                Timber.i("Player STATE ENDED")
                serviceScope.launch(Injector.get().unhandledExceptionHandler()) {
                    withContext(Dispatchers.IO) {
                        // get track through tracklistmanager b/c metadata will be empty
                        val activeTrack = trackListManager.trackList.getActiveTrack()
                        if (activeTrack.id != MediaItemTrack.EMPTY_TRACK.id) {
                            progressUpdater.updateProgress(
                                activeTrack.id,
                                PLEX_STATE_STOPPED,
                                activeTrack.duration,
                                true,
                                ProgressPositionProvenance.TRACK_END,
                                ProgressWriteReason.COMPLETION,
                            )
                        }
                    }
                }
            }
        }

    private val playerAnalyticsListener =
        object : AnalyticsListener {
            override fun onAudioDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                recordAudioDiagnostic(
                    "AUDIO_DECODER_INITIALIZED",
                    "decoder=${decoderName.take(80)} initializationDurationMs=$initializationDurationMs",
                )
                mediaSessionCallback.markPlaybackAnalytics(
                    "MEDIA3_DECODER_INITIALIZED",
                    "trackType=AUDIO decoder=${decoderName.take(80)} initializationDurationMs=$initializationDurationMs",
                )
            }

            override fun onAudioEnabled(
                eventTime: AnalyticsListener.EventTime,
                decoderCounters: DecoderCounters,
            ) {
                recordAudioDiagnostic("AUDIO_RENDERER_ENABLED")
                mediaSessionCallback.markPlaybackAnalytics("MEDIA3_AUDIO_RENDERER_ENABLED")
            }

            override fun onAudioDisabled(
                eventTime: AnalyticsListener.EventTime,
                decoderCounters: DecoderCounters,
            ) {
                recordAudioDiagnostic("AUDIO_RENDERER_DISABLED")
            }

            override fun onAudioDecoderReleased(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
            ) {
                recordAudioDiagnostic("AUDIO_DECODER_RELEASED", "decoder=${decoderName.take(80)}")
            }

            override fun onAudioInputFormatChanged(
                eventTime: AnalyticsListener.EventTime,
                format: Format,
                decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?,
            ) {
                recordAudioDiagnostic(
                    "AUDIO_INPUT_FORMAT",
                    "sampleMimeType=${format.sampleMimeType ?: "unknown"} " +
                        "codecs=${format.codecs ?: "unknown"} bitrate=${format.bitrate} " +
                        "channels=${format.channelCount} sampleRate=${format.sampleRate}",
                )
                mediaSessionCallback.markPlaybackAnalytics(
                    "MEDIA3_AUDIO_INPUT_FORMAT",
                    "sampleMimeType=${format.sampleMimeType ?: "unknown"} codecs=${format.codecs ?: "unknown"} " +
                        "bitrate=${format.bitrate} channelCount=${format.channelCount} sampleRate=${format.sampleRate}",
                )
            }

            override fun onAudioPositionAdvancing(
                eventTime: AnalyticsListener.EventTime,
                playoutStartSystemTimeMs: Long,
            ) {
                recordAudioDiagnostic(
                    "AUDIO_OUTPUT_POSITION_ADVANCING",
                    "playoutStartSystemTimeMs=$playoutStartSystemTimeMs",
                )
                mediaSessionCallback.markPlaybackAnalytics(
                    "AUDIO_OUTPUT_POSITION_ADVANCING_PROXY",
                    "proxy=Media3AudioPositionAdvancing",
                )
            }

            override fun onAudioUnderrun(
                eventTime: AnalyticsListener.EventTime,
                bufferSize: Int,
                bufferSizeMs: Long,
                elapsedSinceLastFeedMs: Long,
            ) {
                recordAudioDiagnostic(
                    "AUDIO_TRACK_UNDERRUN",
                    "bufferSize=$bufferSize bufferSizeMs=$bufferSizeMs " +
                        "elapsedSinceLastFeedMs=$elapsedSinceLastFeedMs",
                    automaticReason = "AUDIO_TRACK_UNDERRUN",
                )
            }

            override fun onAudioSinkError(
                eventTime: AnalyticsListener.EventTime,
                audioSinkError: Exception,
            ) {
                recordAudioDiagnostic(
                    "AUDIO_SINK_ERROR",
                    "error=${audioSinkError.javaClass.simpleName}",
                    automaticReason = "AUDIO_SINK_ERROR",
                )
            }

            override fun onAudioCodecError(
                eventTime: AnalyticsListener.EventTime,
                audioCodecError: Exception,
            ) {
                recordAudioDiagnostic(
                    "AUDIO_CODEC_ERROR",
                    "error=${audioCodecError.javaClass.simpleName}",
                    automaticReason = "AUDIO_CODEC_ERROR",
                )
            }

            override fun onPlaybackParametersChanged(
                eventTime: AnalyticsListener.EventTime,
                playbackParameters: PlaybackParameters,
            ) {
                recordAudioDiagnostic("PLAYBACK_PARAMETERS_CHANGED", "speed=${playbackParameters.speed}")
            }

            override fun onDeviceInfoChanged(
                eventTime: AnalyticsListener.EventTime,
                deviceInfo: androidx.media3.common.DeviceInfo,
            ) {
                recordAudioDiagnostic(
                    "PLAYER_AUDIO_DEVICE_CHANGED",
                    "playbackType=${deviceInfo.playbackType} minVolume=${deviceInfo.minVolume} maxVolume=${deviceInfo.maxVolume}",
                )
            }

            override fun onLoadError(
                eventTime: AnalyticsListener.EventTime,
                loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo,
                mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData,
                error: java.io.IOException,
                wasCanceled: Boolean,
            ) {
                val isRemoteSource = playbackDiagnosticSnapshot().source == "REMOTE"
                val eventType = if (isRemoteSource) "REMOTE_LOAD_ERROR" else "MEDIA_LOAD_ERROR"
                recordAudioDiagnostic(
                    eventType,
                    "dataType=${mediaLoadData.dataType} error=${error.javaClass.simpleName} wasCanceled=$wasCanceled",
                    automaticReason = eventType.takeIf { isRemoteSource },
                )
            }
        }

    private fun switchToPlayer(player: Player) {
        if (player == currentPlayer) {
            Timber.i("NOT SWITCHING PLAYER")
            return
        }
        Timber.i("SWITCHING PLAYER to $player")

        val prevPlayer: Player? = currentPlayer

        prevPlayer?.removeListener(playerEventListener)
        (prevPlayer as? ExoPlayer)?.removeAnalyticsListener(playerAnalyticsListener)
        if (prevPlayer?.playbackState == Player.STATE_ENDED) {
            prevPlayer.stop()
        }

        currentPlayer = player
        mediaSessionCallback.currentPlayer = player

        prevPlayer?.let {
            val previousIndex = it.currentMediaItemIndex
            if (previousIndex != C.INDEX_UNSET) {
                player.seekTo(previousIndex, it.currentPosition)
            } else {
                player.seekTo(it.currentPosition)
            }
            player.playWhenReady = it.playWhenReady
        }

        player.addListener(playerEventListener)
        (player as? ExoPlayer)?.addAnalyticsListener(playerAnalyticsListener)

        prevPlayer?.takeIf { it != player }?.let {
            if (it.playbackState != Player.STATE_ENDED) {
                it.stop()
            }
            it.clearMediaItems()
        }

        updateSessionMetadataFromPlayer(player)
        updateSessionPlaybackState()
        invalidatePlaybackParams()
    }

    override fun stopService() {
        stopForegroundCompat(removeNotification = true)
        stopSelf()
    }

    override fun stopForegroundService(removeNotification: Boolean) {
        stopForegroundCompat(removeNotification)
    }

    private fun stopForegroundCompat(removeNotification: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val stopMode =
                if (removeNotification) {
                    Service.STOP_FOREGROUND_REMOVE
                } else {
                    Service.STOP_FOREGROUND_DETACH
                }
            stopForeground(stopMode)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(removeNotification)
        }
    }

    /**
     * Constructs the [PlaybackErrorRecoveryHandler] used by `onPlayerError`. Built lazily so that
     * Dagger injection has run and [currentPlayer] is wired before any field is dereferenced.
     *
     * The [PlaybackErrorRecoveryHandler.PlayerHandle] adapts the parts of the current ExoPlayer
     * the handler needs; the [PlaybackErrorRecoveryHandler.MediaSourceRebuilder] reads the active
     * track from [trackRepository], regenerates its streaming URL through the now-refreshed
     * [PlaybackUrlResolver] / [ServerConnectionResolver] chain, and wraps it in a
     * [androidx.media3.exoplayer.source.ProgressiveMediaSource] built with the same
     * [PlexHttpDataSourceFactory] the original playback used.
     */
    private fun buildRecoveryHandler(): PlaybackErrorRecoveryHandler {
        val playerHandle =
            object : PlaybackErrorRecoveryHandler.PlayerHandle {
                override fun getCurrentMediaItem(): MediaItem? = currentPlayer?.currentMediaItem

                override fun getCurrentPosition(): Long = currentPlayer?.currentPosition ?: 0L

                override fun getPlayWhenReady(): Boolean = currentPlayer?.playWhenReady ?: false

                override fun setMediaSource(
                    mediaSource: androidx.media3.exoplayer.source.MediaSource,
                    resetPosition: Boolean,
                ) {
                    (currentPlayer as? ExoPlayer)?.setMediaSource(mediaSource, resetPosition)
                }

                override fun seekTo(positionMs: Long) {
                    currentPlayer?.seekTo(positionMs)
                }

                override fun setPlayWhenReady(playWhenReady: Boolean) {
                    currentPlayer?.playWhenReady = playWhenReady
                }

                override fun prepare() {
                    currentPlayer?.prepare()
                }
            }

        val rebuilder =
            PlaybackErrorRecoveryHandler.MediaSourceRebuilder { _ ->
                val trackId = mediaController.metadata?.id
                if (trackId.isNullOrEmpty() || trackId == TRACK_NOT_FOUND) {
                    Timber.w("[PlaybackRecovery] rebuild: no current trackId; aborting")
                    return@MediaSourceRebuilder null
                }
                val track =
                    withContext(Dispatchers.IO) {
                        trackRepository.getTrackAsync(trackId)
                    }
                if (track == null) {
                    Timber.w("[PlaybackRecovery] rebuild: trackId=$trackId not found in repository")
                    return@MediaSourceRebuilder null
                }
                // Direct playback is the normal startup path. A remote source error is the point
                // where Plex decision/transcode fallback becomes justified.
                // Resolve once at the recovery boundary and pass the stable context downstream.
                val playbackContext =
                    runCatching {
                        playbackUrlResolver.resolvePlaybackRequestContext(track.libraryId)
                    }.getOrNull()
                    ?: run {
                        Timber.e("[PlaybackRecovery] no explicit Plex context for track=$trackId")
                        return@MediaSourceRebuilder null
                    }
                val freshUrl =
                    playbackUrlResolver.resolveStreamingUrl(track)
                        ?: playbackUrlResolver.resolveDirectUrl(track)
                        ?: track.getRemoteTrackSource(playbackContext.route.uri)
                plexDataSourceFactory.setPlaybackRequestContext(track.libraryId, playbackContext)
                Timber.i("[PlaybackRecovery] Rebuilding MediaSource for track=$trackId source=REMOTE_FALLBACK")

                val dataSourceFactory =
                    SchemeAwarePlaybackDataSourceFactory(applicationContext, plexDataSourceFactory)
                androidx.media3.exoplayer.source.ProgressiveMediaSource.Factory(
                    dataSourceFactory,
                    chronicleTracingExtractorsFactory(
                        diagnostics = { event, detail ->
                            plexDataSourceFactory.remotePlaybackTiming?.markExtractor(event, detail)
                        },
                        extractorPosition = { position ->
                            plexDataSourceFactory.remotePlaybackTiming?.recordExtractorInputPosition(position)
                        },
                    ),
                )
                    .createMediaSource(
                        MediaItem.Builder()
                            .setMediaId(track.id)
                            .setUri(freshUrl)
                            .build(),
                    )
            }

        return PlaybackErrorRecoveryHandler(
            connectionRefreshCoordinator = connectionRefreshCoordinator,
            playbackUrlResolver = playbackUrlResolver,
            localBroadcastManager = localBroadcastManager,
            scope = serviceScope,
            playerHandle = playerHandle,
            mediaSourceRebuilder = rebuilder,
            playbackSourceRegistry = playbackSourceRegistry,
            trackRepository = trackRepository,
            bookRepository = bookRepository,
            downloadedMediaLocator = downloadedMediaLocator,
        )
    }

    /**
     * Sends an immediate progress update to Plex when playback pauses.
     * This ensures the Plex "Now Playing" dashboard shows the correct paused state
     * without waiting for the next regular polling interval.
     *
     * Includes debouncing to prevent rapid play/pause toggles from flooding the server.
     */
    private fun sendImmediatePauseUpdate() {
        val currentTime = System.currentTimeMillis()

        // Debounce: skip if we just sent a pause update recently
        if (currentTime - lastPauseUpdateTime < PAUSE_UPDATE_DEBOUNCE_MS) {
            Timber.d("Skipping pause update - debounced (last update ${currentTime - lastPauseUpdateTime}ms ago)")
            return
        }

        lastPauseUpdateTime = currentTime

        val currentTrack = mediaController.metadata?.id
        if (currentTrack == null || currentTrack == TRACK_NOT_FOUND) {
            Timber.d("Skipping pause update - no valid track")
            return
        }

        // Prefer the authoritative current-track position. The MediaSession position is
        // chapter-relative and must not be combined with a stale legacy chapter during a
        // pause/resume transition.
        val absolutePositionFromExtras =
            mediaController.playbackState?.extras
                ?.takeIf { it.containsKey(EXTRA_ABSOLUTE_TRACK_POSITION) }
                ?.getLong(EXTRA_ABSOLUTE_TRACK_POSITION)
        val playbackState = mediaController.playbackState
        val absolutePositionPresent =
            playbackState?.extras?.containsKey(EXTRA_ABSOLUTE_TRACK_POSITION) == true
        val resolvedPosition =
            resolvePlaybackPosition(
                absoluteTrackPositionMs = absolutePositionFromExtras,
                absolutePositionPresent = absolutePositionPresent,
                chapterRelativePositionMs = playbackState?.currentPlayBackPosition,
                chapter = playbackStateController.state.value.currentChapter,
                currentTrackId = currentTrack,
            )
        if (resolvedPosition == null) {
            ProgressDiagnostics.record(
                event = "POSITION_UNAVAILABLE",
                trackId = currentTrack,
                reason = "pause",
            )
            return
        }

        // Force immediate network update (forceNetworkUpdate = true)
        progressUpdater.updateProgress(
            trackId = currentTrack,
            playbackState = PLEX_STATE_PAUSED,
            progress = resolvedPosition.positionMs,
            forceNetworkUpdate = true,
            positionProvenance = resolvedPosition.provenance,
            writeReason = ProgressWriteReason.PAUSE,
        )

        Timber.i("Sent immediate pause update to Plex: position=${resolvedPosition.positionMs}ms")
    }

    override fun onChapterChange(chapter: local.oss.chronicle.data.model.Chapter) {
        Timber.i("Chapter changed to: ${chapter.title}")
        // Dispatch to main thread since we're accessing the player (ExoPlayer requires main thread access)
        serviceScope.launch(Injector.get().unhandledExceptionHandler()) {
            currentPlayer?.let { player ->
                // [ChapterDebug] Log the chapter change with player context (must be on main thread)
                val playerPosition = player.currentPosition
                val isPlaying = player.isPlaying
                val playbackState = player.playbackState

                Timber.d(
                    "[ChapterDebug] MediaPlayerService.onChapterChange: " +
                        "newChapter='${chapter.title}' (idx=${chapter.index}), " +
                        "chapterRange=[${chapter.startTimeOffset} - ${chapter.endTimeOffset}], " +
                        "playerPosition=$playerPosition, " +
                        "isPlaying=$isPlaying, " +
                        "playbackState=$playbackState",
                )

                // [ChapterDebug] Check if player position is actually in the new chapter range
                val isPositionInChapter = playerPosition in chapter.startTimeOffset..chapter.endTimeOffset
                if (!isPositionInChapter) {
                    Timber.w(
                        "[ChapterDebug] WARNING: playerPosition=$playerPosition is NOT in chapter range [${chapter.startTimeOffset} - ${chapter.endTimeOffset}]! " +
                            "This may indicate the chapter was set before seek completed.",
                    )
                }

                updateSessionMetadataFromPlayer(player)
                updateSessionPlaybackState()
            }
        }
    }
}

interface ServiceController {
    fun stopService()
}

interface ForegroundServiceController {
    fun startForeground(
        nowPlayingNotification: Int,
        notification: Notification,
    )

    fun stopForegroundService(removeNotification: Boolean)
}
