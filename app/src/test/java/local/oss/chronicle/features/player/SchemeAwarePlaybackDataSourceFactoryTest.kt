package local.oss.chronicle.features.player

import android.content.Context
import android.net.Uri
import android.support.v4.media.MediaMetadataCompat
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import local.oss.chronicle.data.sources.plex.DownloadedMediaIntegrity
import local.oss.chronicle.data.sources.plex.SchemeAwarePlaybackDataSourceFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SchemeAwarePlaybackDataSourceFactoryTest {
    private val context = mockk<Context>(relaxed = true)

    @Test
    fun `file URI uses local source without creating Plex source`() {
        val local = mockDataSource()
        val localFactory = mockk<DataSource.Factory>()
        val remoteFactory = mockk<HttpDataSource.Factory>(relaxed = true)
        every { localFactory.createDataSource() } returns local

        val source = SchemeAwarePlaybackDataSourceFactory(context, remoteFactory, localFactory).createDataSource()
        source.open(DataSpec(Uri.parse("file:///private/chronicle/track.m4b")))

        verify(exactly = 1) { localFactory.createDataSource() }
        verify(exactly = 1) { local.open(any()) }
        verify(exactly = 0) { remoteFactory.createDataSource() }
    }

    @Test
    fun `content URI uses local source without creating Plex source`() {
        val local = mockDataSource()
        val localFactory = mockk<DataSource.Factory>()
        val remoteFactory = mockk<HttpDataSource.Factory>(relaxed = true)
        every { localFactory.createDataSource() } returns local

        val source = SchemeAwarePlaybackDataSourceFactory(context, remoteFactory, localFactory).createDataSource()
        source.open(DataSpec(Uri.parse("content://local.oss.chronicle/track/125636")))

        verify(exactly = 1) { local.open(any()) }
        verify(exactly = 0) { remoteFactory.createDataSource() }
    }

    @Test
    fun `HTTP URI creates the scoped remote source`() {
        val localFactory = mockk<DataSource.Factory>(relaxed = true)
        val remoteFactory = mockk<HttpDataSource.Factory>()
        every { remoteFactory.createDataSource() } returns mockk<HttpDataSource>(relaxed = true) {
            every { open(any()) } returns 0L
        }

        val source = SchemeAwarePlaybackDataSourceFactory(context, remoteFactory, localFactory).createDataSource()
        source.open(DataSpec(Uri.parse("https://plex.example/library/parts/1/file.m4b")))

        verify(exactly = 1) { remoteFactory.createDataSource() }
        verify(exactly = 0) { localFactory.createDataSource() }
    }

    @Test
    fun `missing remote context still fails closed at the Plex boundary`() {
        val plexFactory = mockk<HttpDataSource.Factory>()
        every { plexFactory.createDataSource() } throws
            IllegalStateException("Remote Media3 data source requires an explicit PlexRequestContext")
        val localFactory = mockk<DataSource.Factory>(relaxed = true)
        val source = SchemeAwarePlaybackDataSourceFactory(context, plexFactory, localFactory).createDataSource()

        assertThrows(IllegalStateException::class.java) {
            source.open(DataSpec(Uri.parse("https://plex.example/library/parts/1/file.m4b")))
        }
        verify(exactly = 0) { localFactory.createDataSource() }
    }

    @Test
    fun `local playback diagnostics retain local classification`() {
        val error = PlaybackException("local failure", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        val inspection = DownloadedMediaIntegrity.inspect(null, 966520474L)
        val message = PlaybackDiagnostics.format(
            error = error,
            trackId = "plex:125636",
            source = PlaybackSource.LocalFile("plex:125636", mockk(relaxed = true)),
            integrity = inspection,
        )

        assertTrue(message.contains("localOrRemote=LOCAL"))
        assertTrue(message.contains("dataSourceType=LOCAL_FILE"))
        assertTrue(message.contains("expectedBytesKnown=true"))
    }

    @Test
    fun `media source keeps the track ID for source registry diagnostics`() {
        val metadata = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_MEDIA_ID, "plex:125636")
            .putString(MediaMetadataCompat.METADATA_KEY_MEDIA_URI, "file:///private/chronicle/track.m4b")
            .build()
        val source = metadata.toMediaSource(mockk(relaxed = true))

        assertEquals("plex:125636", source.mediaItem.mediaId)
    }

    private fun mockDataSource(): DataSource = mockk(relaxed = true) {
        every { open(any()) } returns 0L
    }
}
