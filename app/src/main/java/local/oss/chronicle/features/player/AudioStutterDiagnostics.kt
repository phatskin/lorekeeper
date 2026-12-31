package local.oss.chronicle.features.player

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import local.oss.chronicle.BuildConfig
import local.oss.chronicle.features.feedback.FeedbackDiagnosticsRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/** Immutable, low-cost player context attached to one diagnostic event. */
data class PlaybackDiagnosticSnapshot(
    val bookId: String? = null,
    val trackId: String? = null,
    val source: String = "UNKNOWN",
    val positionMs: Long? = null,
    val bufferedPositionMs: Long? = null,
    val durationMs: Long? = null,
    val playbackState: Int? = null,
    val isPlaying: Boolean? = null,
    val playWhenReady: Boolean? = null,
    val suppressionReason: Int? = null,
    val playbackSpeed: Float? = null,
    val mediaItemIndex: Int? = null,
)

data class PlaybackDiagnosticEvent(
    val wallClockMs: Long,
    val elapsedRealtimeMs: Long,
    val type: String,
    val snapshot: PlaybackDiagnosticSnapshot,
    val detail: String = "",
)

/** A bounded, thread-safe rolling history. It stores no media payload or URL data. */
class PlaybackDiagnosticRingBuffer(
    private val maxEvents: Int = DEFAULT_MAX_EVENTS,
    private val historyWindowMs: Long = DEFAULT_HISTORY_WINDOW_MS,
    private val elapsedNowMs: () -> Long = SystemClock::elapsedRealtime,
) {
    private val events = ArrayDeque<PlaybackDiagnosticEvent>()

    init {
        require(maxEvents > 0)
        require(historyWindowMs > 0L)
    }

    @Synchronized
    fun add(event: PlaybackDiagnosticEvent) {
        prune(event.elapsedRealtimeMs)
        events.addLast(event)
        while (events.size > maxEvents) events.removeFirst()
    }

    @Synchronized
    fun snapshot(nowMs: Long = elapsedNowMs()): List<PlaybackDiagnosticEvent> {
        prune(nowMs)
        return events.toList()
    }

    @Synchronized
    fun clear() = events.clear()

    @Synchronized
    fun size(nowMs: Long = elapsedNowMs()): Int {
        prune(nowMs)
        return events.size
    }

    private fun prune(nowMs: Long) {
        val oldestAllowed = nowMs - historyWindowMs
        while (events.firstOrNull()?.elapsedRealtimeMs?.let { it < oldestAllowed } == true) {
            events.removeFirst()
        }
    }

    companion object {
        const val DEFAULT_MAX_EVENTS = 512
        const val DEFAULT_HISTORY_WINDOW_MS = 60_000L
    }
}

data class AudioStutterIncidentReport(
    val id: String,
    val reason: String,
    val markerWallClockMs: Long,
    val markerElapsedRealtimeMs: Long,
    val events: List<PlaybackDiagnosticEvent>,
) {
    fun asText(): String = buildString {
        appendLine("Lorekeeper audio stutter diagnostic")
        appendLine("reportId=$id")
        appendLine("reason=$reason")
        appendLine("markerWallClockMs=$markerWallClockMs")
        appendLine("markerElapsedRealtimeMs=$markerElapsedRealtimeMs")
        appendLine("eventCount=${events.size}")
        events.forEach { event ->
            val snapshot = event.snapshot
            append("event")
            append(" wallClockMs=${event.wallClockMs}")
            append(" elapsedRealtimeMs=${event.elapsedRealtimeMs}")
            append(" type=${event.type}")
            append(" book=${safeIdentity(snapshot.bookId)}")
            append(" track=${safeIdentity(snapshot.trackId)}")
            append(" source=${snapshot.source}")
            append(" positionMs=${snapshot.positionMs ?: "unknown"}")
            append(" bufferedPositionMs=${snapshot.bufferedPositionMs ?: "unknown"}")
            append(" durationMs=${snapshot.durationMs ?: "unknown"}")
            append(" playbackState=${snapshot.playbackState ?: "unknown"}")
            append(" isPlaying=${snapshot.isPlaying ?: "unknown"}")
            append(" playWhenReady=${snapshot.playWhenReady ?: "unknown"}")
            append(" suppressionReason=${snapshot.suppressionReason ?: "unknown"}")
            append(" speed=${snapshot.playbackSpeed ?: "unknown"}")
            append(" mediaItemIndex=${snapshot.mediaItemIndex ?: "unknown"}")
            if (event.detail.isNotBlank()) append(" detail=${event.detail}")
            appendLine()
        }
    }

    companion object {
        fun safeIdentity(value: String?): String =
            value
                ?.substringBefore('?')
                ?.substringBefore('&')
                ?.substringAfterLast('/')
                ?.substringAfterLast(':')
                ?.replace(Regex("[^A-Za-z0-9_-]"), "_")
                ?.take(80)
                ?.ifEmpty { "unknown" }
                ?: "unknown"
    }
}

