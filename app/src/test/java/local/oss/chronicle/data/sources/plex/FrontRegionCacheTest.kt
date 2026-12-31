package local.oss.chronicle.data.sources.plex

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class FrontRegionCacheTest {
    private val uri = Uri.parse("https://plex.example/library/parts/42/book.m4b")

    @Test
    fun `cold MP4 read uses upstream and creates a completed bounded cache`() {
        val root = temporaryDirectory()
        val store = FrontRegionCacheStore(root)
        val bytes = mp4Bytes()
        val upstream = FakeHttpDataSource(bytes)
        val source = dataSource(store, upstream)

        val read = readAll(source, DataSpec(uri))
        source.close()

        assertArrayEquals(bytes, read)
        assertEquals(1, upstream.openCount)
        val lookup = store.lookup(identity(bytes.size.toLong()))
        assertEquals(FrontRegionCacheLookupResult.HIT, lookup.result)
        assertNotNull(lookup.entry)
        assertTrue(lookup.entry!!.boundaryBytes < bytes.size)
        assertTrue(lookup.entry!!.boundaryBytes <= FrontRegionCacheStore.MAX_ENTRY_BYTES)
        assertFalse(root.walkTopDown().any { it.isFile && it.name.endsWith(".tmp") })
        deleteRecursively(root)
    }

    @Test
    fun `warm byte zero request is fully served from cache without upstream`() {
        val root = temporaryDirectory()
        val store = FrontRegionCacheStore(root)
        val bytes = mp4Bytes()
        populate(store, bytes)
        val entry = requireNotNull(store.lookup(identity(bytes.size.toLong())).entry)
        val upstream = FakeHttpDataSource(bytes)
        val source = dataSource(store, upstream)
        val read = readAll(
            source,
            DataSpec.Builder().setUri(uri).setPosition(0L).setLength(entry.boundaryBytes).build(),
        )
        source.close()

        assertArrayEquals(bytes.copyOf(entry.boundaryBytes.toInt()), read)
        assertEquals(0, upstream.openCount)
        assertEquals(
            FrontRegionCacheLookupResult.HIT,
            FrontRegionCacheStore(root).lookup(identity(bytes.size.toLong())).result,
        )
        deleteRecursively(root)
    }

    @Test
    fun `warm length unset initialization continues from cache into upstream`() {
        val root = temporaryDirectory()
        val store = FrontRegionCacheStore(root)
        val bytes = mp4Bytes()
        populate(store, bytes)
        val entry = requireNotNull(store.lookup(identity(bytes.size.toLong())).entry)
        val upstream = FakeHttpDataSource(bytes)
        val events = mutableListOf<Pair<String, String?>>()
        val source = dataSource(store, upstream, diagnostics = { event, detail -> events += event to detail })

        val openedLength = source.open(DataSpec(uri))
        assertEquals(bytes.size.toLong(), openedLength)
        val read = readAllAfterOpen(source)
        source.close()

        assertArrayEquals(bytes, read)
        assertEquals(1, upstream.openCount)
        assertEquals(entry.boundaryBytes, upstream.openedSpecs.single().position)
        assertTrue(events.any { it.first == "FRONT_CACHE_TO_REMOTE" })
        assertTrue(events.any { it.first == "FRONT_CACHE_UPSTREAM_EOF" })
        deleteRecursively(root)
    }

    @Test
    fun `finite range crossing cache boundary still stitches from exact boundary`() {
        val root = temporaryDirectory()
        val store = FrontRegionCacheStore(root)
        val bytes = mp4Bytes()
        populate(store, bytes)
        val entry = requireNotNull(store.lookup(identity(bytes.size.toLong())).entry)
        val upstream = FakeHttpDataSource(bytes)
        val source = dataSource(store, upstream)
        val length = 32L

        val read = readAll(
            source,
            DataSpec.Builder().setUri(uri).setPosition(0L).setLength(entry.boundaryBytes + length).build(),
        )
        source.close()

        assertArrayEquals(bytes.copyOf((entry.boundaryBytes + length).toInt()), read)
        assertEquals(1, upstream.openCount)
        assertEquals(entry.boundaryBytes, upstream.openedSpecs.single().position)
        assertEquals(length, upstream.openedSpecs.single().length)
        deleteRecursively(root)
    }

    @Test
    fun `resume range outside front cache remains an upstream request`() {
        val root = temporaryDirectory()
        val store = FrontRegionCacheStore(root)
        val bytes = mp4Bytes()
        populate(store, bytes)
        val entry = requireNotNull(store.lookup(identity(bytes.size.toLong())).entry)
        val upstream = FakeHttpDataSource(bytes)
        val source = dataSource(store, upstream)
        val position = entry.boundaryBytes + 10L
        val read = readAll(
            source,
            DataSpec.Builder().setUri(uri).setPosition(position).setLength(32L).build(),
        )
        source.close()

        assertArrayEquals(bytes.copyOfRange(position.toInt(), position.toInt() + 32), read)
        assertEquals(1, upstream.openCount)
        assertEquals(position, upstream.openedSpecs.single().position)
        deleteRecursively(root)
    }

    @Test
    fun `non zero finite request wholly inside cached prefix is served from cache`() {
        val root = temporaryDirectory()
        val store = FrontRegionCacheStore(root)
        val bytes = mp4Bytes()
        populate(store, bytes)
        val entry = requireNotNull(store.lookup(identity(bytes.size.toLong())).entry)
        val upstream = FakeHttpDataSource(bytes)
        val events = mutableListOf<Pair<String, String?>>()
        val source = dataSource(store, upstream, diagnostics = { event, detail -> events += event to detail })
        val position = entry.boundaryBytes - 8L

        val read = readAll(
            source,
            DataSpec.Builder().setUri(uri).setPosition(position).setLength(8L).build(),
        )
        source.close()

        assertArrayEquals(bytes.copyOfRange(position.toInt(), entry.boundaryBytes.toInt()), read)
        assertEquals(0, upstream.openCount)
        val hit = events.first { it.first == "FRONT_CACHE_NONZERO_HIT" }
        assertTrue(hit.second.orEmpty().contains("position=$position"))
        assertTrue(hit.second.orEmpty().contains("availableCachedBytes=8"))
        assertTrue(hit.second.orEmpty().contains("servedLength=8"))
        deleteRecursively(root)
    }

    @Test
    fun `unbounded non zero request continues after cached suffix`() {
        val root = temporaryDirectory()
        val store = FrontRegionCacheStore(root)
        val bytes = mp4Bytes()
        populate(store, bytes)
        val entry = requireNotNull(store.lookup(identity(bytes.size.toLong())).entry)
        val upstream = FakeHttpDataSource(bytes)
        val events = mutableListOf<Pair<String, String?>>()
        val source = dataSource(store, upstream, diagnostics = { event, detail -> events += event to detail })
        val position = entry.boundaryBytes - 8L

        val openedLength = source.open(DataSpec.Builder().setUri(uri).setPosition(position).build())
        val read = readAllAfterOpen(source)
        source.close()

        assertEquals(bytes.size.toLong() - position, openedLength)
        assertArrayEquals(bytes.copyOfRange(position.toInt(), bytes.size), read)
        assertEquals(1, upstream.openCount)
        assertEquals(entry.boundaryBytes, upstream.openedSpecs.single().position)
        assertTrue(events.any { it.first == "FRONT_CACHE_TO_REMOTE" })
        assertTrue(events.any { it.first == "FRONT_CACHE_UPSTREAM_EOF" })
        assertTrue(events.any { it.first == "FRONT_CACHE_NONZERO_HIT" && it.second.orEmpty().contains("requestedLength=-1") })
        deleteRecursively(root)
    }

    @Test
    fun `upstream read exceptions after cache transition still propagate`() {
        val root = temporaryDirectory()
        val store = FrontRegionCacheStore(root)
        val bytes = mp4Bytes()
        populate(store, bytes)
        val entry = requireNotNull(store.lookup(identity(bytes.size.toLong())).entry)
        val upstream = FakeHttpDataSource(bytes, readFailure = IOException("upstream failure"))
        val source = dataSource(store, upstream)
        source.open(DataSpec.Builder().setUri(uri).setPosition(entry.boundaryBytes - 8L).build())

        val cached = ByteArray(8)
        assertEquals(8, source.read(cached, 0, cached.size))
        var threw = false
        try {
            source.read(ByteArray(8), 0, 8)
        } catch (_: IOException) {
            threw = true
        } finally {
            source.close()
            deleteRecursively(root)
        }

        assertTrue(threw)
        assertEquals(entry.boundaryBytes, upstream.openedSpecs.single().position)
    }

    @Test
    fun `finite request starting inside cache stitches exact remainder without duplicate bytes`() {
        val root = temporaryDirectory()
        val store = FrontRegionCacheStore(root)
        val bytes = mp4Bytes()
        populate(store, bytes)
        val entry = requireNotNull(store.lookup(identity(bytes.size.toLong())).entry)
        val upstream = FakeHttpDataSource(bytes)
        val source = dataSource(store, upstream)
        val position = entry.boundaryBytes - 8L
        val length = 16L

        val read = readAll(
            source,
            DataSpec.Builder().setUri(uri).setPosition(position).setLength(length).build(),
        )
        source.close()

        assertArrayEquals(bytes.copyOfRange(position.toInt(), (position + length).toInt()), read)
        assertEquals(1, upstream.openCount)
        assertEquals(entry.boundaryBytes, upstream.openedSpecs.single().position)
        assertEquals(8L, upstream.openedSpecs.single().length)
        deleteRecursively(root)
    }

    @Test
    fun `exact cache boundary and positions beyond it remain upstream requests`() {
        val root = temporaryDirectory()
        val store = FrontRegionCacheStore(root)
        val bytes = mp4Bytes()
        populate(store, bytes)
        val entry = requireNotNull(store.lookup(identity(bytes.size.toLong())).entry)

        listOf(entry.boundaryBytes, entry.boundaryBytes + 10L).forEach { position ->
            val upstream = FakeHttpDataSource(bytes)
            val source = dataSource(store, upstream)
            readAll(
                source,
                DataSpec.Builder().setUri(uri).setPosition(position).setLength(8L).build(),
            )
            source.close()

            assertEquals(1, upstream.openCount)
            assertEquals(position, upstream.openedSpecs.single().position)
        }
        deleteRecursively(root)
    }

    @Test
    fun `changed resource revision does not reuse the old front cache`() {
        val root = temporaryDirectory()
        val store = FrontRegionCacheStore(root)
        val bytes = mp4Bytes()
        populate(store, bytes)

        val changed = identity(bytes.size.toLong()).copy(resourceUpdatedAt = 99L)
        val lookup = store.lookup(changed)

        assertEquals(FrontRegionCacheLookupResult.STALE, lookup.result)
        assertEquals(0, root.listFiles()?.count { it.name.endsWith(".meta") } ?: 0)

        val upstream = FakeHttpDataSource(bytes)
        val source = dataSource(store, upstream, changed)
        assertArrayEquals(bytes, readAll(source, DataSpec(uri)))
        source.close()
        assertEquals(1, upstream.openCount)
        deleteRecursively(root)
    }

    @Test
    fun `truncated cache fails open and interrupted population is not valid`() {
        val root = temporaryDirectory()
        val store = FrontRegionCacheStore(root)
        val bytes = mp4Bytes()
        populate(store, bytes)
        val entry = requireNotNull(store.lookup(identity(bytes.size.toLong())).entry)
        java.io.RandomAccessFile(entry.file, "rw").use { it.setLength(entry.boundaryBytes - 1L) }
        assertEquals(FrontRegionCacheLookupResult.CORRUPT, store.lookup(identity(bytes.size.toLong())).result)

        val population = requireNotNull(store.beginPopulation(identity(bytes.size.toLong())))
        population.write(bytes, 0, 8)
        population.abort()
        assertEquals(FrontRegionCacheLookupResult.MISS, store.lookup(identity(bytes.size.toLong())).result)
        deleteRecursively(root)
    }

    @Test
    fun `corrupt cache data source fails open to one upstream request`() {
        val root = temporaryDirectory()
        val store = FrontRegionCacheStore(root)
        val bytes = mp4Bytes()
        populate(store, bytes)
        val entry = requireNotNull(store.lookup(identity(bytes.size.toLong())).entry)
        java.io.RandomAccessFile(entry.file, "rw").use { it.setLength(entry.boundaryBytes - 1L) }
        val upstream = FakeHttpDataSource(bytes)
        val source = dataSource(store, upstream)

        assertArrayEquals(bytes, readAll(source, DataSpec(uri)))
        source.close()

        assertEquals(1, upstream.openCount)
        deleteRecursively(root)
    }

    @Test
    fun `cache metadata contains no URL or credential`() {
        val root = temporaryDirectory()
        val secretUri = Uri.parse("https://plex.example/book.m4b?X-Plex-Token=secret-token")
        val store = FrontRegionCacheStore(root)
        val bytes = mp4Bytes()
        val identity = identity(bytes.size.toLong()).copy(resourceKey = secretUri.toString())
        populate(store, bytes, identity)
        val text = root.walkTopDown().filter { it.isFile }.joinToString("\n") { it.readText() }

        assertFalse(text.contains("secret-token"))
        assertFalse(text.contains("plex.example"))
        deleteRecursively(root)
    }

    @Test
    fun `non MP4 candidate bypasses cache and remains upstream-only`() {
        val root = temporaryDirectory()
        val store = FrontRegionCacheStore(root)
        val bytes = ByteArray(128) { it.toByte() }
        val upstream = FakeHttpDataSource(bytes)
        val source = dataSource(store, upstream, identity(bytes.size.toLong()).copy(container = "mp3"))

        assertArrayEquals(bytes, readAll(source, DataSpec(uri)))
        source.close()

        assertEquals(1, upstream.openCount)
        assertEquals(FrontRegionCacheLookupResult.MISS, store.lookup(identity(bytes.size.toLong())).result)
        deleteRecursively(root)
    }

    @Test
    fun `moov after mdat fails open without creating a cache`() {
        val root = temporaryDirectory()
        val store = FrontRegionCacheStore(root)
        val bytes = atom("ftyp", "M4B ".toByteArray()) +
            atom("mdat", ByteArray(128)) +
            atom("moov", atom("mvhd", ByteArray(4)))
        val upstream = FakeHttpDataSource(bytes)
        val source = dataSource(store, upstream, identity(bytes.size.toLong()))

        readAll(source, DataSpec(uri))
        source.close()

        assertEquals(1, upstream.openCount)
        assertEquals(FrontRegionCacheLookupResult.MISS, store.lookup(identity(bytes.size.toLong())).result)
        deleteRecursively(root)
    }

    @Test
    fun `completed entries are evicted by entry bound without touching unrelated files`() {
        val root = temporaryDirectory()
        val store = FrontRegionCacheStore(root, maxEntryBytes = 1_024L, maxTotalBytes = 1_024L, maxEntries = 1)
        val bytes = mp4Bytes()
        populate(store, bytes, identity(bytes.size.toLong()).copy(trackId = "track-1"))
        val unrelatedDownload = File(root.parentFile, "downloaded-audiobook.m4b").apply { writeText("keep") }
        populate(store, bytes, identity(bytes.size.toLong()).copy(trackId = "track-2"))

        assertEquals(
            FrontRegionCacheLookupResult.MISS,
            store.lookup(identity(bytes.size.toLong()).copy(trackId = "track-1")).result,
        )
        assertEquals(FrontRegionCacheLookupResult.HIT, store.lookup(identity(bytes.size.toLong()).copy(trackId = "track-2")).result)
        assertTrue(unrelatedDownload.exists())
        unrelatedDownload.delete()
        deleteRecursively(root)
    }

    private fun populate(
        store: FrontRegionCacheStore,
        bytes: ByteArray,
        cacheIdentity: FrontRegionCacheIdentity = identity(bytes.size.toLong()),
    ) {
        val upstream = FakeHttpDataSource(bytes)
        val source = dataSource(store, upstream, cacheIdentity)
        readAll(source, DataSpec(uri))
        source.close()
    }

    private fun dataSource(
        store: FrontRegionCacheStore,
        upstream: FakeHttpDataSource,
        cacheIdentity: FrontRegionCacheIdentity = identity(upstream.bytes.size.toLong()),
        diagnostics: (String, String?) -> Unit = { _, _ -> },
    ) = FrontRegionCacheDataSource(
        upstream = upstream,
        cacheStore = store,
        identityProvider = { cacheIdentity },
        diagnostics = diagnostics,
    )

    private fun identity(size: Long) =
        FrontRegionCacheIdentity(
            accountId = "account-1",
            serverId = "server-1",
            libraryId = "library-1",
            trackId = "track-42",
            mediaItemId = "media-42",
            resourceKey = "/library/parts/42/book.m4b",
            resourceSize = size,
            resourceUpdatedAt = 7L,
            durationMs = 21_000L,
            container = "m4b",
        )

    private fun readAll(source: HttpDataSource, spec: DataSpec): ByteArray {
        source.open(spec)
        return readAllAfterOpen(source)
    }

    private fun readAllAfterOpen(source: HttpDataSource): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(257)
        while (true) {
            val count = source.read(buffer, 0, buffer.size)
            if (count == C.RESULT_END_OF_INPUT) break
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun mp4Bytes(): ByteArray =
        atom("ftyp", "M4B ".toByteArray()) +
            atom("moov", atom("mvhd", ByteArray(4))) +
            atom("mdat", ByteArray(256) { (it and 0x7F).toByte() })

    private fun atom(type: String, payload: ByteArray): ByteArray =
        ByteBuffer.allocate(8 + payload.size).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(8 + payload.size)
            put(type.toByteArray(Charsets.ISO_8859_1))
            put(payload)
        }.array()

    private fun temporaryDirectory(): File =
        File.createTempFile("chronicle-front-cache", "dir").also {
            check(it.delete())
            check(it.mkdirs())
        }

    private fun deleteRecursively(file: File) {
        file.walkBottomUp().forEach(File::delete)
    }

    private class FakeHttpDataSource(
        val bytes: ByteArray,
        private val throwOnOpen: Boolean = false,
        private val readFailure: IOException? = null,
    ) : HttpDataSource {
        val openedSpecs = mutableListOf<DataSpec>()
        var openCount = 0
        private var position = 0
        private var end = bytes.size
        private var uri: Uri? = null

        override fun open(dataSpec: DataSpec): Long {
            if (throwOnOpen) throw IOException("unexpected upstream open")
            openedSpecs += dataSpec
            openCount += 1
            uri = dataSpec.uri
            position = dataSpec.position.toInt()
            end = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
                bytes.size
            } else {
                minOf(bytes.size, position + dataSpec.length.toInt())
            }
            return (end - position).toLong()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            readFailure?.let { throw it }
            if (position >= end) return C.RESULT_END_OF_INPUT
            val count = minOf(length, end - position)
            bytes.copyInto(buffer, offset, position, position + count)
            position += count
            return count
        }

        override fun getUri(): Uri? = uri

        override fun getResponseHeaders(): Map<String, List<String>> = emptyMap()

        override fun getResponseCode(): Int = 206

        override fun addTransferListener(transferListener: TransferListener) = Unit

        override fun setRequestProperty(name: String, value: String) = Unit

        override fun clearRequestProperty(name: String) = Unit

        override fun clearAllRequestProperties() = Unit

        override fun close() = Unit
    }
}
