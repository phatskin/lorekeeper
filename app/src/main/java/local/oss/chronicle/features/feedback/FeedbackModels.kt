package local.oss.chronicle.features.feedback

import java.util.UUID

enum class FeedbackReportType {
    BUG,
    FEEDBACK,
    FEATURE,
}

enum class FeedbackSeverity {
    MINOR,
    MODERATE,
    MAJOR,
    CRITICAL,
}

enum class FeedbackFrequency {
    ONCE,
    RARELY,
    SOMETIMES,
    FREQUENTLY,
    EVERY_TIME,
}

enum class FeedbackCategory(
    val id: String,
    val displayName: String,
) {
    PLAYBACK_AUDIO("playback_audio", "Playback and audio"),
    PROGRESS_SYNC("progress_sync", "Progress and synchronization"),
    PLEX_CONNECTIVITY("plex_connectivity", "Plex connectivity"),
    DOWNLOADS_OFFLINE("downloads_offline", "Downloads and offline playback"),
    LIBRARY_COLLECTIONS("library_collections", "Library and collections"),
    CHAPTERS_BOOKMARKS("chapters_bookmarks", "Chapters and bookmarks"),
    STORY_COMPLETION("story_completion", "Story completion"),
    SLEEP_TIMER("sleep_timer", "Sleep timer"),
    INTERFACE_NAVIGATION("interface_navigation", "Interface and navigation"),
    PERFORMANCE_BATTERY("performance_battery", "Performance and battery"),
    APPEARANCE_THEMES("appearance_themes", "Appearance and themes"),
    OTHER("other", "Other"),
    ;

    companion object {
        val all: List<FeedbackCategory> = entries
        fun fromId(id: String?): FeedbackCategory? = entries.firstOrNull { it.id == id }
    }
}

enum class FeedbackSubmissionStatus {
    QUEUED,
    UPLOADING,
    ACCEPTED,
    RETRYING,
    FAILED_PERMANENTLY,
    DELETING_REMOTE,
    DELETE_RETRYING,
}

enum class ExtendedDiagnosticStatus {
    NONE,
    AVAILABLE,
    QUEUED,
    UPLOADING,
    FAILED,
    SUBMITTED,
    EXPIRED,
}

fun persistedSubmissionStatus(value: String?): FeedbackSubmissionStatus = when (value) {
    "PENDING" -> FeedbackSubmissionStatus.QUEUED
    "SUBMITTING" -> FeedbackSubmissionStatus.UPLOADING
    "SUBMITTED" -> FeedbackSubmissionStatus.ACCEPTED
    "FAILED" -> FeedbackSubmissionStatus.FAILED_PERMANENTLY
    else -> runCatching { FeedbackSubmissionStatus.valueOf(value ?: "") }.getOrDefault(FeedbackSubmissionStatus.QUEUED)
}

data class DiagnosticEvent(
    val timestampMs: Long,
    val category: String,
    val action: String,
    val detail: Map<String, String> = emptyMap(),
    val correlationRef: String? = null,
)

data class UsageSummary(
    val windowHours: Int,
    val approximate: Boolean,
    val activeListeningMinutes: Int,
    val listeningSessions: Int,
    val pauseResumeActions: Int,
    val seekOperations: Int,
    val downloadedPlaybackEvents: Int,
    val streamedPlaybackEvents: Int,
    val offlineEvents: Int,
    val backgroundPlaybackEvents: Int,
    val featureUse: Map<String, Int>,
    val errorsByCategory: Map<String, Int>,
)

data class DeviceContext(
    val appVersion: String,
    val buildCode: Int,
    val androidVersion: String,
    val apiLevel: Int,
    val manufacturer: String,
    val model: String,
    val architecture: String,
    val screenConfiguration: String,
    val windowLayout: String,
    val selectedTheme: String,
    val networkType: String,
    val availableStorageCategory: String,
    val memoryPressure: String,
)

data class FeedbackAttachment(
    val displayName: String,
    val relativePath: String,
    val mimeType: String,
    val sizeBytes: Long,
)

