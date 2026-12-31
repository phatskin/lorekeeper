package local.oss.chronicle.data.sources.plex

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import java.nio.ByteBuffer
import java.nio.ByteOrder
import local.oss.chronicle.features.player.PlaybackStartTiming
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class LocalPlaybackDataSourceDiagnosticsTest {
    @Test
    fun `local decorator preserves offset and reports bounded startup reads without path`() {
        val logs = mutableListOf<String>()
        var elapsed = 0L
        val timing = PlaybackStartTiming(41L, nowElapsedMs = { elapsed }, sink = logs::add)
        timing.request("LOCAL", "plex:track/42")
        val delegate = RecordingDataSource()
        val source =
            SchemeAwarePlaybackDataSource(
                localFactory = DataSource.Factory { delegate },
                remoteFactory = errorRemoteFactory(),
                localTiming = timing,
                localTraceContexts =
                    mapOf(
                        "file:///private/chronicle/track.m4b" to
                            LocalPlaybackTraceContext(
                                bookId = "book-7",
                                trackId = "plex:track/42",
                                mediaItemId = "plex:track/42",
                                trackSequenceIndex = 2,
                            ),
                    ),
            )
        val spec =
            DataSpec.Builder()
                .setUri(Uri.parse("file:///private/chronicle/track.m4b"))
                .setPosition(5L)
                .setLength(10L)
                .build()

        assertEquals(27L, source.open(spec))
        val buffer = ByteArray(4)
        assertEquals(4, source.read(buffer, 0, buffer.size))
        source.close()
        elapsed = 1L
        source.open(spec)
        source.close()

        assertEquals(5L, delegate.openedSpec.position)
        assertEquals(10L, delegate.openedSpec.length)
        assertTrue(logs.any { it.contains("LOCAL_DATASOURCE_OPEN_START") && it.contains("position=5") })
        assertTrue(logs.any { it.contains("LOCAL_FIRST_READ") && it.contains("position=5") })
        assertTrue(logs.any { it.contains("LOCAL_FIRST_MEDIA_BYTES") && it.contains("position=9") })
        assertTrue(logs.any { it.contains("LOCAL_DATASOURCE_REOPEN") && it.contains("open=2") })
        assertFalse(logs.any { it.contains("/private/chronicle") })
    }

    @Test
    fun `local decorator never creates the remote source`() {
        var localCreates = 0
        var remoteCreates = 0
        val source =
            SchemeAwarePlaybackDataSource(
                localFactory = DataSource.Factory {
                    localCreates += 1
                    RecordingDataSource()
                },
                remoteFactory = object : HttpDataSource.Factory {
                    override fun createDataSource(): HttpDataSource {
                        remoteCreates += 1
                        error("remote factory must not be created for local playback")
                    }

                    override fun setDefaultRequestProperties(
                        defaultRequestProperties: Map<String, String>,
                    ): HttpDataSource.Factory = this
                },
            )

        source.open(DataSpec(Uri.parse("content://local.oss.chronicle/track/42")))
        source.close()

        assertEquals(1, localCreates)
        assertEquals(0, remoteCreates)
    }

    @Test
    fun `local structure diagnostic failure cannot escape read or mutate bytes`() {
        val events = mutableListOf<String>()
        var failDiagnosticOnce = true
        val timing =
            PlaybackStartTiming(42L, nowElapsedMs = { 0L }) { line ->
                if (failDiagnosticOnce && line.contains("MEDIA_CONTAINER_IDENTIFIED")) {
                    failDiagnosticOnce = false
                    throw IllegalStateException("diagnostic sink failure")
                }
                events += line
            }
        val payload = atom("ftyp", "M4B ".toByteArray() + ByteArray(4))
        val delegate = RecordingDataSource(payload)
        val source =
            SchemeAwarePlaybackDataSource(
                localFactory = DataSource.Factory { delegate },
                remoteFactory = errorRemoteFactory(),
                localTiming = timing,
            )
        val spec = DataSpec(Uri.parse("file:///private/chronicle/track.m4b"))
        source.open(spec)
        val buffer = ByteArray(payload.size + 3)
        val read = source.read(buffer, 3, payload.size)

        assertEquals(payload.size, read)
        assertTrue(payload.contentEquals(buffer.copyOfRange(3, 3 + read)))
        assertTrue(events.any { it.contains("MEDIA_STRUCTURE_DIAGNOSTIC_FAILED") })
        source.close()
    }

    private fun errorRemoteFactory(): HttpDataSource.Factory =
        object : HttpDataSource.Factory {
            override fun createDataSource(): HttpDataSource =
                error("remote factory must not be created for local playback")

            override fun setDefaultRequestProperties(
                defaultRequestProperties: Map<String, String>,
            ): HttpDataSource.Factory = this
        }

    private class RecordingDataSource(
        private val payload: ByteArray? = null,
    ) : DataSource {
        lateinit var openedSpec: DataSpec
        private var position = 0L

        override fun addTransferListener(transferListener: TransferListener) = Unit

        override fun open(dataSpec: DataSpec): Long {
            openedSpec = dataSpec
            position = dataSpec.position
            return (payload?.size?.toLong() ?: 32L) - dataSpec.position
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val size = payload?.size?.toLong() ?: 32L
            if (position >= size) return C.RESULT_END_OF_INPUT
            val count = minOf(length.toLong(), size - position).toInt()
            if (payload == null) {
                buffer.fill(1.toByte(), offset, offset + count)
            } else {
                payload.copyInto(buffer, offset, position.toInt(), position.toInt() + count)
            }
            position += count
            return count
        }

        override fun getUri(): Uri = openedSpec.uri

        override fun getResponseHeaders(): Map<String, List<String>> = emptyMap()

        override fun close() = Unit
    }

    private fun atom(type: String, payload: ByteArray): ByteArray =
        ByteBuffer.allocate(8 + payload.size).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(8 + payload.size)
            put(type.toByteArray(Charsets.ISO_8859_1))
            put(payload)
        }.array()
}
