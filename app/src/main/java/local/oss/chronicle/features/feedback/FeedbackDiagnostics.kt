package local.oss.chronicle.features.feedback

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Debug
import android.os.StatFs
import android.util.DisplayMetrics
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import java.io.File
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.RejectedExecutionHandler
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import local.oss.chronicle.BuildConfig
import kotlin.math.roundToInt
import org.json.JSONObject

/** Sanitizes diagnostics before they are persisted or included in a user-approved report. */
object FeedbackSanitizer {
    private val sensitiveKey = Regex("(?i)(token|password|authorization|cookie|secret|api[_-]?key|plex[_-]?token|(?:book|chapter)[_-]?title|author|contact|email)")
    private val url = Regex("https?://\\S+", RegexOption.IGNORE_CASE)
    private val path = Regex("(?<![A-Za-z0-9])(?:/|[A-Za-z]:\\\\)[^\\s]+")

    fun detail(values: Map<String, String>): Map<String, String> =
        values
            .filterKeys { !sensitiveKey.containsMatchIn(it) }
            .mapValues { sanitize(it.value) }
            .filterValues { it.isNotBlank() }
            .entries
            .take(12)
            .associate { it.key.take(40) to it.value.take(160) }

    fun sanitize(value: String): String =
        value
            .replace(url, "[redacted-url]")
            .replace(path, "[redacted-path]")
            .replace(Regex("(?i)(token|password|authorization|cookie|secret|api[_-]?key)\\s*[=:]\\s*[^,;\\s]+"), "$1=[redacted]")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(240)
}

