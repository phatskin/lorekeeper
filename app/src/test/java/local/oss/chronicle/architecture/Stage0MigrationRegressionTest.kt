package local.oss.chronicle.architecture

import android.support.v4.media.session.PlaybackStateCompat
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import local.oss.chronicle.data.local.PrefsRepo
import local.oss.chronicle.data.model.Audiobook
import local.oss.chronicle.data.model.MediaItemTrack
import local.oss.chronicle.data.sources.plex.PlexMediaSource
import local.oss.chronicle.features.player.PlaybackInputDecision
import local.oss.chronicle.features.player.PlaybackInputPolicy
import local.oss.chronicle.features.player.PlaybackSource
import local.oss.chronicle.features.player.PlaybackSourcePlanner
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Stage 0 characterization tests for the contracts that must survive later migration stages.
 * These tests intentionally exercise existing implementations through the new contract seams.
 */
class Stage0MigrationRegressionTest {
    private lateinit var cacheDir: File
    private lateinit var planner: PlaybackSourcePlanner

    @Before
    fun setUp() {
        cacheDir = Files.createTempDirectory("chronicle-stage0-regression").toFile()
        val prefsRepo = mockk<PrefsRepo>()
        every { prefsRepo.cachedMediaDir } returns cacheDir
        planner = PlaybackSourcePlanner(prefsRepo)
        MigrationBaselineCounters.reset()
    }

    @After
    fun tearDown() {
        cacheDir.deleteRecursively()
        MigrationBaselineCounters.reset()
    }

    @Test
    fun `offline downloaded playback selects local`() = runTest {
        val track = track("plex:offline-local", cached = true)
        writeFile(track)

        val plan =
            planner.completePlan(
                1L,
                "plex:book",
                planner.planLocalSources(listOf(track)),
                false,
            ) {
                error("offline local playback must not resolve remote")
            }

        assertTrue(plan.entries.single().source is PlaybackSource.LocalFile)
    }

    @Test
    fun `online downloaded playback remains local`() = runTest {
        val track = track("plex:online-local", cached = true)
        writeFile(track)

        val plan =
            planner.completePlan(
                2L,
                "plex:book",
                planner.planLocalSources(listOf(track)),
                true,
            ) {
                error("valid local playback must not resolve remote")
            }

        assertTrue(plan.isAllLocal)
    }

    @Test
    fun `missing local offline is unavailable`() = runTest {
        val track = track("plex:missing-offline", cached = false)
        val plan =
            planner.completePlan(
                3L,
                "plex:book",
                planner.planLocalSources(listOf(track)),
                false,
            ) {
                error("offline missing media must not resolve remote")
            }

        assertTrue(plan.entries.single().source is PlaybackSource.UnavailableOffline)
    }

    @Test
    fun `missing local online is remote`() = runTest {
        val track = track("plex:missing-online", cached = false)
        val plan =
            planner.completePlan(
                4L,
                "plex:book",
                planner.planLocalSources(listOf(track)),
                true,
            ) {
                "https://example.invalid/audio"
            }

        assertTrue(plan.entries.single().source is PlaybackSource.RemoteUrl)
    }

    @Test
    fun `mixed queue keeps local and resolves only missing tracks`() = runTest {
        val local = track("plex:mixed-local", cached = true)
        val remote = track("plex:mixed-remote", cached = false)
        writeFile(local)
        val resolved = mutableListOf<String>()

        val plan =
            planner.completePlan(
                5L,
                "plex:book",
                planner.planLocalSources(listOf(local, remote)),
                true,
            ) {
                resolved += it.id
                "https://example.invalid/${it.id}"
            }

        assertTrue(plan.isMixed)
        assertEquals(listOf(remote.id), resolved)
    }

    @Test
    fun `network transition cannot convert valid local source`() = runTest {
        val track = track("plex:network-transition", cached = true)
        writeFile(track)
        val localPlan = planner.planLocalSources(listOf(track))

        val online = planner.completePlan(6L, "plex:book", localPlan, true) { error("not remote") }
        val offline = planner.completePlan(7L, "plex:book", localPlan, false) { error("not remote") }

        assertEquals(online.entries.single().source, offline.entries.single().source)
    }

