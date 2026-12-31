package local.oss.chronicle.data.sources.plex

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import local.oss.chronicle.data.local.PrefsRepo
import local.oss.chronicle.data.model.MediaItemTrack
import local.oss.chronicle.features.player.CacheReconciliation
import local.oss.chronicle.features.player.PlaybackSourcePlanner
import local.oss.chronicle.features.player.PlaybackSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.Executors

@RunWith(RobolectricTestRunner::class)
class DownloadedMediaLocatorTest {
    private lateinit var cacheDir: File
    private lateinit var prefsRepo: PrefsRepo
    private lateinit var referenceStore: DownloadedMediaReferenceStore
    private lateinit var locator: DownloadedMediaLocator
    private lateinit var planner: PlaybackSourcePlanner

    @Before
    fun setUp() {
        cacheDir = Files.createTempDirectory("chronicle-stage2c-media").toFile()
        prefsRepo = mockk()
        every { prefsRepo.cachedMediaDir } returns cacheDir
        val context = ApplicationProvider.getApplicationContext<Context>()
        referenceStore = DownloadedMediaReferenceStore(context.getSharedPreferences("stage2c-test", Context.MODE_PRIVATE))
        locator = DownloadedMediaLocator(prefsRepo, referenceStore, context)
        planner = PlaybackSourcePlanner(prefsRepo, locator)
    }

    @After
    fun tearDown() {
        cacheDir.deleteRecursively()
    }

    @Test
    fun `completed download persists actual local reference`() {
        val track = track("plex:125638", media = "file.m4b", size = 5L)
        val actualFile = File(cacheDir, "plex:125638.mp3").apply { writeText("audio") }

        assertTrue(locator.persistCompleted(track, actualFile))
        assertEquals(actualFile.absolutePath, referenceStore.get(track.id))
        assertEquals(actualFile, locator.locate(track).localFile)
        assertEquals(DownloadedMediaIntegrity.Status.VALID, locator.locate(track).integrityStatus)
    }

    @Test
    fun `full size zero prefix M4B is structurally invalid and remains non authoritative`() {
        val track = track("plex:125641", media = "file.m4b", size = 128L * 1024L)
        val corrupted = File(cacheDir, track.getCachedFileName()).apply {
            writeBytes(ByteArray(track.size.toInt()).also { it[it.lastIndex] = 1 })
        }
        referenceStore.put(track.id, corrupted.absolutePath)

        val inspection = locator.locate(track)

        assertEquals(DownloadedMediaIntegrity.Status.FORMAT_INVALID, inspection.integrityStatus)
        assertFalse(inspection.isValid)
        assertEquals(corrupted.absolutePath, referenceStore.get(track.id))
    }

    @Test
    fun `validated staging file is atomically promoted before reference persistence`() {
        val track = track("plex:125642", media = "file.m4b", size = 8L * 1024L)
        val staging = locator.stagingFor(track)
        staging.writeBytes(validMp4(track.size))

        assertTrue(locator.persistCompleted(track, staging))
        assertFalse(staging.exists())
        assertTrue(File(cacheDir, track.getCachedFileName()).isFile)
        assertEquals(File(cacheDir, track.getCachedFileName()).absolutePath, referenceStore.get(track.id))
    }