/** Persistent storage for bounded, user-shareable debug reports. */
class AudioStutterDiagnosticsStore(
    private val rootDirectory: File,
    private val maxReports: Int = DEFAULT_MAX_REPORTS,
) {
    init {
        require(maxReports > 0)
    }

    @Synchronized
    fun save(report: AudioStutterIncidentReport): File {
        rootDirectory.mkdirs()
        val destination = File(rootDirectory, "${report.id}.txt")
        val temporary = File(rootDirectory, "${report.id}.tmp")
        temporary.writeText(report.asText())
        if (!temporary.renameTo(destination)) {
            temporary.delete()
            destination.writeText(report.asText())
        }
        listReportFiles().drop(maxReports).forEach(File::delete)
        return destination
    }

    fun listReportFiles(): List<File> =
        rootDirectory
            .listFiles { file -> file.isFile && file.extension == "txt" }
            .orEmpty()
            .sortedByDescending(File::lastModified)

    fun allReportsText(): String =
        listReportFiles()
            .joinToString("\n\n") { file -> file.readText() }

    companion object {
        const val DEFAULT_MAX_REPORTS = 10
        private const val REPORT_DIRECTORY = "audio_stutter_reports"

        fun from(context: Context): AudioStutterDiagnosticsStore =
            AudioStutterDiagnosticsStore(File(context.filesDir, REPORT_DIRECTORY))
    }
}

/**
 * Recorder used by diagnostics-enabled builds. Event callbacks only append primitives to an
 * in-memory ring. Report serialization and file I/O happen on the recorder's background scope.
 */
class AudioStutterDiagnostics(
    private val store: AudioStutterDiagnosticsStore,
    private val snapshotProvider: () -> PlaybackDiagnosticSnapshot,
    private val enabled: Boolean = BuildConfig.DIAGNOSTICS_ENABLED,
    private val elapsedNowMs: () -> Long = SystemClock::elapsedRealtime,
    private val wallNowMs: () -> Long = { System.currentTimeMillis() },
    private val backgroundScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val ringBuffer: PlaybackDiagnosticRingBuffer = PlaybackDiagnosticRingBuffer(
        elapsedNowMs = elapsedNowMs,
    ),
) {
    private val incidentSequence = AtomicLong(0L)
    private val lock = Any()
    private var activeIncident = false
    private var lastIncidentElapsedMs = Long.MIN_VALUE
    private var audioManager: AudioManager? = null
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private var closed = false

    fun record(
        type: String,
        snapshot: PlaybackDiagnosticSnapshot = safeSnapshot(),
        detail: String = "",
    ) {
        if (!enabled || closed) return
        val event = PlaybackDiagnosticEvent(
                wallClockMs = wallNowMs(),
                elapsedRealtimeMs = elapsedNowMs(),
                type = type,
                snapshot = snapshot,
                detail = detail.replace('\n', ' ').take(MAX_DETAIL_LENGTH),
        )
        ringBuffer.add(event)
        FeedbackDiagnosticsRegistry.recordPlaybackEvent(
            type,
            event.detail,
            snapshot.bookId,
            snapshot.trackId,
            snapshot.source,
        )
    }

    fun markManualIncident(): Boolean {
        if (!enabled) return false
        record("MANUAL_STUTTER_MARK")
        return captureIncident("MANUAL_STUTTER_MARK")
    }

    fun captureAutomatic(
        reason: String,
        snapshot: PlaybackDiagnosticSnapshot = safeSnapshot(),
        detail: String = "",
    ): Boolean {
        if (!enabled) return false
        return synchronized(lock) {
            if (activeIncident || withinIncidentDedupWindow()) {
                false
            } else {
                record("AUTOMATIC_INCIDENT", snapshot, "reason=$reason $detail".trim())
                captureIncidentLocked(reason)
            }
        }
    }

    fun history(): List<PlaybackDiagnosticEvent> = ringBuffer.snapshot()

    fun startAudioRouteMonitoring(context: Context) {
        if (!enabled || android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.M) return
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        audioManager = manager
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                record("AUDIO_ROUTE_ADDED", detail = "count=${addedDevices.size} types=${deviceTypes(addedDevices)}")
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                record("AUDIO_ROUTE_REMOVED", detail = "count=${removedDevices.size} types=${deviceTypes(removedDevices)}")
            }
        }
        audioDeviceCallback = callback
        manager.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
    }

    fun stopAudioRouteMonitoring() {
        val manager = audioManager
        val callback = audioDeviceCallback
        if (manager != null && callback != null) manager.unregisterAudioDeviceCallback(callback)
        audioManager = null
        audioDeviceCallback = null
    }

    fun close() {
        closed = true
        stopAudioRouteMonitoring()
        synchronized(lock) {
            if (!activeIncident) backgroundScope.cancel()
        }
    }

    private fun captureIncident(reason: String): Boolean = synchronized(lock) {
        if (activeIncident || withinIncidentDedupWindow()) return false
        captureIncidentLocked(reason)
    }

    private fun withinIncidentDedupWindow(): Boolean =
        lastIncidentElapsedMs != Long.MIN_VALUE &&
            elapsedNowMs() - lastIncidentElapsedMs < INCIDENT_DEDUP_WINDOW_MS

    private fun captureIncidentLocked(reason: String): Boolean {
        activeIncident = true
        lastIncidentElapsedMs = elapsedNowMs()
        val markerElapsed = lastIncidentElapsedMs
        val markerWall = wallNowMs()
        val reportId = "audio_stutter_${markerWall}_${incidentSequence.incrementAndGet()}"
        val preEventHistory = ringBuffer.snapshot(markerElapsed)
        backgroundScope.launch {
            saveReport(
                AudioStutterIncidentReport(
                    id = reportId,
                    reason = reason,
                    markerWallClockMs = markerWall,
                    markerElapsedRealtimeMs = markerElapsed,
                    events = preEventHistory,
                ),
            )
            delay(POST_EVENT_COLLECTION_MS)
            saveReport(
                AudioStutterIncidentReport(
                    id = reportId,
                    reason = reason,
                    markerWallClockMs = markerWall,
                    markerElapsedRealtimeMs = markerElapsed,
                    events = ringBuffer.snapshot(),
                ),
            )
            synchronized(lock) { activeIncident = false }
        }
        return true
    }

    private fun saveReport(report: AudioStutterIncidentReport) {
        runCatching { store.save(report) }
    }

    private fun safeSnapshot(): PlaybackDiagnosticSnapshot =
        runCatching { snapshotProvider() }.getOrDefault(PlaybackDiagnosticSnapshot())

    private fun deviceTypes(devices: Array<out AudioDeviceInfo>): String =
        devices.joinToString(",") { it.type.toString() }.take(120)

    companion object {
        const val POST_EVENT_COLLECTION_MS = 15_000L
        const val INCIDENT_DEDUP_WINDOW_MS = 10_000L
        private const val MAX_DETAIL_LENGTH = 240
    }
}