data class FeedbackReport(
    val schemaVersion: Int = SCHEMA_VERSION,
    val reportId: String = UUID.randomUUID().toString(),
    val createdAtMs: Long = System.currentTimeMillis(),
    val type: FeedbackReportType,
    val category: String,
    val summary: String? = null,
    val description: String? = null,
    val subcategory: String? = null,
    val severity: FeedbackSeverity? = null,
    val frequency: FeedbackFrequency? = null,
    val stepsToReproduce: String? = null,
    // Legacy fields are retained so already queued schema-version 1 reports remain readable.
    val expectedBehavior: String? = null,
    val actualBehavior: String? = null,
    val feedbackText: String? = null,
    val requestedImprovement: String? = null,
    val problemToSolve: String? = null,
    val contactEmail: String? = null,
    val releaseChannel: String = "UNKNOWN",
    val networkState: String = "UNKNOWN",
    val playbackSource: String = "UNKNOWN",
    val playbackState: String = "UNKNOWN",
    val plexConnectionState: String = "UNKNOWN",
    val diagnosticsReference: String? = null,
    val deviceContext: DeviceContext,
    val usageSummary: UsageSummary,
    val diagnosticsIncluded: Boolean,
    val diagnosticWindowHours: Int,
    val diagnosticEvents: List<DiagnosticEvent> = emptyList(),
    val attachments: List<FeedbackAttachment> = emptyList(),
    val consentGiven: Boolean = false,
    val submissionStatus: FeedbackSubmissionStatus = FeedbackSubmissionStatus.QUEUED,
    val lastSubmissionError: String? = null,
    val submissionAttemptCount: Int = 0,
    val lastSubmissionAttemptAtMs: Long? = null,
    val nextSubmissionAttemptAtMs: Long? = null,
    /** A locally retained, consent-gated 10-hour snapshot captured with a 2-hour report. */
    val extendedDiagnosticRelativePath: String? = null,
    val extendedDiagnosticSizeBytes: Long? = null,
    val extendedDiagnosticCapturedAtMs: Long? = null,
    val extendedDiagnosticAvailableMs: Long? = null,
    val extendedDiagnosticStatus: ExtendedDiagnosticStatus = ExtendedDiagnosticStatus.NONE,
    val extendedDiagnosticLastError: String? = null,
    val extendedDiagnosticAttemptCount: Int = 0,
)

/** Removes legacy/default values that are not valid for the selected report type. */
fun FeedbackReport.normalizedForSubmission(): FeedbackReport = copy(
    category = if (type == FeedbackReportType.BUG) category.nullLikeToNull().orEmpty() else "",
    severity = if (type == FeedbackReportType.BUG) severity else null,
    frequency = if (type == FeedbackReportType.BUG) frequency else null,
    stepsToReproduce = if (type == FeedbackReportType.BUG) stepsToReproduce.nullLikeToNull() else null,
    contactEmail = contactEmail.nullLikeToNull(),
)

private fun String?.nullLikeToNull(): String? = this?.trim()?.takeUnless { it.isEmpty() || it.equals("null", ignoreCase = true) }

data class FeedbackValidationResult(
    val valid: Boolean,
    val errors: List<String> = emptyList(),
)

const val SCHEMA_VERSION = 2
const val LEGACY_SCHEMA_VERSION = 1
const val DIAGNOSTIC_RETENTION_HOURS = 10
const val DIAGNOSTIC_EVENT_LIMIT = 4096
const val DIAGNOSTIC_MAX_BYTES = 512 * 1024
const val DIAGNOSTIC_INCIDENT_LIMIT = 1024
const val DIAGNOSTIC_INCIDENT_MAX_BYTES = 256 * 1024
const val DIAGNOSTIC_ARCHIVE_SCHEMA_VERSION = 1
const val REPORT_SUMMARY_LIMIT = 120
const val REPORT_DESCRIPTION_LIMIT = 5_000
const val REPORT_STEPS_LIMIT = 3_000
const val REPORT_TEXT_LIMIT = 8_000 // Legacy fields and diagnostic strings.
const val REPORT_EMAIL_LIMIT = 254
const val ATTACHMENT_MAX_BYTES = 5L * 1024L * 1024L
const val EXTENDED_DIAGNOSTIC_RETENTION_MS = 7L * 24L * 60L * 60L * 1000L
