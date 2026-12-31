package local.oss.chronicle.features.player

import android.content.ComponentName
import android.content.Context
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaControllerCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.support.v4.media.session.PlaybackStateCompat.Builder
import android.support.v4.media.session.PlaybackStateCompat.STATE_NONE
import androidx.lifecycle.MutableLiveData
import timber.log.Timber
import javax.inject.Inject

class MediaServiceConnection
    @Inject
    constructor(
        applicationContext: Context,
        serviceComponent: ComponentName,
    ) {
        val isConnected = MutableLiveData(false)
        val playbackState = MutableLiveData(EMPTY_PLAYBACK_STATE)
        val nowPlaying = MutableLiveData(NOTHING_PLAYING)

        // Add connection state tracking
        private var isConnecting = false
        private var connectionRequested = false
        private data class PendingConnection(
            val onConnected: () -> Unit?,
            val onFailed: () -> Unit,
        )

        private val pendingConnectCallbacks = mutableListOf<PendingConnection>()
        private var sessionReady = false

        private fun clearController() {
            mediaController?.unregisterCallback(mediaControllerCallback)
            mediaController = null
            transportControls = null
            sessionReady = false
            isConnected.postValue(false)
        }

        private fun dispatchConnectedCallbacks() {
            if (!isControllerReady) return
            val callbacks = pendingConnectCallbacks.toList()
            pendingConnectCallbacks.clear()
            Timber.i("[PlaybackInput] CONTROLLER_READY pending=${callbacks.size}")
            callbacks.forEach { it.onConnected.invoke() }
        }

        private fun failPendingConnections() {
            val callbacks = pendingConnectCallbacks.toList()
            pendingConnectCallbacks.clear()
            callbacks.forEach { it.onFailed.invoke() }
        }

        private fun startBrowserConnection() {
            if (isConnecting) return
            isConnecting = true
            try {
                if (mediaBrowser.isConnected) mediaBrowser.disconnect()
                mediaBrowser.connect()
            } catch (e: RuntimeException) {
                isConnecting = false
                clearController()
                failPendingConnections()
                Timber.w(e, "[PlaybackInput] CONTROLLER_CONNECT_FAILED reason=exception")
            }
        }

        private val connectionCallbacks =
            object : MediaBrowserCompat.ConnectionCallback() {
                override fun onConnected() {
                    if (!connectionRequested) {
                        Timber.i("[PlaybackLifecycle] BROWSER_CONNECTION_IGNORED reason=OWNER_RELEASED")
                        mediaBrowser.disconnect()
                        return
                    }
                    isConnecting = false
                    clearController()

                    // Create a MediaControllerCompat from the session token
                    val controller =
                        MediaControllerCompat(
                            applicationContext,
                            mediaBrowser.sessionToken,
                        )
                    mediaController = controller
                    this@MediaServiceConnection.transportControls = controller.transportControls
                    // Assign both references before registration: some platform implementations
                    // can deliver session-ready synchronously from registerCallback().
                    controller.registerCallback(mediaControllerCallback)

                    // MediaBrowser being connected only provides a session token. Transport
                    // commands stay queued until MediaControllerCompat reports onSessionReady().
                    Timber.i("[PlaybackInput] CONTROLLER_CONNECTED awaiting_session_ready")
                }

                override fun onConnectionSuspended() {
                    // The service has crashed. Retain accepted commands and reconnect cleanly
                    // instead of leaving stale controls attached to the old session.
                    Timber.i("Service connection suspended")
                    isConnecting = false
                    clearController()
                    if (pendingConnectCallbacks.isNotEmpty()) startBrowserConnection()
                }

                override fun onConnectionFailed() {
                    // The Service has refused our connection
                    Timber.i("Service connection failed")
                    isConnecting = false
                    clearController()
                    failPendingConnections()
                }
            }

        val mediaControllerCallback = MediaControllerCallback()

        val mediaBrowser: MediaBrowserCompat =
            MediaBrowserCompat(
                applicationContext,
                serviceComponent,
                connectionCallbacks,
                null,
            )

        var mediaController: MediaControllerCompat? = null

        var transportControls: MediaControllerCompat.TransportControls? = null

        val isControllerReady: Boolean
            get() = mediaBrowser.isConnected && sessionReady && transportControls != null

        inner class MediaControllerCallback : MediaControllerCompat.Callback() {
            override fun onSessionReady() {
                Timber.i("MediaController session ready")
                sessionReady = true
                isConnected.postValue(true)
                if (mediaController?.playbackState?.state ?: STATE_NONE != STATE_NONE) {
                    playbackState.postValue(
                        mediaController?.playbackState ?: EMPTY_PLAYBACK_STATE,
                    )
                    nowPlaying.postValue(mediaController?.metadata ?: NOTHING_PLAYING)
                }
                dispatchConnectedCallbacks()
                super.onSessionReady()
            }

            override fun onPlaybackStateChanged(state: PlaybackStateCompat?) {
                Timber.i("MediaController state: $state")
                playbackState.postValue(state ?: EMPTY_PLAYBACK_STATE)
            }

            override fun onMetadataChanged(metadata: MediaMetadataCompat?) {
                Timber.i("MediaController metadata: ${metadata?.describe()}")
                if (metadata?.id == null || metadata.title == null) {
                    nowPlaying.postValue(NOTHING_PLAYING)
                } else {
                    nowPlaying.postValue(metadata)
                }
            }

            override fun onSessionDestroyed() {
                Timber.i("MediaController callback is kill")
                clearController()
                if (pendingConnectCallbacks.isNotEmpty()) startBrowserConnection()
                super.onSessionDestroyed()
            }
        }

        fun disconnect() {
            Timber.i("Disconnecting MediaServiceConnection")
            connectionRequested = false
            val wasConnecting = isConnecting
            isConnecting = false
            pendingConnectCallbacks.clear()
            clearController()
            if (mediaBrowser.isConnected || wasConnecting) mediaBrowser.disconnect()
            Timber.i("[PlaybackLifecycle] BROWSER_CONNECTION_DISCONNECTED")
        }

        fun connect(onConnected: () -> Unit? = {}, onFailed: () -> Unit = {}) {
            connectionRequested = true
            if (isControllerReady) {
                Timber.d("Already connected and session-ready, executing callback immediately")
                onConnected.invoke()
                return
            }
            Timber.i("[PlaybackInput] CONTROLLER_COMMAND_DEFERRED reason=SESSION_NOT_READY")
            pendingConnectCallbacks.add(PendingConnection(onConnected, onFailed))
            if (!mediaBrowser.isConnected || mediaController == null) startBrowserConnection()
        }

        fun sendPause(): Boolean {
            val controls = transportControls
            if (controls == null) {
                Timber.i("[PlaybackInput] PLAY_COMMAND_BLOCKED reason=TRANSPORT_CONTROLS_MISSING command=PAUSE")
                return false
            }
            Timber.i("[PlaybackInput] PAUSE_COMMAND_SENT")
            controls.pause()
            return true
        }

        fun sendPlay(): Boolean {
            val controls = transportControls
            if (controls == null) {
                Timber.i("[PlaybackInput] PLAY_COMMAND_BLOCKED reason=TRANSPORT_CONTROLS_MISSING command=PLAY")
                return false
            }
            Timber.i("[PlaybackInput] PLAY_COMMAND_SENT")
            controls.play()
            return true
        }

        fun sendPlayFromMediaId(
            bookId: String,
            extras: android.os.Bundle,
        ): Boolean {
            if (!PlaybackInputPolicy.isPlayableMediaId(bookId)) {
                Timber.i("[PlaybackInput] PLAY_COMMAND_BLOCKED reason=NO_VALID_MEDIA_ID")
                return false
            }
            val controls = transportControls
            if (controls == null) {
                Timber.i(
                    "[PlaybackInput] PLAY_COMMAND_BLOCKED " +
                        "reason=TRANSPORT_CONTROLS_MISSING command=PLAY_FROM_MEDIA_ID",
                )
                return false
            }
            Timber.i(
                "[PlaybackInput] PLAY_FROM_MEDIA_ID_SENT " +
                    "mediaId=${bookId.substringAfterLast(':')}",
            )
            controls.playFromMediaId(bookId, extras)
            return true
        }
    }

val EMPTY_PLAYBACK_STATE: PlaybackStateCompat =
    Builder()
        .setState(STATE_NONE, 0, 0f)
        .build()

val NOTHING_PLAYING: MediaMetadataCompat =
    MediaMetadataCompat.Builder()
        .putString(MediaMetadataCompat.METADATA_KEY_MEDIA_ID, "")
        .putString(MediaMetadataCompat.METADATA_KEY_TITLE, "")
        .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, 0)
        .build()
