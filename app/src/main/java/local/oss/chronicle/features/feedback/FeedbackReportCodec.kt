package local.oss.chronicle.features.feedback

import org.json.JSONArray
import org.json.JSONObject

object FeedbackReportCodec {
    fun toJson(report: FeedbackReport): String = JSONObject().apply {
        put("schemaVersion", report.schemaVersion)
        put("reportId", report.reportId)
        put("createdAtMs", report.createdAtMs)
        put("type", report.type.name)
        put("category", report.category)
        putNullable("summary", report.summary)
        putNullable("description", report.description)
        putNullable("subcategory", report.subcategory)
        put("severity", report.severity?.name)
        put("frequency", report.frequency?.name)
        putNullable("stepsToReproduce", report.stepsToReproduce)
        putNullable("expectedBehavior", report.expectedBehavior)
        putNullable("actualBehavior", report.actualBehavior)
        putNullable("feedbackText", report.feedbackText)
        putNullable("requestedImprovement", report.requestedImprovement)
        putNullable("problemToSolve", report.problemToSolve)
        putNullable("contactEmail", report.contactEmail)
        put("releaseChannel", report.releaseChannel)
        put("networkState", report.networkState)
        put("playbackSource", report.playbackSource)
        put("playbackState", report.playbackState)
        put("plexConnectionState", report.plexConnectionState)
        putNullable("diagnosticsReference", report.diagnosticsReference)
        put("deviceContext", deviceContext(report.deviceContext))
        put("usageSummary", usageSummary(report.usageSummary))
        put("diagnosticsIncluded", report.diagnosticsIncluded)
        put("diagnosticWindowHours", report.diagnosticWindowHours)
        put("diagnosticEvents", JSONArray(report.diagnosticEvents.map(::diagnosticEvent)))
        put("attachments", JSONArray(report.attachments.map(::attachment)))
        put("consentGiven", report.consentGiven)
        put("submissionStatus", report.submissionStatus.name)
        putNullable("lastSubmissionError", report.lastSubmissionError)
        put("submissionAttemptCount", report.submissionAttemptCount)
        putNullable("lastSubmissionAttemptAtMs", report.lastSubmissionAttemptAtMs)
        putNullable("nextSubmissionAttemptAtMs", report.nextSubmissionAttemptAtMs)
        putNullable("extendedDiagnosticRelativePath", report.extendedDiagnosticRelativePath)
        putNullable("extendedDiagnosticSizeBytes", report.extendedDiagnosticSizeBytes)
        putNullable("extendedDiagnosticCapturedAtMs", report.extendedDiagnosticCapturedAtMs)
        putNullable("extendedDiagnosticAvailableMs", report.extendedDiagnosticAvailableMs)
        put("extendedDiagnosticStatus", report.extendedDiagnosticStatus.name)
        putNullable("extendedDiagnosticLastError", report.extendedDiagnosticLastError)
        put("extendedDiagnosticAttemptCount", report.extendedDiagnosticAttemptCount)
    }.toString(2)

    /** Wire payload excludes local queue bookkeeping so retries remain idempotent. */
    fun toSubmissionJson(report: FeedbackReport): String = JSONObject(toJson(report)).apply {
        remove("submissionStatus")
        remove("lastSubmissionError")
        remove("submissionAttemptCount")
        remove("lastSubmissionAttemptAtMs")
        remove("nextSubmissionAttemptAtMs")
        remove("extendedDiagnosticRelativePath")
        remove("extendedDiagnosticSizeBytes")
        remove("extendedDiagnosticCapturedAtMs")
        remove("extendedDiagnosticAvailableMs")
        remove("extendedDiagnosticStatus")
        remove("extendedDiagnosticLastError")
        remove("extendedDiagnosticAttemptCount")
    }.toString()

    private fun deviceContext(value: DeviceContext) = JSONObject().apply {
        put("appVersion", value.appVersion); put("buildCode", value.buildCode)
        put("androidVersion", value.androidVersion); put("apiLevel", value.apiLevel)
        put("manufacturer", value.manufacturer); put("model", value.model)
        put("architecture", value.architecture); put("screenConfiguration", value.screenConfiguration)
        put("windowLayout", value.windowLayout); put("selectedTheme", value.selectedTheme)
        put("networkType", value.networkType); put("availableStorageCategory", value.availableStorageCategory)
        put("memoryPressure", value.memoryPressure)
    }

    private fun usageSummary(value: UsageSummary) = JSONObject().apply {
        put("windowHours", value.windowHours); put("approximate", value.approximate)
        put("activeListeningMinutes", value.activeListeningMinutes); put("listeningSessions", value.listeningSessions)
        put("pauseResumeActions", value.pauseResumeActions); put("seekOperations", value.seekOperations)
        put("downloadedPlaybackEvents", value.downloadedPlaybackEvents); put("streamedPlaybackEvents", value.streamedPlaybackEvents)
        put("offlineEvents", value.offlineEvents); put("backgroundPlaybackEvents", value.backgroundPlaybackEvents)
        put("featureUse", JSONObject(value.featureUse as Map<*, *>)); put("errorsByCategory", JSONObject(value.errorsByCategory as Map<*, *>))
    }

    private fun diagnosticEvent(value: DiagnosticEvent) = JSONObject().apply {
        put("timestampMs", value.timestampMs); put("category", value.category); put("action", value.action)
        put("detail", JSONObject(value.detail as Map<*, *>)); putNullable("correlationRef", value.correlationRef)
    }

    private fun attachment(value: FeedbackAttachment) = JSONObject().apply {
        put("displayName", value.displayName); put("relativePath", value.relativePath)
        put("mimeType", value.mimeType); put("sizeBytes", value.sizeBytes)
    }

    private fun JSONObject.putNullable(key: String, value: Any?) {
        put(key, value ?: JSONObject.NULL)
    }
}