/** Durable, bounded journal. It stores event metadata only; it never stores audio or screen data. */
class DiagnosticJournal(
    private val file: File,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val maxEvents: Int = DIAGNOSTIC_EVENT_LIMIT,
    private val retentionMs: Long = DIAGNOSTIC_RETENTION_HOURS * 60L * 60L * 1000L,
    private val maxBytes: Int = DIAGNOSTIC_MAX_BYTES,
    private val incidentFile: File = File(file.parentFile, "${file.nameWithoutExtension}_incidents.json"),
    private val maxIncidents: Int = DIAGNOSTIC_INCIDENT_LIMIT,
    private val maxIncidentBytes: Int = DIAGNOSTIC_INCIDENT_MAX_BYTES,
) {
    private val moshi = Moshi.Builder().add(KotlinJsonAdapterFactory()).build()
    private val eventType = Types.newParameterizedType(List::class.java, DiagnosticEvent::class.java)
    private val adapter = moshi.adapter<List<DiagnosticEvent>>(eventType)
    private val eventAdapter = moshi.adapter<DiagnosticEvent>(DiagnosticEvent::class.java)
    private val memoryState = memoryStateFor(file)
    private val ioExecutor by lazy { executorFor(file) }

    init {
        require(maxEvents > 0)
        require(retentionMs > 0)
        require(maxBytes > 0)
        require(maxIncidents > 0)
        require(maxIncidentBytes > 0)
    }

    fun append(
        category: String,
        action: String,
        detail: Map<String, String> = emptyMap(),
        correlationRef: String? = null,
        timestampMs: Long = nowMs(),
    ) {
        val event = DiagnosticEvent(
            timestampMs = timestampMs,
            category = FeedbackSanitizer.sanitize(category).uppercase().take(40),
            action = FeedbackSanitizer.sanitize(action).uppercase().take(80),
            detail = FeedbackSanitizer.detail(detail),
            correlationRef = correlationRef?.let { FeedbackSanitizer.sanitize(it).take(80) },
        )
        submit {
            appendInternal(event)
        }
    }

    fun snapshot(windowHours: Int = DIAGNOSTIC_RETENTION_HOURS, timestampMs: Long = nowMs()): List<DiagnosticEvent> {
        return await(
            operation = { snapshotInternal(windowHours, timestampMs) },
            fallback = emptyList(),
        )
    }

    fun snapshotIncidents(windowHours: Int = DIAGNOSTIC_RETENTION_HOURS, timestampMs: Long = nowMs()): List<DiagnosticEvent> {
        return await(
            operation = { snapshotIncidentsInternal(windowHours, timestampMs) },
            fallback = emptyList(),
        )
    }

    /** Waits for all accepted journal operations without performing filesystem work on the caller. */
    fun flush(timeoutMs: Long = JOURNAL_FLUSH_TIMEOUT_MS): Boolean =
        await(operation = { true }, fallback = false, timeoutMs = timeoutMs)

    fun close() {
        flush()
        ioExecutor.shutdown()
    }

    private fun appendInternal(event: DiagnosticEvent) {
        synchronized(memoryState) {
            loadMemoryStateIfNeeded()
            val events = memoryState.events.toMutableList()
            if (shouldSuppress(events.lastOrNull(), event)) return
            events += event
            memoryState.events = prune(events, event.timestampMs)
            if (isIncident(event)) {
                memoryState.incidents = pruneIncidents(memoryState.incidents + event, event.timestampMs)
            }
            // Persist once the queue drains instead of rewriting an ever-growing JSON file for
            // every event in a burst. A later snapshot operation is also a persistence barrier.
            if (ioExecutor.queue.isEmpty()) {
                writeInternal(memoryState.events)
                writeIncidents(memoryState.incidents)
            }
        }
    }

    private fun snapshotInternal(windowHours: Int, timestampMs: Long): List<DiagnosticEvent> {
        val windowMs = windowHours.coerceIn(1, DIAGNOSTIC_RETENTION_HOURS) * 60L * 60L * 1000L
        synchronized(memoryState) {
            loadMemoryStateIfNeeded()
            val retained = prune(memoryState.events, timestampMs)
            memoryState.events = retained
            writeInternal(retained)
            return retained.filter { it.timestampMs >= timestampMs - windowMs }
        }
    }

    private fun snapshotIncidentsInternal(windowHours: Int, timestampMs: Long): List<DiagnosticEvent> {
        val windowMs = windowHours.coerceIn(1, DIAGNOSTIC_RETENTION_HOURS) * 60L * 60L * 1000L
        synchronized(memoryState) {
            loadMemoryStateIfNeeded()
            val retained = pruneIncidents(memoryState.incidents, timestampMs)
            memoryState.incidents = retained
            writeIncidents(retained)
            return retained.filter { it.timestampMs >= timestampMs - windowMs }
        }
    }

    fun createArchive(
        output: File,
        selectedTheme: String,
        windowHours: Int,
        timestampMs: Long = nowMs(),
        capturedEvents: List<DiagnosticEvent>? = null,
        reportId: String = "unassociated",
    ): DiagnosticArchiveMetadata {
        val requestedHours = windowHours.coerceIn(1, DIAGNOSTIC_RETENTION_HOURS)
        // A report captures its evidence when the bug form is opened. Reuse that
        // snapshot while the user reviews the report so later events cannot
        // replace the incident history during a long compose/review delay.
        val allEvents = (capturedEvents ?: snapshot(requestedHours, timestampMs))
            .filter { it.timestampMs >= timestampMs - requestedHours * 60L * 60L * 1000L }
        val incidents = if (capturedEvents != null) {
            allEvents.filter(::isIncident)
        } else {
            snapshotIncidents(requestedHours, timestampMs)
        }
        val ordinary = allEvents.filterNot(::isIncident)
        val combined = (ordinary + incidents).distinctBy { "${it.timestampMs}|${it.category}|${it.action}|${it.detail}|${it.correlationRef}" }.sortedBy { it.timestampMs }
        val firstTimestamp = combined.minOfOrNull { it.timestampMs }
        val availableMs = firstTimestamp?.let { (timestampMs - it).coerceAtLeast(0L) } ?: 0L
        val components = combined.map { it.category }.distinct().sorted()
        val usage = UsageSummaryBuilder.build(combined, requestedHours)
        val manifest = JSONObject().apply {
            put("schemaVersion", DIAGNOSTIC_ARCHIVE_SCHEMA_VERSION)
            put("reportId", reportId)
            put("appVersion", BuildConfig.VERSION_NAME)
            put("buildNumber", BuildConfig.VERSION_CODE)
            put("deviceManufacturer", Build.MANUFACTURER?.takeIf { it.isNotBlank() } ?: "unknown")
            put("deviceModel", Build.MODEL?.takeIf { it.isNotBlank() } ?: "unknown")
            put("androidVersion", Build.VERSION.RELEASE ?: "unknown")
            put("capturedAtMs", timestampMs)
            put("snapshotTimestampMs", timestampMs)
            put("requestedHistoryHours", requestedHours)
            put("diagnosticPeriod", "$requestedHours hours")
            put("actualAvailableHistoryMs", availableMs)
            put("actualAvailableHistoryHours", availableMs / 3_600_000.0)
            put("eventCount", ordinary.size)
            put("incidentCount", incidents.size)
            put("includedComponents", components)
            put("selectedTheme", selectedTheme.take(40))
        }
        output.parentFile?.mkdirs()
        ZipOutputStream(output.outputStream().buffered()).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(manifest.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            writeJsonLines(zip, "events.jsonl", ordinary)
            writeJsonLines(zip, "incidents.jsonl", incidents)
            zip.putNextEntry(ZipEntry("usage_summary.json"))
            zip.write(JSONObject().apply {
                put("windowHours", usage.windowHours)
                put("activeListeningMinutes", usage.activeListeningMinutes)
                put("listeningSessions", usage.listeningSessions)
                put("pauseResumeActions", usage.pauseResumeActions)
                put("seekOperations", usage.seekOperations)
                put("downloadedPlaybackEvents", usage.downloadedPlaybackEvents)
                put("streamedPlaybackEvents", usage.streamedPlaybackEvents)
                put("offlineEvents", usage.offlineEvents)
                put("backgroundPlaybackEvents", usage.backgroundPlaybackEvents)
                put("featureUse", JSONObject(usage.featureUse as Map<*, *>))
                put("errorsByCategory", JSONObject(usage.errorsByCategory as Map<*, *>))
            }.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        return DiagnosticArchiveMetadata(
            requestedHours = requestedHours,
            actualAvailableMs = availableMs,
            eventCount = ordinary.size,
            incidentCount = incidents.size,
            components = components,
            sizeBytes = output.length(),
        )
    }

    fun clear() {
        await(operation = {
            synchronized(memoryState) {
                file.delete()
                incidentFile.delete()
                memoryState.events = emptyList()
                memoryState.incidents = emptyList()
                memoryState.loaded = true
            }
            true
        }, fallback = false)
    }

    private fun loadMemoryStateIfNeeded() {
        if (memoryState.loaded) return
        memoryState.events = readInternal()
        memoryState.incidents = readIncidents()
        memoryState.loaded = true
    }

    private fun submit(operation: () -> Unit) {
        try {
            ioExecutor.execute(operation)
        } catch (_: RuntimeException) {
            // The queue is intentionally bounded. Losing a low-value journal write is safer
            // than allowing diagnostic activity to grow an unbounded queue or block playback.
            droppedWrites++
        }
    }

    private fun <T> await(
        operation: () -> T,
        fallback: T,
        timeoutMs: Long = JOURNAL_FLUSH_TIMEOUT_MS,
    ): T {
        return try {
            ioExecutor.submit(Callable { operation() }).get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            fallback
        }
    }

    private fun prune(events: List<DiagnosticEvent>, timestampMs: Long): List<DiagnosticEvent> {
        val retained = events
            .filter { it.timestampMs >= timestampMs - retentionMs }
            .takeLast(maxEvents)
            .toMutableList()
        while (encodedSize(retained) > maxBytes && retained.isNotEmpty()) retained.removeAt(0)
        return retained
    }

    private fun pruneIncidents(events: List<DiagnosticEvent>, timestampMs: Long): List<DiagnosticEvent> {
        val retained = events.filter { it.timestampMs >= timestampMs - retentionMs }.takeLast(maxIncidents).toMutableList()
        while (encodedSize(retained) > maxIncidentBytes && retained.isNotEmpty()) retained.removeAt(0)
        return retained
    }

    private fun readInternal(): List<DiagnosticEvent> =
        runCatching { if (file.exists()) adapter.fromJson(file.readText()) ?: emptyList() else emptyList() }
            .getOrDefault(emptyList())

    private fun readIncidents(): List<DiagnosticEvent> =
        runCatching { if (incidentFile.exists()) adapter.fromJson(incidentFile.readText()) ?: emptyList() else emptyList() }
            .getOrDefault(emptyList())

    private fun writeInternal(events: List<DiagnosticEvent>) {
        writeFile(file, events)
    }

    private fun writeIncidents(events: List<DiagnosticEvent>) {
        writeFile(incidentFile, events)
    }

    private fun writeFile(destination: File, events: List<DiagnosticEvent>) {
        destination.parentFile?.mkdirs()
        val temporary = File(destination.parentFile, "${destination.name}.tmp")
        temporary.writeText(adapter.toJson(events))
        if (!temporary.renameTo(destination)) {
            temporary.delete()
            destination.writeText(adapter.toJson(events))
        }
    }

    private fun encodedSize(events: List<DiagnosticEvent>): Int = adapter.toJson(events).toByteArray().size

    private fun shouldSuppress(previous: DiagnosticEvent?, current: DiagnosticEvent): Boolean {
        if (previous == null || current.category == "ERROR" || isIncident(current)) return false
        if (current.action !in LOW_VALUE_REPETITIVE_ACTIONS) return false
        return previous.category == current.category && previous.action == current.action && previous.detail == current.detail && current.timestampMs - previous.timestampMs in 0..5_000L
    }

    private fun isIncident(event: DiagnosticEvent): Boolean =
        event.category in setOf("ERROR", "EXCEPTION", "CRITICAL", "CRASH") ||
            event.action.contains("ERROR") || event.action.contains("EXCEPTION") || event.action.contains("CONFLICT") || event.action.contains("STUTTER")

    private fun writeJsonLines(zip: ZipOutputStream, name: String, events: List<DiagnosticEvent>) {
        zip.putNextEntry(ZipEntry(name))
        val writer = BufferedWriter(OutputStreamWriter(zip, Charsets.UTF_8))
        events.forEach { event ->
            writer.write(eventAdapter.toJson(event))
            writer.newLine()
        }
        writer.flush()
        zip.closeEntry()
    }

    @Volatile private var droppedWrites: Long = 0L

    companion object {
        private const val JOURNAL_QUEUE_CAPACITY = DIAGNOSTIC_EVENT_LIMIT
        private const val JOURNAL_FLUSH_TIMEOUT_MS = 10_000L
        private data class JournalMemoryState(
            var loaded: Boolean = false,
            var events: List<DiagnosticEvent> = emptyList(),
            var incidents: List<DiagnosticEvent> = emptyList(),
        )

        private val memoryStates = ConcurrentHashMap<String, JournalMemoryState>()
        private val executors = ConcurrentHashMap<String, ThreadPoolExecutor>()

        private fun key(file: File): String = file.absoluteFile.normalize().path

        private fun memoryStateFor(file: File): JournalMemoryState =
            memoryStates.computeIfAbsent(key(file)) { JournalMemoryState() }

        private fun executorFor(file: File): ThreadPoolExecutor =
            executors.computeIfAbsent(key(file)) {
                ThreadPoolExecutor(
                    1,
                    1,
                    0L,
                    TimeUnit.MILLISECONDS,
                    ArrayBlockingQueue(JOURNAL_QUEUE_CAPACITY),
                    ThreadFactory { runnable ->
                        Thread(runnable, "chronicle-diagnostic-journal").apply { isDaemon = true }
                    },
                    RejectedExecutionHandler { _, _ -> throw RejectedExecutionException("diagnostic journal queue full") },
                )
            }

        private val LOW_VALUE_REPETITIVE_ACTIONS = setOf("APP_FOREGROUND", "APP_BACKGROUND", "NETWORK_STATE_CHANGED", "PLAYBACK_STATE")
    }
}

data class DiagnosticArchiveMetadata(
    val requestedHours: Int,
    val actualAvailableMs: Long,
    val eventCount: Int,
    val incidentCount: Int,
    val components: List<String>,
    val sizeBytes: Long,
)

object FeedbackDiagnosticsRegistry {
    @Volatile private var journal: DiagnosticJournal? = null
    private var sessionSalt: String = UUID.randomUUID().toString()

    @Synchronized
    fun install(context: Context) {
        if (journal == null) journal = DiagnosticJournal(File(context.filesDir, "feedback/diagnostic_journal.json"))
    }

    fun record(category: String, action: String, detail: Map<String, String> = emptyMap(), correlationRef: String? = null) {
        journal?.append(category, action, detail, correlationRef)
    }

    fun recordPlaybackEvent(type: String, detail: String = "", bookId: String? = null, trackId: String? = null, playbackSource: String? = null) {
        if (type !in setOf(
                "PLAYBACK_ERROR", "IS_PLAYING_CHANGED", "POSITION_DISCONTINUITY", "MEDIA_ITEM_TRANSITION",
                "PLAYBACK_STATE", "BUFFERING_END", "AUDIO_TRACK_UNDERRUN", "REMOTE_LOAD_ERROR", "MEDIA_LOAD_ERROR",
            )
        ) return
        val normalized = when {
            type == "IS_PLAYING_CHANGED" && detail.contains("isPlaying=true") -> "PLAYBACK_RESUME"
            type == "IS_PLAYING_CHANGED" && detail.contains("isPlaying=false") -> "PLAYBACK_PAUSE"
            type == "POSITION_DISCONTINUITY" && detail.contains("reason=SEEK") -> "SEEK"
            type == "POSITION_DISCONTINUITY" -> "TRACK_TRANSITION"
            type == "MEDIA_ITEM_TRANSITION" -> "TRACK_TRANSITION"
            type == "PLAYBACK_ERROR" || type.endsWith("_ERROR") -> type
            type == "AUDIO_TRACK_UNDERRUN" -> "AUDIO_UNDERRUN"
            else -> type
        }
        val category = when {
            normalized.contains("ERROR") -> "ERROR"
            normalized.contains("BUFFER") || normalized.contains("UNDERRUN") -> "AUDIO"
            else -> "PLAYBACK"
        }
        val refs = mapOf(
            "source" to "existing_audio_stutter_diagnostics",
            "playback_source" to (playbackSource ?: "UNKNOWN"),
            "detail" to detail,
            "book_ref" to opaqueRef(bookId),
            "track_ref" to opaqueRef(trackId),
        )
        record(category, normalized, refs)
    }

    fun journal(context: Context): DiagnosticJournal {
        install(context)
        return journal!!
    }

    private fun opaqueRef(value: String?): String =
        value?.let { "ref_${sha256("$sessionSalt|$it").take(16)}" } ?: "unknown"

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
}

object UsageSummaryBuilder {
    fun build(events: List<DiagnosticEvent>, windowHours: Int): UsageSummary {
        val playbackEvents = events.filter { it.category == "PLAYBACK" }
        val errors = events.filter { it.category == "ERROR" || it.action.contains("ERROR") }
            .groupingBy { it.category }
            .eachCount()
        val features = events.filter { it.category == "FEATURE" || it.category == "NAVIGATION" }
            .groupingBy { it.action }
            .eachCount()
        val listeningMinutes = approximateListeningMinutes(playbackEvents)
        return UsageSummary(
            windowHours = windowHours,
            approximate = true,
            activeListeningMinutes = listeningMinutes,
            listeningSessions = playbackEvents.count { it.action == "PLAYBACK_START" },
            pauseResumeActions = playbackEvents.count { it.action == "PLAYBACK_PAUSE" || it.action == "PLAYBACK_RESUME" },
            seekOperations = playbackEvents.count { it.action == "SEEK" },
            downloadedPlaybackEvents = playbackEvents.count { it.detail["playback_source"] == "LOCAL" },
            streamedPlaybackEvents = playbackEvents.count { it.detail["playback_source"] == "REMOTE" },
            offlineEvents = events.count { it.detail["network"] == "OFFLINE" },
            backgroundPlaybackEvents = playbackEvents.count { it.action == "BACKGROUND_PLAYBACK" },
            featureUse = features,
            errorsByCategory = errors,
        )
    }

    private fun approximateListeningMinutes(events: List<DiagnosticEvent>): Int {
        var start: Long? = null
        var total = 0L
        events.sortedBy { it.timestampMs }.forEach { event ->
            when (event.action) {
                "PLAYBACK_START", "PLAYBACK_RESUME" -> if (start == null) start = event.timestampMs
                "PLAYBACK_PAUSE", "PLAYBACK_STOP", "TRACK_TRANSITION" -> {
                    start?.let { total += (event.timestampMs - it).coerceAtLeast(0L) }
                    start = null
                }
            }
        }
        return (total / 60_000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
}

object DeviceContextCollector {
    fun collect(context: Context, selectedTheme: String): DeviceContext {
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val capabilities = connectivity.activeNetwork?.let(connectivity::getNetworkCapabilities)
        val network = when {
            capabilities == null -> "OFFLINE"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELLULAR"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETHERNET"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
            else -> "OTHER"
        }
        val storageGb = StatFs(context.filesDir.absolutePath).availableBytes / (1024L * 1024L * 1024L)
        val memory = ActivityManager.MemoryInfo().also {
            (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(it)
        }
        val metrics: DisplayMetrics = context.resources.displayMetrics
        val window = if (context.resources.configuration.smallestScreenWidthDp >= 600) "LARGE_OR_FOLDABLE" else "COMPACT"
        return DeviceContext(
            appVersion = BuildConfig.VERSION_NAME,
            buildCode = BuildConfig.VERSION_CODE,
            androidVersion = Build.VERSION.RELEASE ?: "unknown",
            apiLevel = Build.VERSION.SDK_INT,
            manufacturer = Build.MANUFACTURER.orUnknown(),
            model = Build.MODEL.orUnknown(),
            architecture = Build.SUPPORTED_ABIS.firstOrNull().orUnknown(),
            screenConfiguration = "${metrics.widthPixels}x${metrics.heightPixels}@${metrics.density}",
            windowLayout = window,
            selectedTheme = selectedTheme.take(40),
            networkType = network,
            availableStorageCategory = when {
                storageGb < 1 -> "LOW"
                storageGb < 5 -> "MEDIUM"
                else -> "HIGH"
            },
            memoryPressure = if (memory.lowMemory || Debug.getNativeHeapAllocatedSize() > memory.threshold) "ELEVATED" else "NORMAL",
        )
    }

    private fun String?.orUnknown(): String = this?.take(80)?.ifBlank { "unknown" } ?: "unknown"
}