/** A low-frequency debug-only watchdog that records only detected main-looper gaps. */
class DebugMainThreadStallDetector(
    private val recorder: AudioStutterDiagnostics,
    private val snapshotProvider: () -> PlaybackDiagnosticSnapshot,
    private val handler: Handler = Handler(Looper.getMainLooper()),
    private val elapsedNowMs: () -> Long = SystemClock::elapsedRealtime,
    private val sampleIntervalMs: Long = 100L,
    private val thresholdMs: Long = 250L,
) {
    private var running = false
    private var lastTickMs = 0L
    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            val now = elapsedNowMs()
            val gap = now - lastTickMs
            if (lastTickMs != 0L && gap > thresholdMs) {
                recorder.record(
                    "MAIN_THREAD_STALL",
                    snapshotProvider(),
                    "durationMs=$gap thresholdMs=$thresholdMs",
                )
            }
            lastTickMs = now
            handler.postDelayed(this, sampleIntervalMs)
        }
    }

    fun start() {
        if (running) return
        running = true
        lastTickMs = elapsedNowMs()
        handler.postDelayed(tick, sampleIntervalMs)
    }

    fun stop() {
        running = false
        handler.removeCallbacks(tick)
    }
}

/** Process-local bridge for debug UI and the existing audio-route receiver. */
object AudioStutterDiagnosticsRegistry {
    @Volatile
    private var recorder: AudioStutterDiagnostics? = null

    fun attach(value: AudioStutterDiagnostics) {
        recorder = value
    }

    fun detach(value: AudioStutterDiagnostics) {
        if (recorder === value) recorder = null
    }

    fun markManualIncident(): Boolean = BuildConfig.DIAGNOSTICS_ENABLED && recorder?.markManualIncident() == true

    fun record(type: String, detail: String = "") {
        if (!BuildConfig.DIAGNOSTICS_ENABLED) return
        recorder?.record(type = type, detail = detail)
    }
}