    @Test
    fun `concurrent completion callbacks promote one staging file exactly once`() {
        val track = track("plex:125645", media = "file.m4b", size = 8L * 1024L)
        val staging = locator.stagingFor(track)
        staging.writeBytes(validMp4(track.size))
        val executor = Executors.newFixedThreadPool(2)

        try {
            val results = executor.invokeAll(
                listOf(
                    Callable { locator.persistCompleted(track, staging) },
                    Callable { locator.persistCompleted(track, staging) },
                ),
            ).map { it.get() }

            assertEquals(listOf(true, true), results.sorted())
            assertFalse(staging.exists())
            assertTrue(File(cacheDir, track.getCachedFileName()).isFile)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `staging MP3 structural verification is performed once across promotion`() {
        val bytes = syntheticMp3(frameCount = 12)
        val track = track("plex:125648", media = "file.mp3", size = bytes.size.toLong() + 70_666L)
        val staging = locator.stagingFor(track)
        staging.writeBytes(bytes)
        val evidence = DownloadedMediaIntegrity.TransferEvidence(
            completed = true,
            downloadedBytes = bytes.size.toLong(),
            totalBytes = bytes.size.toLong(),
        )

        mockkObject(Mp3StructureIntegrity)
        val executor = Executors.newFixedThreadPool(2)
        try {
            every { Mp3StructureIntegrity.isComplete(any()) } returns true

            val results = executor.invokeAll(
                listOf(
                    Callable { locator.persistCompleted(track, staging, evidence) },
                    Callable { locator.persistCompleted(track, staging, evidence) },
                ),
            ).map { it.get() }

            assertEquals(listOf(true, true), results.sorted())
            verify(exactly = 1) { Mp3StructureIntegrity.isComplete(any()) }
        } finally {
            executor.shutdownNow()
            unmockkObject(Mp3StructureIntegrity)
        }
    }

    @Test
    fun `same size MP3 modification invalidates persisted verification`() {
        val bytes = syntheticMp3(frameCount = 12)
        val track = track("plex:125649", media = "file.mp3", size = bytes.size.toLong() + 70_666L)
        val staging = locator.stagingFor(track)
        staging.writeBytes(bytes)
        val evidence = DownloadedMediaIntegrity.TransferEvidence(
            completed = true,
            downloadedBytes = bytes.size.toLong(),
            totalBytes = bytes.size.toLong(),
        )

        assertTrue(locator.persistCompleted(track, staging, evidence))
        val canonical = File(cacheDir, track.getCachedFileName())
        val verifiedModified = canonical.lastModified()
        val modified = bytes.copyOf().also { it[417] = 0 }
        canonical.writeBytes(modified)
        canonical.setLastModified(verifiedModified + 5_000L)

        assertEquals(
            DownloadedMediaIntegrity.Status.FORMAT_INVALID,
            DownloadedMediaIntegrity.inspect(
                canonical,
                track.size,
                formatHint = track.getCachedFileName(),
                forceStructuralScan = true,
            ).status,
        )
        val inspection = locator.locate(track)
        assertFalse(inspection.isValid)
        assertEquals(DownloadedMediaIntegrity.Status.FORMAT_INVALID, inspection.integrityStatus)
    }

    @Test
    fun `truncating MP3 invalidates persisted verification`() {
        val bytes = syntheticMp3(frameCount = 12)
        val track = track("plex:125650", media = "file.mp3", size = bytes.size.toLong() + 70_666L)
        val staging = locator.stagingFor(track)
        staging.writeBytes(bytes)
        val evidence = DownloadedMediaIntegrity.TransferEvidence(
            completed = true,
            downloadedBytes = bytes.size.toLong(),
            totalBytes = bytes.size.toLong(),
        )

        assertTrue(locator.persistCompleted(track, staging, evidence))
        val canonical = File(cacheDir, track.getCachedFileName())
        val verifiedModified = canonical.lastModified()
        canonical.writeBytes(bytes.copyOf(bytes.size / 2))
        canonical.setLastModified(verifiedModified + 5_000L)

        assertFalse(locator.locate(track).isValid)
    }

    @Test
    fun `cleanup after another callback promoted staging preserves canonical audio`() {
        val track = track("plex:125646", media = "file.m4b", size = 8L * 1024L)
        val staging = locator.stagingFor(track)
        staging.writeBytes(validMp4(track.size))

        assertTrue(locator.persistCompleted(track, staging))
        assertTrue(locator.deleteIncomplete(track, staging))
        assertTrue(File(cacheDir, track.getCachedFileName()).isFile)
        assertEquals(File(cacheDir, track.getCachedFileName()).absolutePath, referenceStore.get(track.id))
    }

    @Test
    fun `validated MP3 representation mismatch is promoted and survives lookup`() {
        val bytes = syntheticMp3(frameCount = 12)
        val track = track("plex:125644", media = "file.mp3", size = bytes.size.toLong() + 70_666L)
        val staging = locator.stagingFor(track)
        staging.writeBytes(bytes)

        assertTrue(
            locator.persistCompleted(
                track,
                staging,
                DownloadedMediaIntegrity.TransferEvidence(
                    completed = true,
                    downloadedBytes = bytes.size.toLong(),
                    totalBytes = bytes.size.toLong(),
                ),
            ),
        )
        assertEquals(bytes.size.toLong(), referenceStore.verifiedBytes(track.id))
        assertEquals(File(cacheDir, track.getCachedFileName()), locator.locate(track).localFile)
        assertEquals(DownloadedMediaIntegrity.Status.VALID, locator.locate(track).integrityStatus)
    }

    @Test
    fun `revalidating alternate representation preserves verified transport size`() {
        val bytes = syntheticMp3(frameCount = 12)
        val track = track("plex:125647", media = "file.mp3", size = bytes.size.toLong() + 70_666L)
        val staging = locator.stagingFor(track)
        staging.writeBytes(bytes)
        val evidence = DownloadedMediaIntegrity.TransferEvidence(
            completed = true,
            downloadedBytes = bytes.size.toLong(),
            totalBytes = bytes.size.toLong(),
        )

        assertTrue(locator.persistCompleted(track, staging, evidence))
        assertEquals(bytes.size.toLong(), referenceStore.verifiedBytes(track.id))

        val canonical = File(cacheDir, track.getCachedFileName())
        assertTrue(locator.persistCompleted(track, canonical))
        assertEquals(bytes.size.toLong(), referenceStore.verifiedBytes(track.id))

        val restartedLocator = DownloadedMediaLocator(prefsRepo, referenceStore, ApplicationProvider.getApplicationContext())
        assertEquals(DownloadedMediaIntegrity.Status.VALID, restartedLocator.locate(track).integrityStatus)
        assertEquals(canonical, restartedLocator.locate(track).localFile)
    }

    @Test
    fun `local verification discovers a valid Fetch staging file`() {
        val track = track("plex:125643", media = "file.m4b", size = 8L * 1024L)
        val staging = locator.stagingFor(track)
        staging.writeBytes(validMp4(track.size))

        val inspection = locator.locate(track)

        assertEquals(staging.absolutePath, inspection.localFile?.absolutePath)
        assertEquals(CachedFileLocator.LookupMethod.STAGING, inspection.lookupMethod)
        assertEquals(DownloadedMediaIntegrity.Status.VALID, inspection.integrityStatus)
    }

    @Test
    fun `known expected size rejects partial authoritative media`() {
        val track = track("plex:125636", media = "file.m4b", size = 10L)
        val partial = File(cacheDir, "plex:125636.m4b").apply { writeBytes(ByteArray(5)) }
        referenceStore.put(track.id, partial.absolutePath)

        val inspection = locator.locate(track)

        assertEquals(DownloadedMediaIntegrity.Status.PARTIAL, inspection.integrityStatus)
        assertFalse(inspection.isValid)
        assertEquals(null, inspection.localFile)
        assertEquals(partial.absolutePath, referenceStore.get(track.id))
    }

    @Test
    fun `missing authoritative reference falls back to remote online`() = runTest {
        val track = track("plex:125639", cached = true)
        referenceStore.put(track.id, File(cacheDir, "missing.m4b").absolutePath)

        val localPlan = planner.planLocalSources(listOf(track), track.id)
        var remoteCalls = 0
        val plan = planner.completePlan(
            requestId = 125639L,
            bookId = "plex:125635",
            localPlan = localPlan,
            networkAvailable = true,
        ) {
            remoteCalls++
            "https://plex.invalid/must-not-be-used"
        }

        assertTrue(localPlan.candidates.single().authoritativeInvalid)
        assertTrue(plan.entries.single().source is PlaybackSource.RemoteUrl)
        assertEquals(1, remoteCalls)
    }

    @Test
    fun `completion refuses a file larger than expected`() {
        val track = track("plex:125637", size = 4L)
        val oversized = File(cacheDir, "oversized.m4b").apply { writeBytes(ByteArray(5)) }

        assertFalse(locator.persistCompleted(track, oversized))
        assertEquals(null, referenceStore.get(track.id))
    }

    @Test
    fun `cached false with authoritative file repairs state and plans local`() = runTest {
        val track = track("plex:1", cached = false)
        val actualFile = File(cacheDir, "downloaded-track.bin").apply { writeText("audio") }
        locator.persistCompleted(track, actualFile)

        val plan = planner.planLocalSources(listOf(track))

        assertNotNull(plan.candidates.single().localFile)
        assertEquals(CacheReconciliation(track.id, true), plan.cacheReconciliations.single())
        assertTrue(plan.candidates.single().track.cached)
    }

    @Test
    fun `cached true with missing reference validates fallback instead of trusting DB`() = runTest {
        val track = track("plex:2", cached = true, media = "file.m4b")
        val legacyFile = File(ApplicationProvider.getApplicationContext<Context>().getExternalFilesDir(null)!!, "${track.id}.mp3")
            .apply { writeText("audio") }
        try {
            referenceStore.put(track.id, File(cacheDir, "missing.m4b").absolutePath)
            val plan = planner.planLocalSources(listOf(track))

            assertEquals(legacyFile.absolutePath, plan.candidates.single().localFile?.absolutePath)
            assertTrue(plan.candidates.single().track.cached)
            assertTrue(plan.cacheReconciliations.isEmpty())
        } finally {
            legacyFile.delete()
        }
    }

    @Test
    fun `metadata extension change preserves existing download`() {
        val track = track("plex:3", media = "file.mp3")
        val downloaded = File(cacheDir, track.getCachedFileName()).apply { writeText("audio") }
        val refreshed = track.copy(media = "file.m4b", title = "Renamed chapter")

        locator.persistCompleted(track, downloaded)
        val inspection = locator.locate(refreshed)

        assertEquals(downloaded, inspection.localFile)
        assertEquals(CachedFileLocator.LookupMethod.AUTHORITATIVE, inspection.lookupMethod)
    }

    @Test
    fun `title change does not lose track identity`() {
        val track = track("plex:4", title = "Original")
        val downloaded = File(cacheDir, track.getCachedFileName()).apply { writeText("audio") }
        locator.persistCompleted(track, downloaded)

        val renamed = track.copy(title = "New title")

        assertEquals(downloaded, locator.locate(renamed).localFile)
    }

    @Test
    fun `legacy discovery repairs authoritative reference`() {
        val track = track("plex:5", media = "file.m4b")
        val legacyFile = File(ApplicationProvider.getApplicationContext<Context>().getExternalFilesDir(null)!!, "${track.id}.mp3")
            .apply { writeText("audio") }
        try {
            val inspection = locator.locate(track)

            assertEquals(legacyFile, inspection.localFile)
            assertEquals(legacyFile.absolutePath, referenceStore.get(track.id))
            assertEquals(CachedFileLocator.LookupMethod.LEGACY, inspection.lookupMethod)
        } finally {
            referenceStore.remove(track.id)
            legacyFile.delete()
        }
    }

    @Test
    fun `re-download updates reference to the replacement file`() {
        val track = track("plex:6")
        val oldFile = File(cacheDir, "old.mp3").apply { writeText("old") }
        val newFile = File(cacheDir, "new.mp3").apply { writeText("new") }

        locator.persistCompleted(track, oldFile)
        locator.persistCompleted(track, newFile)

        assertEquals(newFile, locator.locate(track).localFile)
    }

    @Test
    fun `delete uses resolved authoritative reference and clears it`() {
        val track = track("plex:7")
        val downloaded = File(cacheDir, "actual-name.m4b").apply { writeText("audio") }
        locator.persistCompleted(track, downloaded)

        assertTrue(locator.delete(track))
        assertTrue(!downloaded.exists())
        assertEquals(null, referenceStore.get(track.id))
    }

    @Test
    fun `cancel cleanup removes only an invalid partial file`() {
        val track = track("plex:8", size = 10L)
        val partial = File(cacheDir, track.getCachedFileName()).apply { writeBytes(ByteArray(5)) }

        assertTrue(locator.deleteIncomplete(track, partial))
        assertFalse(partial.exists())
    }

    @Test
    fun `cancel cleanup preserves an authoritative completed file`() {
        val track = track("plex:9", size = 5L)
        val completed = File(cacheDir, track.getCachedFileName()).apply { writeText("audio") }
        assertTrue(locator.persistCompleted(track, completed))

        assertTrue(locator.deleteIncomplete(track, completed))
        assertTrue(completed.exists())
        assertEquals(completed.absolutePath, referenceStore.get(track.id))
    }

    private fun track(
        id: String,
        cached: Boolean = false,
        media: String = "file.mp3",
        title: String = "Track",
        size: Long = 0L,
    ) =
        MediaItemTrack(
            id = id,
            title = title,
            libraryId = "plex:library:1",
            parentKey = "plex:book:1",
            media = "/library/parts/$media",
            cached = cached,
            size = size,
        )

    private fun validMp4(size: Long): ByteArray {
        val bytes = ByteArray(size.toInt())
        bytes[3] = 24
        bytes[4] = 'f'.code.toByte()
        bytes[5] = 't'.code.toByte()
        bytes[6] = 'y'.code.toByte()
        bytes[7] = 'p'.code.toByte()
        bytes[8] = 'M'.code.toByte()
        bytes[9] = '4'.code.toByte()
        bytes[10] = 'B'.code.toByte()
        bytes[11] = ' '.code.toByte()
        return bytes
    }

    private fun syntheticMp3(frameCount: Int): ByteArray {
        val frameLength = 417
        val bytes = ByteArray(frameCount * frameLength)
        repeat(frameCount) { index ->
            val offset = index * frameLength
            val header = 0xfffb9000.toInt()
            bytes[offset] = (header ushr 24).toByte()
            bytes[offset + 1] = (header ushr 16).toByte()
            bytes[offset + 2] = (header ushr 8).toByte()
            bytes[offset + 3] = header.toByte()
        }
        return bytes
    }

}
