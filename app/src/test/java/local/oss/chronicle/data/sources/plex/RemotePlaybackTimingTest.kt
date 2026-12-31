package local.oss.chronicle.data.sources.plex

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class RemotePlaybackTimingTest {
    @Test
    fun `multiple opens in one session receive distinct request ids and isolated byte counts`() {
        var elapsedMs = 0L
        val events = mutableListOf<String>()
        val timing = RemotePlaybackTiming(12L, "plex:track/one", { elapsedMs }, events::add)

        val first = TimingHttpDataSource(
            FakeHttpDataSource(reads = ArrayDeque(listOf(5, -1))),
            timing,
        )
        first.open(spec(position = 0L, length = 100L))
        first.read(ByteArray(8), 0, 8)
        first.read(ByteArray(8), 0, 8)
        first.close()

        elapsedMs = 25L
        val second = TimingHttpDataSource(
            FakeHttpDataSource(reads = ArrayDeque(listOf(7, -1))),
            timing,
        )
        second.open(spec(position = 100L, length = 50L))
        second.read(ByteArray(8), 0, 8)
        second.read(ByteArray(8), 0, 8)
        second.close()

        assertEquals(5L, timing.httpBytesRead(1))
        assertEquals(7L, timing.httpBytesRead(2))
        assertTrue(events.any { it.contains("REMOTE_HTTP_OPEN_START") && it.contains("request=1") && it.contains("byteStart=0") })
        assertTrue(events.any { it.contains("REMOTE_HTTP_OPEN_START") && it.contains("request=2") && it.contains("byteStart=100") })
        assertTrue(events.any { it.contains("request=1") && it.contains("requestElapsedMs=0") })
        assertTrue(events.any { it.contains("request=2") && it.contains("requestElapsedMs=0") })
        assertTrue(events.any { it.contains("request=1") && it.contains("REMOTE_HTTP_CLOSE") && it.contains("bytesRead=5") })
        assertTrue(events.any { it.contains("request=2") && it.contains("REMOTE_HTTP_CLOSE") && it.contains("bytesRead=7") })
    }

    @Test
    fun `close before terminal event cancels only the corresponding request`() {
        val events = mutableListOf<String>()
        val timing = RemotePlaybackTiming(13L, "track", nowElapsedMs = { 0L }, sink = events::add)
        val dataSource = TimingHttpDataSource(
            FakeHttpDataSource(reads = ArrayDeque(listOf(3)), emitTransferEnd = false),
            timing,
        )

        dataSource.open(spec(position = 20L, length = 30L))
        dataSource.read(ByteArray(4), 0, 4)
        dataSource.close()

        assertTrue(events.any { it.contains("MEDIA3_LOAD_CANCELLED") && it.contains("request=1") })
        assertTrue(events.any { it.contains("REMOTE_HTTP_CLOSE") && it.contains("request=1") && it.contains("bytesRead=3") })
        assertFalse(events.any { it.contains("MEDIA3_LOAD_COMPLETED") && it.contains("request=1") })
    }

    @Test
    fun `read failure terminates the correct request without exposing exception text`() {
        val events = mutableListOf<String>()
        val timing = RemotePlaybackTiming(14L, "track", nowElapsedMs = { 0L }, sink = events::add)
        val dataSource = TimingHttpDataSource(
            FakeHttpDataSource(readFailure = IOException("https://user:secret@example.invalid?X-Plex-Token=token")),
            timing,
        )

        dataSource.open(spec(position = 0L, length = C.LENGTH_UNSET.toLong()))
        try {
            dataSource.read(ByteArray(4), 0, 4)
        } catch (_: IOException) {
            // Expected: the wrapper records the safe failure class and rethrows the original error.
        }

        assertTrue(events.any { it.contains("MEDIA3_LOAD_FAILED") && it.contains("request=1") })
        assertFalse(events.any { it.contains("user:secret") || it.contains("X-Plex-Token") || it.contains("token") })
    }

    @Test
    fun `structure diagnostic failure is isolated and read bytes remain unchanged`() {
        val events = mutableListOf<String>()
        var failDiagnosticOnce = true
        val timing =
            RemotePlaybackTiming(141L, nowElapsedMs = { 0L }) { line ->
                if (failDiagnosticOnce && line.contains("MEDIA_CONTAINER_IDENTIFIED")) {
                    failDiagnosticOnce = false
                    throw IllegalStateException("diagnostic sink failure")
                }
                events += line
            }
        val payload = ftyp() + atom("moov", ByteArray(0))
        val dataSource = TimingHttpDataSource(PayloadHttpDataSource(payload), timing)
        dataSource.open(spec(position = 0L, length = payload.size.toLong()))
        val buffer = ByteArray(payload.size + 7)
        val read = dataSource.read(buffer, 7, payload.size)

        assertEquals(payload.size, read)
        assertTrue(payload.contentEquals(buffer.copyOfRange(7, 7 + read)))
        assertEquals(1, events.count { it.contains("MEDIA_STRUCTURE_DIAGNOSTIC_FAILED") })
        dataSource.close()
    }

    @Test
    fun `request diagnostics expose method and range shape but not authenticated query values`() {
        val events = mutableListOf<String>()
        val timing = RemotePlaybackTiming(15L, "plex:track/private", nowElapsedMs = { 0L }, sink = events::add)
        val dataSource = TimingHttpDataSource(FakeHttpDataSource(), timing)

        dataSource.open(
            DataSpec.Builder()
                .setUri(Uri.parse("https://server.example:32400/library/metadata/7?X-Plex-Token=secret"))
                .setHttpMethod(DataSpec.HTTP_METHOD_GET)
                .setPosition(4096L)
                .setLength(8192L)
                .build(),
        )

        val openLine = events.first { it.contains("REMOTE_HTTP_OPEN_START") }
        assertTrue(openLine.contains("method=GET"))
        assertTrue(openLine.contains("rangeRequested=true"))
        assertTrue(openLine.contains("byteStart=4096"))
        assertTrue(openLine.contains("byteEnd=12287"))
        assertTrue(openLine.contains("queryPresent=true"))
        assertTrue(events.any { it.contains("RESPONSE_HEADERS_COMPLETE") && it.contains("contentType=audio/mpeg") })
        assertFalse(openLine.contains("secret"))
        assertFalse(openLine.contains("X-Plex-Token"))
    }

    @Test
    fun `remote open includes safe logical media and position context`() {
        val events = mutableListOf<String>()
        val timing = RemotePlaybackTiming(16L, "plex:track/42", nowElapsedMs = { 0L }, sink = events::add)
        val context =
            RemotePlaybackTrackContext(
                sourceUri = "https://server.example:32400/media/track.m4b",
                bookId = "plex:book/7",
                trackId = "plex:track/42",
                mediaItemId = "plex:track/42",
                trackSequenceIndex = 3,
                requestedAbsoluteBookPositionMs = 540_000L,
                requestedTrackRelativePositionMs = 4_500L,
                canonicalChapterId = "101",
                canonicalChapterIndex = 4L,
                requestedChapterRelativePositionMs = 1_200L,
            )
        val dataSource =
            TimingHttpDataSource(
                FakeHttpDataSource(),
                timing,
                trackContexts = mapOf(context.sourceUri to context),
            )

        dataSource.open(
            DataSpec.Builder()
                .setUri(Uri.parse("${context.sourceUri}?X-Plex-Token=secret"))
                .setPosition(128L)
                .setLength(256L)
                .build(),
        )

        val openLine = events.first { it.contains("REMOTE_HTTP_OPEN_START") }
        assertTrue(openLine.contains("book=book_7"))
        assertTrue(openLine.contains("logicalTrack=track_42"))
        assertTrue(openLine.contains("mediaItem=track_42"))
        assertTrue(openLine.contains("trackSequenceIndex=3"))
        assertTrue(openLine.contains("requestedAbsoluteBookPositionMs=540000"))
        assertTrue(openLine.contains("requestedTrackRelativePositionMs=4500"))
        assertTrue(openLine.contains("canonicalChapter=101"))
        assertTrue(openLine.contains("canonicalChapterIndex=4"))
        assertTrue(openLine.contains("requestedChapterRelativePositionMs=1200"))
        assertFalse(openLine.contains("secret"))
        assertFalse(openLine.contains("X-Plex-Token"))
    }

    @Test
    fun `startup total is emitted once for a timing session`() {
        val events = mutableListOf<String>()
        val timing = RemotePlaybackTiming(17L, nowElapsedMs = { 0L }, sink = events::add)

        timing.markPlaybackStarted()
        timing.markPlaybackStarted()

        assertEquals(1, events.count { it.contains("REMOTE_PLAY_TOTAL_STARTUP_MS") })
        assertEquals(1, events.count { it.contains("PLAYBACK_STARTED") })
    }

    private fun spec(
        position: Long,
        length: Long,
    ): DataSpec =
        DataSpec.Builder()
            .setUri(Uri.parse("https://server.example:32400/media/track.m4b"))
            .setPosition(position)
            .setLength(length)
            .build()

    private class FakeHttpDataSource(
        private val reads: ArrayDeque<Int> = ArrayDeque(listOf(-1)),
        private val readFailure: IOException? = null,
        private val emitTransferEnd: Boolean = true,
    ) : HttpDataSource {
        private val listeners = mutableListOf<TransferListener>()

        override fun addTransferListener(transferListener: TransferListener) {
            listeners += transferListener
        }

        override fun open(dataSpec: DataSpec): Long {
            currentSpec = dataSpec
            listeners.forEach {
                it.onTransferInitializing(this, dataSpec, true)
                it.onTransferStart(this, dataSpec, true)
            }
            return 100L
        }

        override fun read(
            buffer: ByteArray,
            offset: Int,
            length: Int,
        ): Int {
            readFailure?.let { throw it }
            val result = if (reads.isEmpty()) -1 else reads.removeFirst()
            if (result > 0) {
                listeners.forEach { it.onBytesTransferred(this, currentSpec, true, result) }
            }
            if (result == -1 && emitTransferEnd) {
                listeners.forEach { it.onTransferEnd(this, currentSpec, true) }
            }
            return result
        }

        private lateinit var currentSpec: DataSpec

        override fun getUri(): Uri = currentSpec.uri

        override fun getResponseHeaders(): Map<String, List<String>> =
            mapOf(
                "Content-Type" to listOf("audio/mpeg; charset=binary"),
                "Content-Length" to listOf("100"),
                "Content-Range" to listOf("bytes 0-99/100"),
            )

        override fun close() = Unit

        override fun setRequestProperty(name: String, value: String) = Unit

        override fun clearRequestProperty(name: String) = Unit

        override fun clearAllRequestProperties() = Unit

        override fun getResponseCode(): Int = 206
    }

    private class PayloadHttpDataSource(
        private val payload: ByteArray,
    ) : HttpDataSource {
        private lateinit var currentSpec: DataSpec
        private val listeners = mutableListOf<TransferListener>()
        private var position = 0

        override fun addTransferListener(transferListener: TransferListener) {
            listeners += transferListener
        }

        override fun open(dataSpec: DataSpec): Long {
            currentSpec = dataSpec
            position = dataSpec.position.toInt()
            listeners.forEach {
                it.onTransferInitializing(this, dataSpec, true)
                it.onTransferStart(this, dataSpec, true)
            }
            return (payload.size - position).toLong()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (position >= payload.size) return C.RESULT_END_OF_INPUT
            val count = minOf(length, payload.size - position)
            payload.copyInto(buffer, offset, position, position + count)
            position += count
            listeners.forEach { it.onBytesTransferred(this, currentSpec, true, count) }
            return count
        }

        override fun getUri(): Uri = currentSpec.uri

        override fun getResponseHeaders(): Map<String, List<String>> =
            mapOf("Content-Type" to listOf("audio/mp4"))

        override fun close() = Unit

        override fun setRequestProperty(name: String, value: String) = Unit

        override fun clearRequestProperty(name: String) = Unit

        override fun clearAllRequestProperties() = Unit

        override fun getResponseCode(): Int = 200
    }

    private fun ftyp(): ByteArray = atom("ftyp", "M4B ".toByteArray() + ByteArray(4))

    private fun atom(type: String, payload: ByteArray): ByteArray =
        ByteBuffer.allocate(8 + payload.size).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(8 + payload.size)
            put(type.toByteArray(Charsets.ISO_8859_1))
            put(payload)
        }.array()
}
