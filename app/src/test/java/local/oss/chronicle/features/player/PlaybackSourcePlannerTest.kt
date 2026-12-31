package local.oss.chronicle.features.player

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import local.oss.chronicle.data.local.PrefsRepo
import local.oss.chronicle.data.model.MediaItemTrack
import local.oss.chronicle.data.sources.plex.PlexProgressReporter
import local.oss.chronicle.data.sources.plex.CachedFileLocator
import local.oss.chronicle.data.sources.plex.DownloadedMediaLocator
import local.oss.chronicle.data.sources.plex.DownloadedMediaIntegrity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PlaybackSourcePlannerTest {
    private lateinit var cacheDir: File
    private lateinit var prefsRepo: PrefsRepo
    private lateinit var planner: PlaybackSourcePlanner

    @Before
    fun setUp() {
        cacheDir = Files.createTempDirectory("chronicle-playback-source-test").toFile()
        prefsRepo = mockk()
        every { prefsRepo.cachedMediaDir } returns cacheDir
        planner = PlaybackSourcePlanner(prefsRepo)
    }

    @After
    fun tearDown() {
        cacheDir.deleteRecursively()
    }

    @Test
    fun `valid local file wins without invoking remote resolution`() =
        runTest {
            val track = track("plex:1", cached = true)
            writeLocalFile(track)
            val localPlan = planner.planLocalSources(listOf(track))
            var remoteCalls = 0

            val plan =
                planner.completePlan(
                    requestId = 1L,
                    bookId = "plex:book",
                    localPlan = localPlan,
                ) {
                    remoteCalls++
                    "https://plex.invalid/remote"
                }

            assertTrue(plan.entries.single().source is PlaybackSource.LocalFile)
            assertEquals(0, remoteCalls)
            assertTrue(plan.isAllLocal)
        }

    @Test
    fun `stale true cache flag is not planned as a local file`() =
        runTest {
            val track = track("plex:2", cached = true)
            val localPlan = planner.planLocalSources(listOf(track))

            val plan =
                planner.completePlan(
                    requestId = 2L,
                    bookId = "plex:book",
                    localPlan = localPlan,
                ) {
                    "https://plex.invalid/remote"
                }

            assertFalse(plan.entries.single().source is PlaybackSource.LocalFile)
            assertEquals(CacheReconciliation(track.id, false), localPlan.cacheReconciliations.single())
        }

    @Test
    fun `file on disk repairs false cache flag and remains local`() =
        runTest {
            val track = track("plex:3", cached = false)
            writeLocalFile(track)
            val localPlan = planner.planLocalSources(listOf(track))
            val plan =
                planner.completePlan(
                    requestId = 3L,
                    bookId = "plex:book",
                    localPlan = localPlan,
                ) { error("remote must not be called") }

            assertTrue(plan.entries.single().source is PlaybackSource.LocalFile)
            assertEquals(CacheReconciliation(track.id, true), localPlan.cacheReconciliations.single())
            assertTrue(localPlan.tracks.single().cached)
        }

    @Test
    fun `filesystem identity survives a metadata extension change`() =
        runTest {
            val track = track("plex:31", cached = false)
            File(cacheDir, "${track.id}.mp3").writeText("audio")
            val refreshedMetadata = track.copy(media = "/library/parts/31/file.m4b")

            val localPlan = planner.planLocalSources(listOf(refreshedMetadata))
            val plan =
                planner.completePlan(
                    requestId = 31L,
                    bookId = "plex:book",
                    localPlan = localPlan,
                ) { error("remote must not be called") }

            assertTrue(plan.entries.single().source is PlaybackSource.LocalFile)
            assertTrue(localPlan.tracks.single().cached)
            assertEquals(CacheReconciliation(track.id, true), localPlan.cacheReconciliations.single())
        }

    @Test
    fun `direct-play metadata does not require decision negotiation`() {
        assertTrue(track("plex:32", cached = false).isDirectPlaybackCompatible())
        assertTrue(track("plex:33", cached = false).copy(media = "/library/parts/33/file.m4b").isDirectPlaybackCompatible())
        assertFalse(track("plex:34", cached = false).copy(media = "/library/parts/34/file.wma").isDirectPlaybackCompatible())
    }

    @Test
    fun `fully local queue has no remote calls and is classified all local`() =
        runTest {
            val tracks = listOf(track("plex:4", false), track("plex:5", true))
            tracks.forEach(::writeLocalFile)
            val localPlan = planner.planLocalSources(tracks)
            var remoteCalls = 0

            val plan =
                planner.completePlan(
                    requestId = 4L,
                    bookId = "plex:book",
                    localPlan = localPlan,
                ) {
                    remoteCalls++
                    error("remote must not be called")
                }

            assertTrue(plan.isAllLocal)
            assertEquals(2, plan.localCount)
            assertEquals(0, remoteCalls)
        }

    @Test
    fun `preferred restored track is inspected without scanning unrelated uncached queue tracks`() =
        runTest {
            val preferred = track("plex:40", cached = false)
            val unrelated = track("plex:41", cached = false)
            writeLocalFile(preferred)
            val locator = mockk<DownloadedMediaLocator>()
            every { locator.referencedTrackIds() } returns emptySet()
            every { locator.locate(preferred) } returns CachedFileLocator.inspect(cacheDir, preferred)
            val targetedPlanner = PlaybackSourcePlanner(prefsRepo, locator)

            val plan = targetedPlanner.planLocalSources(listOf(preferred, unrelated), preferred.id)

            assertTrue(plan.candidates.first().localFile != null)
            assertEquals(null, plan.candidates.last().localFile)
            verify(exactly = 1) { locator.locate(preferred) }
            verify(exactly = 0) { locator.locate(unrelated) }
        }

    @Test
    fun `known-good physical fixture remains local while offline`() =
        runTest {
            val fixture = track("plex:125640", cached = false)
            writeLocalFile(fixture)

            val localPlan = planner.planLocalSources(listOf(fixture), fixture.id)
            val plan =
                planner.completePlan(
                    requestId = 125640L,
                    bookId = "plex:125637",
                    localPlan = localPlan,
                ) { error("offline local fixture must not resolve Plex") }

            assertTrue(plan.entries.single().source is PlaybackSource.LocalFile)
        }

    @Test
    fun `missing local file while offline is explicitly unavailable and does not resolve remote`() =
        runTest {
            val track = track("plex:125638", cached = false)
            val localPlan = planner.planLocalSources(listOf(track), track.id)
            var remoteCalls = 0

            val plan =
                planner.completePlan(
                    requestId = 125638L,
                    bookId = "plex:125637",
                    localPlan = localPlan,
                    networkAvailable = false,
                ) {
                    remoteCalls++
                    "https://plex.invalid/should-not-be-called"
                }

            assertTrue(plan.entries.single().source is PlaybackSource.UnavailableOffline)
            assertEquals(0, remoteCalls)
            assertEquals(1, plan.unavailableOfflineCount)
            assertFalse(plan.isAllLocal)
        }

    @Test
    fun `partial local file falls back to remote while online`() =
        runTest {
            val track = track("plex:125636", cached = true, size = 10L)
            val partialFile = File(cacheDir, track.getCachedFileName()).apply { writeBytes(ByteArray(5)) }
            val localPlan = planner.planLocalSources(listOf(track), track.id)
            var remoteCalls = 0

            val plan =
                planner.completePlan(
                    requestId = 125636L,
                    bookId = "plex:125635",
                    localPlan = localPlan,
                    networkAvailable = true,
                ) {
                    remoteCalls++
                    "https://plex.invalid/${track.id}"
                }

            assertEquals(DownloadedMediaIntegrity.Status.PARTIAL, localPlan.candidates.single().integrity)
            assertTrue(plan.entries.single().source is PlaybackSource.RemoteUrl)
            assertEquals(1, remoteCalls)
            assertEquals(1, plan.remoteCount)
            assertEquals(5L, partialFile.length())
        }

    @Test
    fun `full size zero prefix local file falls back to remote while online`() =
        runTest {
            val expected = 128L * 1024L
            val track = track("plex:125643", cached = true, size = expected)
            File(cacheDir, track.getCachedFileName()).writeBytes(
                ByteArray(expected.toInt()).also { it[it.lastIndex] = 1 },
            )
            val localPlan = planner.planLocalSources(listOf(track), track.id)
            var remoteCalls = 0

            val plan = planner.completePlan(
                requestId = 125643L,
                bookId = "plex:125635",
                localPlan = localPlan,
                networkAvailable = true,
            ) {
                remoteCalls++
                "https://plex.invalid/${track.id}"
            }

            assertEquals(
                local.oss.chronicle.data.sources.plex.DownloadedMediaIntegrity.Status.FORMAT_INVALID,
                localPlan.candidates.single().integrity,
            )
            assertTrue(plan.entries.single().source is PlaybackSource.RemoteUrl)
            assertEquals(1, remoteCalls)
        }

    @Test
    fun `full size zero prefix local file is unavailable offline`() =
        runTest {
            val expected = 128L * 1024L
            val track = track("plex:125644", cached = true, size = expected)
            File(cacheDir, track.getCachedFileName()).writeBytes(
                ByteArray(expected.toInt()).also { it[it.lastIndex] = 1 },
            )
            val localPlan = planner.planLocalSources(listOf(track), track.id)

            val plan = planner.completePlan(
                requestId = 125644L,
                bookId = "plex:125635",
                localPlan = localPlan,
                networkAvailable = false,
            ) { error("invalid local media must not resolve remote while offline") }

            assertTrue(plan.entries.single().source is PlaybackSource.UnavailableOffline)
        }

    @Test
    fun `partial local file is unavailable offline without opening the partial file`() =
        runTest {
            val track = track("plex:125637", cached = false, size = 10L)
            val partialFile = File(cacheDir, track.getCachedFileName()).apply { writeBytes(ByteArray(5)) }
            val localPlan = planner.planLocalSources(listOf(track), track.id)
            var remoteCalls = 0

            val plan =
                planner.completePlan(
                    requestId = 125637L,
                    bookId = "plex:125635",
                    localPlan = localPlan,
                    networkAvailable = false,
                ) {
                    remoteCalls++
                    "https://plex.invalid/${track.id}"
                }

            assertTrue(plan.entries.single().source is PlaybackSource.UnavailableOffline)
            assertEquals(0, remoteCalls)
            assertEquals(5L, partialFile.length())
        }

    @Test
    fun `interrupted partial file also falls back to remote while online`() =
        runTest {
            val track = track("plex:125638", cached = false, size = 10L)
            File(cacheDir, track.getCachedFileName()).writeBytes(ByteArray(5))
            val localPlan = planner.planLocalSources(listOf(track), track.id)

            val plan =
                planner.completePlan(
                    requestId = 125638L,
                    bookId = "plex:125635",
                    localPlan = localPlan,
                    networkAvailable = true,
                ) {
                    "https://plex.invalid/${track.id}"
                }

            assertTrue(plan.entries.single().source is PlaybackSource.RemoteUrl)
            assertFalse(plan.entries.single().source is PlaybackSource.LocalFile)
        }

    @Test
    fun `mixed queue resolves only tracks without local files`() =
        runTest {
            val local = track("plex:6", true)
            val remote = track("plex:7", false)
            writeLocalFile(local)
            val localPlan = planner.planLocalSources(listOf(local, remote))
            val remoteIds = mutableListOf<String>()

            val plan =
                planner.completePlan(
                    requestId = 5L,
                    bookId = "plex:book",
                    localPlan = localPlan,
                ) { track ->
                    remoteIds += track.id
                    "https://plex.invalid/${track.id}"
                }

            assertTrue(plan.isMixed)
            assertEquals(listOf(remote.id), remoteIds)
            assertTrue(plan.entries.first().source is PlaybackSource.LocalFile)
            assertTrue(plan.entries.last().source is PlaybackSource.RemoteUrl)
        }

    @Test
    fun `background Plex maintenance does not block local playback`() =
        runTest {
            val track = track("plex:8", cached = true)
            writeLocalFile(track)
            val onlinePlan =
                planner.completePlan(
                    requestId = 6L,
                    bookId = "plex:book",
                    localPlan = planner.planLocalSources(listOf(track)),
                ) { error("remote must not be called") }
            val offlinePlan =
                planner.completePlan(
                    requestId = 7L,
                    bookId = "plex:book",
                    localPlan = planner.planLocalSources(listOf(track)),
                ) { error("remote must not be called") }

            assertEquals(onlinePlan.entries.single().source, offlinePlan.entries.single().source)
        }

    @Test
    fun `plex session timeout is isolated from caller and safely cancelled`() =
        runTest {
            val reporter = mockk<PlexProgressReporter>()
            coEvery { reporter.startMediaSession(any(), any()) } coAnswers {
                kotlinx.coroutines.awaitCancellation()
            }
            val starter = PlexPlaybackSessionStarter(reporter, this)

            starter.start(8L, "plex:book", "plex:library:1")
            advanceTimeBy(PlexPlaybackSessionStarter.TIMEOUT_MILLIS + 1L)
            advanceUntilIdle()

            coVerify(exactly = 1) { reporter.startMediaSession("plex:book", "plex:library:1") }
        }

    private fun track(
        id: String,
        cached: Boolean,
        size: Long = 0L,
    ): MediaItemTrack {
        return MediaItemTrack(
            id = id,
            libraryId = "plex:library:1",
            media = "/library/metadata/${id.removePrefix("plex:")}.mp3",
            cached = cached,
            size = size,
        )
    }

    private fun writeLocalFile(track: MediaItemTrack) {
        File(cacheDir, track.getCachedFileName()).writeText("audio")
    }
}
