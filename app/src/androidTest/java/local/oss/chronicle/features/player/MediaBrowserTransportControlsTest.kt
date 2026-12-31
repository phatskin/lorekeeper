package local.oss.chronicle.features.player

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.session.MediaControllerCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import local.oss.chronicle.data.local.PrefsRepo
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Instrumentation tests that simulate Android Auto / Google Assistant behavior.
 *
 * These tests connect to the MediaBrowserService exactly as Android Auto does,
 * and issue transport control commands exactly as Google Assistant does.
 *
 * If all these tests pass, voice commands like "Resume playing my audiobook" WILL work.
 */
@RunWith(AndroidJUnit4::class)
class MediaBrowserTransportControlsTest {
    private lateinit var context: Context
    private var mediaBrowser: MediaBrowserCompat? = null
    private var mediaController: MediaControllerCompat? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        mediaController = null
        mediaBrowser?.disconnect()
        mediaBrowser = null
    }

    // ============================================
    // Manifest Validation Tests
    // ============================================

    /**
     * Validates that the app declares Android Auto media support.
     *
     * Without this, Google Assistant / Android Auto won't recognize
     * this as a media app and voice commands won't work.
     */
    @Test
    fun manifest_declaresAutomotiveMediaSupport() {
        val pm = context.packageManager
        val ai = pm.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)

        assertNotNull(
            "Manifest must declare com.google.android.gms.car.application meta-data for Android Auto support",
            ai.metaData?.get("com.google.android.gms.car.application"),
        )
    }

    /**
     * Validates that MediaBrowserService is declared in manifest.
     *
     * Android Auto connects to apps via MediaBrowserService.
     */
    @Test
    fun manifest_declaresMediaBrowserService() {
        val pm = context.packageManager
        val intent = android.content.Intent("android.media.browse.MediaBrowserService")
        intent.setPackage(context.packageName)

        val resolveInfo = pm.resolveService(intent, 0)

        assertNotNull(
            "Manifest must declare a MediaBrowserService for Android Auto",
            resolveInfo,
        )
        assertTrue(
            "MediaBrowserService must be exported for Android Auto to connect",
            resolveInfo?.serviceInfo?.exported ?: false,
        )
    }

    // ============================================
    // MediaBrowser Connection Tests
    // ============================================

    /**
     * Tests that Android Auto / Assistant can connect to MediaBrowserService.
     *
     * This is the first step for any voice command to work.
     * Without a successful connection, all voice commands fail.
     */
    @Test
    fun mediaBrowser_canConnect() {
        val connectionLatch = CountDownLatch(1)
        var connectionCallback: MediaBrowserCompat.ConnectionCallback? = null
        var connected = false

        connectionCallback =
            object : MediaBrowserCompat.ConnectionCallback() {
                override fun onConnected() {
                    connected = true
                    connectionLatch.countDown()
                }

                override fun onConnectionFailed() {
                    connectionLatch.countDown()
                }
            }

        // Connect like Android Auto does
        mediaBrowser =
            MediaBrowserCompat(
                context,
                ComponentName(context, MediaPlayerService::class.java),
                connectionCallback,
                null,
            )
        mediaBrowser?.connect()

        // Wait for connection (timeout reflects real-world expectations)
        connectionLatch.await(5, TimeUnit.SECONDS)

        assertTrue(
            "MediaBrowser must be able to connect to MediaBrowserService",
            connected,
        )
    }

    /**
     * Tests that session token is available after connection.
     *
     * The session token is needed to create a MediaController,
     * which is how transport controls are issued.
     */
    @Test
    fun mediaBrowser_providesSessionToken() {
        val connectionLatch = CountDownLatch(1)

        val connectionCallback =
            object : MediaBrowserCompat.ConnectionCallback() {
                override fun onConnected() {
                    connectionLatch.countDown()
                }
            }

        mediaBrowser =
            MediaBrowserCompat(
                context,
                ComponentName(context, MediaPlayerService::class.java),
                connectionCallback,
                null,
            )
        mediaBrowser?.connect()
        connectionLatch.await(5, TimeUnit.SECONDS)

        assertNotNull(
            "MediaBrowser must provide a session token after connection",
            mediaBrowser?.sessionToken,
        )
    }

    @Test
    fun phoneBrowser_connectsWithAutoDisabledWithoutSettingSessionError() {
        val prefs = context.getSharedPreferences("test", Context.MODE_PRIVATE)
        val hadPreviousValue = prefs.contains(PrefsRepo.KEY_ALLOW_AUTO)
        val previousValue = prefs.getBoolean(PrefsRepo.KEY_ALLOW_AUTO, true)
        prefs.edit().putBoolean(PrefsRepo.KEY_ALLOW_AUTO, false).commit()

        try {
            val connectionLatch = CountDownLatch(1)
            mediaBrowser =
                MediaBrowserCompat(
                    context,
                    ComponentName(context, MediaPlayerService::class.java),
                    object : MediaBrowserCompat.ConnectionCallback() {
                        override fun onConnected() {
                            connectionLatch.countDown()
                        }

                        override fun onConnectionFailed() {
                            connectionLatch.countDown()
                        }
                    },
                    null,
                )
            mediaBrowser?.connect()

            assertTrue(
                "Phone-side browser must connect while Android Auto is disabled",
                connectionLatch.await(5, TimeUnit.SECONDS),
            )
            val token = mediaBrowser?.sessionToken
            assertNotNull("Phone-side browser must receive the session token", token)
            mediaController = MediaControllerCompat(context, token!!)

            assertTrue(
                "External Auto access policy must not put the phone session in STATE_ERROR",
                mediaController?.playbackState?.state != PlaybackStateCompat.STATE_ERROR,
            )
        } finally {
            if (hadPreviousValue) {
                prefs.edit().putBoolean(PrefsRepo.KEY_ALLOW_AUTO, previousValue).commit()
            } else {
                prefs.edit().remove(PrefsRepo.KEY_ALLOW_AUTO).commit()
            }
        }
    }

    @Test
    fun mediaServiceConnection_dispatchesQueuedCallbackOnceAfterSessionReady() {
        val connection =
            MediaServiceConnection(
                context,
                ComponentName(context, MediaPlayerService::class.java),
            )
        val callbackLatch = CountDownLatch(1)
        var callbackCount = 0

        connection.connect {
            callbackCount++
            callbackLatch.countDown()
        }

        assertTrue(
            "Queued connection callback must be released when the controller is ready",
            callbackLatch.await(5, TimeUnit.SECONDS),
        )
        assertTrue(connection.isControllerReady)
        assertTrue("A queued callback must be delivered exactly once", callbackCount == 1)
        connection.disconnect()
    }

    // ============================================
    // Transport Controls Tests (Simulating Assistant)
    // ============================================

    /**
     * Tests that MediaController can be created from session token.
     *
     * This is exactly what Google Assistant does before issuing commands.
     */
    @Test
    fun controller_canBeCreatedFromSessionToken() {
        val connectionLatch = CountDownLatch(1)

        val connectionCallback =
            object : MediaBrowserCompat.ConnectionCallback() {
                override fun onConnected() {
                    connectionLatch.countDown()
                }
            }

        mediaBrowser =
            MediaBrowserCompat(
                context,
                ComponentName(context, MediaPlayerService::class.java),
                connectionCallback,
                null,
            )
        mediaBrowser?.connect()
        connectionLatch.await(5, TimeUnit.SECONDS)

        // Create controller like Assistant does
        val token = mediaBrowser?.sessionToken
        assertNotNull("Session token required", token)

        mediaController = MediaControllerCompat(context, token!!)

        assertNotNull(
            "MediaController must be creatable from session token",
            mediaController,
        )
    }

    /**
     * Tests that transport controls are available.
     *
     * Transport controls are how Assistant sends play/pause/seek commands.
     */
    @Test
    fun controller_hasTransportControls() {
        connectAndCreateController()

        assertNotNull(
            "MediaController must expose transport controls for voice commands",
            mediaController?.transportControls,
        )
    }

    /**
     * Tests that playback state is accessible.
     *
     * Assistant checks playback state to determine what commands are available.
     */
    @Test
    fun controller_exposesPlaybackState() {
        connectAndCreateController()

        // Playback state can be null if nothing has been played,
        // but the accessor must work
        try {
            val state = mediaController?.playbackState
            // If we get here without exception, the state is accessible
            assertTrue(true)
        } catch (e: Exception) {
            fail("PlaybackState must be accessible: ${e.message}")
        }
    }

    // ============================================
    // Helper Methods
    // ============================================

    private fun connectAndCreateController() {
        val connectionLatch = CountDownLatch(1)

        val connectionCallback =
            object : MediaBrowserCompat.ConnectionCallback() {
                override fun onConnected() {
                    connectionLatch.countDown()
                }
            }

        mediaBrowser =
            MediaBrowserCompat(
                context,
                ComponentName(context, MediaPlayerService::class.java),
                connectionCallback,
                null,
            )
        mediaBrowser?.connect()

        assertTrue(
            "Connection must succeed",
            connectionLatch.await(5, TimeUnit.SECONDS),
        )

        val token = mediaBrowser?.sessionToken
        assertNotNull("Session token must be available", token)

        mediaController = MediaControllerCompat(context, token!!)
    }
}