    @Test
    fun `Plex reconnect cannot block local source planning`() = runTest {
        val track = track("plex:plex-reconnect", cached = true)
        writeFile(track)
        var remoteCalls = 0

        val plan =
            planner.completePlan(
                8L,
                "plex:book",
                planner.planLocalSources(listOf(track)),
                true,
            ) {
                remoteCalls++
                "https://example.invalid/audio"
            }

        assertTrue(plan.isAllLocal)
        assertEquals(0, remoteCalls)
    }

    @Test
    fun `durable logical state carries restored identity and position`() {
        val book =
            Audiobook(
                id = "plex:restored-book",
                libraryId = "plex:library:1",
                source = PlexMediaSource.MEDIA_SOURCE_ID_PLEX,
                title = "Restored",
            )
        val track =
            track("plex:restored-track", cached = true).copy(
                parentKey = book.id,
                progress = 2_500L,
            )
        val state =
            local.oss.chronicle.features.player.PlaybackState.fromAudiobook(
                book,
                listOf(track),
                emptyList(),
                0,
                2_500L,
            )

        assertEquals(book.id, state.audiobook?.id)
        assertEquals(track.id, state.currentTrack?.id)
        assertEquals(2_500L, state.currentTrackPositionMs)
    }

    @Test
    fun `valid restored book id is playable`() {
        assertTrue(PlaybackInputPolicy.isPlayableMediaId("plex:restored-book"))
    }

    @Test
    fun `sentinel id is rejected`() {
        assertFalse(PlaybackInputPolicy.isPlayableMediaId("no-audiobook-found"))
        assertFalse(PlaybackInputPolicy.isPlayableMediaId(null))
    }

    @Test
    fun `remote play while controller connects is deferred`() {
        assertEquals(
            PlaybackInputDecision.DEFER,
            PlaybackInputPolicy.decide(false, PlaybackStateCompat.STATE_NONE, true),
        )
    }

    @Test
    fun `missing logical state blocks play instead of dispatching a sentinel`() {
        assertEquals(
            PlaybackInputDecision.BLOCK,
            PlaybackInputPolicy.decide(true, PlaybackStateCompat.STATE_NONE, false),
        )
    }

    @Test
    fun `stale Room downloaded flag is repaired from filesystem`() = runTest {
        val track = track("plex:stale-room", cached = true)
        val plan = planner.planLocalSources(listOf(track))

        assertFalse(plan.candidates.single().fileExists)
        assertEquals(false, plan.candidates.single().track.cached)
    }

    @Test
    fun `durable downloaded file reference is preferred by planner`() = runTest {
        val track = track("plex:durable-reference", cached = false)
        writeFile(track)
        val plan = planner.planLocalSources(listOf(track))

        assertTrue(plan.candidates.single().localFile != null)
        assertEquals(true, plan.candidates.single().track.cached)
    }

    @Test
    fun `architecture counters remain local and resettable`() {
        MigrationBaselineCounters.increment(MigrationBaselineCounters.Key.PLAYBACK_SOURCE_DECISIONS)
        assertEquals(1L, MigrationBaselineCounters.value(MigrationBaselineCounters.Key.PLAYBACK_SOURCE_DECISIONS))
        MigrationBaselineCounters.reset()
        assertEquals(0L, MigrationBaselineCounters.value(MigrationBaselineCounters.Key.PLAYBACK_SOURCE_DECISIONS))
    }

    @Test
    fun `contract seams are implemented by current local-first and state owners`() {
        val plannerContract: PlaybackSourcePlannerContract = planner
        assertTrue(plannerContract === planner)
        assertTrue(
            PlaybackStateStore::class.java.isAssignableFrom(
                local.oss.chronicle.features.player.PlaybackStateController::class.java,
            ),
        )
        assertTrue(
            DownloadedMediaLocatorContract::class.java.isAssignableFrom(
                local.oss.chronicle.data.sources.plex.DownloadedMediaLocator::class.java,
            ),
        )
    }

    private fun track(
        id: String,
        cached: Boolean,
    ) = MediaItemTrack(
            id = id,
            libraryId = "plex:library:1",
            media = "/library/metadata/${id.removePrefix("plex:")}.mp3",
            cached = cached,
        )

    private fun writeFile(track: MediaItemTrack) {
        File(cacheDir, track.getCachedFileName()).writeText("audio")
    }
}
