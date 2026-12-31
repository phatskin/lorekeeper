package local.oss.chronicle.features.player

import com.google.common.truth.Truth.assertThat
import java.nio.file.Files
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.After
import org.junit.Before
import org.junit.Test

class AudioStutterDiagnosticsTest {
    private lateinit var reportDirectory: java.io.File

    @Before
    fun setUp() {
        reportDirectory = Files.createTempDirectory("chronicle-stutter-test").toFile()
    }

    @After
    fun tearDown() {
        reportDirectory.deleteRecursively()
    }

    @Test
    fun `ring buffer is bounded and expires events outside history window`() {
        var now = 0L
        val ring = PlaybackDiagnosticRingBuffer(
            maxEvents = 3,
            historyWindowMs = 100L,
            elapsedNowMs = { now },
        )

        fun add(type: String) {
            ring.add(
                PlaybackDiagnosticEvent(
                    wallClockMs = now,
                    elapsedRealtimeMs = now,
                    type = type,
                    snapshot = PlaybackDiagnosticSnapshot(),
                ),
            )
        }

        add("first")
        now = 50L
        add("second")
        now = 100L
        add("third")
        now = 150L
        add("fourth")

        assertThat(ring.snapshot(now).map { it.type }).containsExactly("second", "third", "fourth").inOrder()
        now = 251L
        assertThat(ring.snapshot(now)).isEmpty()
    }

    @Test
    fun `incident preserves pre-event history and collects post-event events`() {
        var now = 1_000L
        val dispatcher = StandardTestDispatcher()
        val scope = TestScope(dispatcher)
        val ring = PlaybackDiagnosticRingBuffer(elapsedNowMs = { now })
        val store = AudioStutterDiagnosticsStore(reportDirectory)
        val recorder = AudioStutterDiagnostics(
            store = store,
            snapshotProvider = { PlaybackDiagnosticSnapshot(trackId = "plex:42", source = "LOCAL") },
            enabled = true,
            elapsedNowMs = { now },
            wallNowMs = { now + 10_000L },
            backgroundScope = scope,
            ringBuffer = ring,
        )

        recorder.record("PLAYBACK_STATE")
        now += 100L
        assertThat(recorder.markManualIncident()).isTrue()
        scope.runCurrent()
        assertThat(store.listReportFiles()).hasSize(1)

        now += 100L
        recorder.record("AUDIO_TRACK_UNDERRUN", detail = "bufferSize=10")
        now += AudioStutterDiagnostics.POST_EVENT_COLLECTION_MS
        scope.advanceTimeBy(AudioStutterDiagnostics.POST_EVENT_COLLECTION_MS)
        scope.runCurrent()

        val report = store.listReportFiles().single().readText()
        assertThat(report).contains("type=PLAYBACK_STATE")
        assertThat(report).contains("type=MANUAL_STUTTER_MARK")
        assertThat(report).contains("type=AUDIO_TRACK_UNDERRUN")
    }

    @Test
    fun `automatic incidents are deduplicated during short interval`() {
        var now = 5_000L
        val scope = TestScope(StandardTestDispatcher())
        val recorder = AudioStutterDiagnostics(
            store = AudioStutterDiagnosticsStore(reportDirectory),
            snapshotProvider = { PlaybackDiagnosticSnapshot() },
            enabled = true,
            elapsedNowMs = { now },
            wallNowMs = { now },
            backgroundScope = scope,
        )

        assertThat(recorder.captureAutomatic("AUDIO_TRACK_UNDERRUN")).isTrue()
        now += 1_000L
        assertThat(recorder.captureAutomatic("AUDIO_TRACK_UNDERRUN")).isFalse()
    }

    @Test
    fun `report retention is capped`() {
        val store = AudioStutterDiagnosticsStore(reportDirectory, maxReports = 2)
        repeat(3) { index ->
            store.save(
                AudioStutterIncidentReport(
                    id = "report-$index",
                    reason = "test",
                    markerWallClockMs = index.toLong(),
                    markerElapsedRealtimeMs = index.toLong(),
                    events = emptyList(),
                ),
            )
        }

        assertThat(store.listReportFiles()).hasSize(2)
    }

    @Test
    fun `report redacts URL-like identities and handles missing metadata`() {
        val store = AudioStutterDiagnosticsStore(reportDirectory)
        val recorder = AudioStutterDiagnostics(
            store = store,
            snapshotProvider = { error("metadata unavailable") },
            enabled = true,
            elapsedNowMs = { 100L },
            wallNowMs = { 200L },
        )

        recorder.record("MISSING_METADATA")
        recorder.record(
            type = "TEST",
            snapshot = PlaybackDiagnosticSnapshot(trackId = "https://host/library/plex:secret-token?X-Plex-Token=do-not-log"),
        )
        val report = AudioStutterIncidentReport(
            id = "redaction",
            reason = "test",
            markerWallClockMs = 0L,
            markerElapsedRealtimeMs = 0L,
            events = recorder.history(),
        ).asText()

        assertThat(report).contains("track=secret-token")
        assertThat(report).doesNotContain("X-Plex-Token")
        assertThat(report).doesNotContain("do-not-log")
    }

    @Test
    fun `closed recorder ignores later events`() {
        val recorder = AudioStutterDiagnostics(
            store = AudioStutterDiagnosticsStore(reportDirectory),
            snapshotProvider = { PlaybackDiagnosticSnapshot() },
            enabled = true,
            elapsedNowMs = { 100L },
            wallNowMs = { 200L },
        )

        recorder.close()
        recorder.record("AFTER_CLOSE")

        assertThat(recorder.history()).isEmpty()
    }
}
