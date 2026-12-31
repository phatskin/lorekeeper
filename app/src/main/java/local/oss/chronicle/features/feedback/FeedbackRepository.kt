package local.oss.chronicle.features.feedback

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.work.Constraints
import androidx.work.BackoffPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import local.oss.chronicle.BuildConfig
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONObject

interface FeedbackSubmissionTransport {
    suspend fun submit(report: FeedbackReport): SubmissionResult
    suspend fun delete(reportId: String, capability: String): SubmissionResult = SubmissionResult.NotConfigured
    suspend fun submitSupplementaryDiagnostics(reportId: String, capability: String, attachment: FeedbackAttachment): SubmissionResult = SubmissionResult.NotConfigured
}

sealed class SubmissionResult {
    data class Accepted(val reportId: String, val status: String = "ACCEPTED", val capability: String? = null) : SubmissionResult()
    data class Retryable(val reason: String, val retryAfterMs: Long? = null) : SubmissionResult()
    data class Rejected(val reason: String) : SubmissionResult()
    data object NotConfigured : SubmissionResult()
}

/** Phase 1 transport. A future backend can replace this without changing the report UI or queue. */
class UnconfiguredFeedbackTransport : FeedbackSubmissionTransport {
    override suspend fun submit(report: FeedbackReport): SubmissionResult = SubmissionResult.NotConfigured
}

@Suppress("StaticFieldLeak")
class FeedbackRepository private constructor(
    private val context: Context,
    transport: FeedbackSubmissionTransport? = null,
) {
    private val transport: FeedbackSubmissionTransport = transport ?: configuredFeedbackTransport(context)
    private val capabilityStore = FeedbackCapabilityStore(context)
    private val root = File(context.filesDir, "feedback/reports")
    private val attachmentRoot = File(context.filesDir, "feedback/attachments")
    private val diagnosticExportRoot = File(context.filesDir, "feedback/diagnostic_exports")
    private val diagnosticExportReferences = DiagnosticExportReferenceStore(context)
    private val diagnosticExportFiles = DiagnosticExportFileStore(diagnosticExportRoot)
    private val activeDiagnosticExports = mutableSetOf<String>()

    fun createReport(
        type: FeedbackReportType,
        category: String,
        summary: String?,
        description: String?,
        severity: FeedbackSeverity?,
        frequency: FeedbackFrequency?,
        stepsToReproduce: String?,
        contactEmail: String?,
        includeDiagnostics: Boolean,
        diagnosticWindowHours: Int,
        attachments: List<FeedbackAttachment> = emptyList(),
        diagnosticCaptureAtMs: Long? = null,
    ): Pair<FeedbackReport?, FeedbackValidationResult> {
        val normalizedDescription = description?.trim()?.take(REPORT_DESCRIPTION_LIMIT)
        val normalizedSummary = summary?.trim()?.take(REPORT_SUMMARY_LIMIT)?.ifBlank { null }
            ?: normalizedDescription?.take(REPORT_SUMMARY_LIMIT)
        val bug = type == FeedbackReportType.BUG
        val normalizedCategory = if (bug) category.trim().take(80) else ""
        val normalizedSeverity = if (bug) severity else null
        val normalizedFrequency = if (bug) frequency else null
        val normalizedSteps = if (bug) stepsToReproduce?.trim()?.take(REPORT_STEPS_LIMIT) else null
        val diagnosticsEnabled = bug && includeDiagnostics
        val validation = FeedbackReportValidator.validate(type, normalizedCategory, normalizedSummary, normalizedDescription, normalizedSeverity, normalizedFrequency, normalizedSteps, contactEmail)
        if (!validation.valid) return null to validation
        val captureAt = diagnosticCaptureAtMs ?: System.currentTimeMillis()
        val fullEvents = if (diagnosticsEnabled && diagnosticWindowHours == 2) {
            FeedbackDiagnosticsRegistry.journal(context).snapshot(DIAGNOSTIC_RETENTION_HOURS, captureAt)
        } else emptyList()
        val events = if (diagnosticsEnabled) {
            (if (fullEvents.isNotEmpty()) fullEvents else FeedbackDiagnosticsRegistry.journal(context).snapshot(diagnosticWindowHours, captureAt))
                .filter { it.timestampMs >= captureAt - diagnosticWindowHours.coerceIn(1, DIAGNOSTIC_RETENTION_HOURS) * 60L * 60L * 1000L }
        } else {
            emptyList()
        }
        val palette = context.getSharedPreferences("local.oss.chronicle", Context.MODE_PRIVATE)
            .getString("key_dark_palette", "graphite") ?: "graphite"
        val report = FeedbackReport(
            type = type,
            category = normalizedCategory,
            summary = normalizedSummary,
            description = normalizedDescription,
            severity = normalizedSeverity,
            frequency = normalizedFrequency,
            stepsToReproduce = normalizedSteps,
            contactEmail = contactEmail?.trim()?.take(REPORT_EMAIL_LIMIT)?.ifBlank { null },
            releaseChannel = releaseChannel(),
            networkState = DeviceContextCollector.collect(context, palette).networkType,
            playbackSource = "UNKNOWN",
            playbackState = "UNKNOWN",
            plexConnectionState = "UNKNOWN",
            deviceContext = DeviceContextCollector.collect(context, palette),
            usageSummary = UsageSummaryBuilder.build(events, diagnosticWindowHours),
            diagnosticsIncluded = diagnosticsEnabled,
            diagnosticWindowHours = diagnosticWindowHours,
            diagnosticEvents = events,
            attachments = attachments,
        )
        val withExtended = if (diagnosticsEnabled && diagnosticWindowHours == 2) {
            prepareExtendedSnapshot(report, fullEvents, palette, captureAt)
        } else report
        return withExtended to validation
    }

    fun createDiagnosticReport(comment: String?, windowHours: Int, captureAtMs: Long = System.currentTimeMillis()): Pair<FeedbackReport?, FeedbackValidationResult> =
        createReport(
            type = FeedbackReportType.BUG,
            category = FeedbackCategory.PERFORMANCE_BATTERY.id,
            summary = "Diagnostic capture",
            description = comment?.trim().takeUnless { it.isNullOrBlank() } ?: "User-requested diagnostic capture",
            severity = null,
            frequency = null,
            stepsToReproduce = null,
            contactEmail = null,
            includeDiagnostics = true,
            diagnosticWindowHours = windowHours,
            diagnosticCaptureAtMs = captureAtMs,
        )

    fun prepareDiagnosticArchive(report: FeedbackReport, selectedTheme: String): DiagnosticArchivePreparation {
        val archive = File(attachmentRoot, "${report.reportId}/diagnostics-${report.diagnosticWindowHours}h.zip")
        val metadata = FeedbackDiagnosticsRegistry.journal(context).createArchive(
            output = archive,
            selectedTheme = selectedTheme,
            windowHours = report.diagnosticWindowHours,
            timestampMs = report.createdAtMs,
            capturedEvents = report.diagnosticEvents,
            reportId = report.reportId,
        )
        if (metadata.sizeBytes > ATTACHMENT_MAX_BYTES) {
            archive.delete()
            return DiagnosticArchivePreparation.TooLarge(metadata.sizeBytes)
        }
        return DiagnosticArchivePreparation.Ready(
            report = report.copy(attachments = report.attachments + FeedbackAttachment(
                displayName = archive.name,
                relativePath = "${report.reportId}/${archive.name}",
                mimeType = "application/zip",
                sizeBytes = metadata.sizeBytes,
            )),
            metadata = metadata,
        )
    }

    fun deleteDiagnosticArchive(report: FeedbackReport) {
        report.attachments.filter { it.mimeType == "application/zip" && it.displayName.startsWith("diagnostics-") }
            .forEach { File(attachmentRoot, it.relativePath).delete() }
        report.extendedDiagnosticRelativePath?.let { File(attachmentRoot, it).delete() }
    }

    fun enqueue(report: FeedbackReport): FeedbackReport {
        if (!report.consentGiven) return report.copy(submissionStatus = FeedbackSubmissionStatus.FAILED_PERMANENTLY, lastSubmissionError = "consent_required")
        val pending = report.copy(submissionStatus = FeedbackSubmissionStatus.QUEUED, lastSubmissionError = null, nextSubmissionAttemptAtMs = null)
        write(pending)
        enqueueWorker(pending.reportId)
        return pending
    }

    fun listReports(): List<FeedbackReport> {
        expireExtendedSnapshots()
        return root.listFiles { file -> file.extension == "json" }
        .orEmpty()
        .mapNotNull { read(it) }
        .sortedByDescending { it.createdAtMs }
    }

    /** Removes only abandoned draft directories; queued report directories are never touched. */
    fun cleanupAbandonedDraftAttachments(preserveDraftIds: Set<String> = emptySet()) {
        attachmentRoot.listFiles { file -> file.isDirectory && file.name.startsWith("draft-") }
            .orEmpty()
            .filterNot { it.name in preserveDraftIds }
            .filter { draft -> listReports().none { report -> report.attachments.any { it.relativePath.startsWith("${draft.name}/") } } }
            .forEach { it.deleteRecursively() }
    }

    fun discardDraftAttachments(draftId: String) {
        if (draftId.startsWith("draft-")) File(attachmentRoot, draftId).deleteRecursively()
    }

    fun get(reportId: String): FeedbackReport? = read(File(root, "$reportId.json"))

    fun update(report: FeedbackReport) = write(report)

    fun delete(reportId: String) {
        WorkManager.getInstance(context).cancelUniqueWork("feedback-$reportId")
        WorkManager.getInstance(context).cancelUniqueWork("feedback-delete-$reportId")
        WorkManager.getInstance(context).cancelUniqueWork("feedback-extended-$reportId")
        capabilityStore.remove(reportId)
        File(attachmentRoot, reportId).deleteRecursively()
        File(root, "$reportId.json").delete()
    }

    fun bulkSend(reportIds: Collection<String>): BulkSendSummary {
        var queued = 0
        var incomplete = 0
        var skipped = 0
        reportIds.distinct().forEach { id ->
            val report = get(id) ?: run { skipped++; return@forEach }
            if (report.submissionStatus == FeedbackSubmissionStatus.ACCEPTED) { skipped++; return@forEach }
            val normalized = report.normalizedForSubmission()
            val validation = FeedbackReportValidator.validate(normalized.type, normalized.category, normalized.summary, normalized.description, normalized.severity, normalized.frequency, normalized.stepsToReproduce, normalized.contactEmail)
            if (!validation.valid || !normalized.consentGiven) {
                update(report.copy(submissionStatus = FeedbackSubmissionStatus.FAILED_PERMANENTLY, lastSubmissionError = if (!normalized.consentGiven) "consent_required" else "local_validation_${validation.errors.firstOrNull() ?: "invalid_report"}"))
                incomplete++
            } else {
                scheduleRetry(id, 0L)
                queued++
            }
        }
        return BulkSendSummary(queued, incomplete, skipped)
    }

    fun queueExtendedDiagnostics(reportId: String): Boolean {
        val report = get(reportId) ?: return false
        if (report.submissionStatus != FeedbackSubmissionStatus.ACCEPTED || report.extendedDiagnosticRelativePath.isNullOrBlank()) return false
        if (report.extendedDiagnosticStatus !in setOf(ExtendedDiagnosticStatus.AVAILABLE, ExtendedDiagnosticStatus.FAILED)) return false
        val file = File(attachmentRoot, report.extendedDiagnosticRelativePath)
        if (!file.isFile || file.length() > ATTACHMENT_MAX_BYTES) {
            update(report.copy(extendedDiagnosticStatus = ExtendedDiagnosticStatus.EXPIRED, extendedDiagnosticRelativePath = null))
            return false
        }
        update(report.copy(extendedDiagnosticStatus = ExtendedDiagnosticStatus.QUEUED, extendedDiagnosticLastError = null))
        enqueueExtendedWorker(reportId)
        return true
    }

    suspend fun submitExtendedForWorker(reportId: String): SubmissionResult {
        val report = get(reportId) ?: return SubmissionResult.Rejected("report_missing")
        if (report.submissionStatus != FeedbackSubmissionStatus.ACCEPTED) return SubmissionResult.Rejected("report_not_accepted")
        val capability = capabilityStore.get(reportId) ?: return SubmissionResult.Rejected("remote_capability_missing")
        val relativePath = report.extendedDiagnosticRelativePath ?: return SubmissionResult.Rejected("extended_diagnostics_missing")
        val file = File(attachmentRoot, relativePath)
        if (!file.isFile) return SubmissionResult.Rejected("extended_diagnostics_expired")
        update(report.copy(extendedDiagnosticStatus = ExtendedDiagnosticStatus.UPLOADING, extendedDiagnosticLastError = null, extendedDiagnosticAttemptCount = report.extendedDiagnosticAttemptCount + 1))
        return transport.submitSupplementaryDiagnostics(reportId, capability, FeedbackAttachment("diagnostics-10h.zip", relativePath, "application/zip", file.length()))
    }

    fun completeExtendedUpload(reportId: String) {
        val report = get(reportId) ?: return
        report.extendedDiagnosticRelativePath?.let { File(attachmentRoot, it).delete() }
        update(report.copy(extendedDiagnosticStatus = ExtendedDiagnosticStatus.SUBMITTED, extendedDiagnosticRelativePath = null, extendedDiagnosticLastError = null))
    }

    fun failExtendedUpload(reportId: String, reason: String, retryable: Boolean, delayMs: Long = 0L) {
        val report = get(reportId) ?: return
        update(report.copy(extendedDiagnosticStatus = ExtendedDiagnosticStatus.FAILED, extendedDiagnosticLastError = reason))
        if (retryable) {
            WorkManager.getInstance(context).cancelUniqueWork("feedback-extended-$reportId")
            enqueueExtendedWorker(reportId, delayMs.coerceIn(0L, 24L * 60L * 60L * 1000L))
        }
    }

    /** Starts an authenticated, durable remote deletion for an accepted report. */
    fun requestRemoteDeletion(reportId: String): Boolean {
        val report = get(reportId) ?: return false
        if (report.submissionStatus != FeedbackSubmissionStatus.ACCEPTED) return false
        if (capabilityStore.get(reportId).isNullOrBlank()) {
            update(report.copy(submissionStatus = FeedbackSubmissionStatus.FAILED_PERMANENTLY, lastSubmissionError = "remote_capability_missing"))
            return false
        }
        WorkManager.getInstance(context).cancelUniqueWork("feedback-extended-$reportId")
        update(report.copy(submissionStatus = FeedbackSubmissionStatus.DELETING_REMOTE, lastSubmissionError = null, extendedDiagnosticStatus = if (report.extendedDiagnosticStatus == ExtendedDiagnosticStatus.QUEUED || report.extendedDiagnosticStatus == ExtendedDiagnosticStatus.UPLOADING) ExtendedDiagnosticStatus.FAILED else report.extendedDiagnosticStatus, extendedDiagnosticLastError = if (report.extendedDiagnosticStatus == ExtendedDiagnosticStatus.QUEUED || report.extendedDiagnosticStatus == ExtendedDiagnosticStatus.UPLOADING) "report_deletion_requested" else report.extendedDiagnosticLastError))
        enqueueDeletionWorker(reportId)
        return true
    }

    suspend fun deleteForWorker(reportId: String): SubmissionResult {
        val report = get(reportId) ?: return SubmissionResult.Accepted(reportId, "DELETED")
        val capability = capabilityStore.get(reportId) ?: return SubmissionResult.Rejected("remote_capability_missing")
        update(report.copy(submissionStatus = FeedbackSubmissionStatus.DELETING_REMOTE, lastSubmissionError = null))
        return when (val result = transport.delete(reportId, capability)) {
            is SubmissionResult.Accepted -> { delete(reportId); result }
            else -> result
        }
    }

    fun rememberRemoteCapability(reportId: String, capability: String?) {
        if (!capability.isNullOrBlank()) capabilityStore.put(reportId, capability)
    }

    /** Rebuilds unique work after process, OS, or WorkManager state loss. */
    fun reconcilePendingWork() {
        cleanupDiagnosticExports()
        listReports()
            .forEach {
                if (it.submissionStatus == FeedbackSubmissionStatus.QUEUED || it.submissionStatus == FeedbackSubmissionStatus.UPLOADING || it.submissionStatus == FeedbackSubmissionStatus.RETRYING) enqueueWorker(it.reportId)
                if (it.submissionStatus == FeedbackSubmissionStatus.DELETING_REMOTE || it.submissionStatus == FeedbackSubmissionStatus.DELETE_RETRYING) enqueueDeletionWorker(it.reportId)
                if (it.extendedDiagnosticStatus == ExtendedDiagnosticStatus.QUEUED || it.extendedDiagnosticStatus == ExtendedDiagnosticStatus.UPLOADING) enqueueExtendedWorker(it.reportId)
            }
    }

    fun cleanupDiagnosticExports(nowMs: Long = System.currentTimeMillis()): Int = synchronized(activeDiagnosticExports) {
        diagnosticExportFiles.cleanupExpired(nowMs, activeDiagnosticExports.toSet())
    }

    fun scheduleRetry(reportId: String, delayMs: Long) {
        val report = get(reportId) ?: return
        update(report.copy(submissionStatus = FeedbackSubmissionStatus.RETRYING, nextSubmissionAttemptAtMs = System.currentTimeMillis() + delayMs.coerceAtLeast(0L)))
        WorkManager.getInstance(context).cancelUniqueWork("feedback-$reportId")
        enqueueWorker(reportId, delayMs.coerceIn(0L, 24L * 60L * 60L * 1000L))
    }

    fun scheduleDeletionRetry(reportId: String, delayMs: Long) {
        val report = get(reportId) ?: return
        update(report.copy(submissionStatus = FeedbackSubmissionStatus.DELETE_RETRYING))
        WorkManager.getInstance(context).cancelUniqueWork("feedback-delete-$reportId")
        enqueueDeletionWorker(reportId, delayMs.coerceIn(0L, 24L * 60L * 60L * 1000L))
    }

    fun exportReport(reportId: String, zip: Boolean): Uri? {
        val report = get(reportId) ?: return null
        val exportRoot = File(context.cacheDir, "feedback_exports").apply { mkdirs() }
        val file = File(exportRoot, "${report.reportId}.${if (zip) "zip" else "json"}")
        if (zip) {
            java.util.zip.ZipOutputStream(file.outputStream().buffered()).use { output ->
                output.putNextEntry(java.util.zip.ZipEntry("report.json"))
                output.write(FeedbackReportCodec.toJson(report).toByteArray())
                output.closeEntry()
                report.attachments.forEach { attachment ->
                    val source = File(attachmentRoot, attachment.relativePath)
                    if (source.exists()) {
                        output.putNextEntry(java.util.zip.ZipEntry("attachments/${attachment.displayName}"))
                        source.inputStream().use { it.copyTo(output) }
                        output.closeEntry()
                    }
                }
            }
        } else {
            file.writeText(FeedbackReportCodec.toJson(report))
        }
        return FileProvider.getUriForFile(context, "${context.packageName}.feedback-files", file)
    }

    fun exportDiagnostics(windowHours: Int = DIAGNOSTIC_RETENTION_HOURS): DiagnosticEmailExport? {
        val reference = diagnosticExportReferences.getOrCreate(windowHours)
        return createDiagnosticEmailExport(reference)
    }

    fun exportDiagnosticsForReport(report: FeedbackReport): DiagnosticEmailExport? {
        if (!report.diagnosticsIncluded) return null
        if (report.diagnosticEvents.isEmpty() && report.attachments.none { it.mimeType == "application/zip" }) return null
        return createDiagnosticEmailExport(
            DiagnosticExportReference(report.reportId, report.createdAtMs, report.diagnosticWindowHours),
            report.diagnosticEvents.takeIf { it.isNotEmpty() },
            report.attachments.firstOrNull { it.mimeType == "application/zip" }
                ?.let { File(attachmentRoot, it.relativePath) },
        )
    }

    private fun createDiagnosticEmailExport(
        reference: DiagnosticExportReference,
        capturedEvents: List<DiagnosticEvent>? = null,
        existingArchive: File? = null,
    ): DiagnosticEmailExport? {
        val file = File(
            diagnosticExportRoot,
            DiagnosticEmailComposer.fileName(reference.reportId, reference.diagnosticWindowHours, reference.snapshotTimestampMs),
        )
        synchronized(activeDiagnosticExports) { activeDiagnosticExports += file.absolutePath }
        try {
            val complete = diagnosticExportFiles.ensureArchive(file) { temporary ->
                val reused = capturedEvents == null && existingArchive?.isFile == true &&
                    repackageExistingDiagnosticArchive(existingArchive, temporary, reference)
                if (reused) {
                    true
                } else {
                    runCatching {
                        FeedbackDiagnosticsRegistry.journal(context).createArchive(
                            output = temporary,
                            selectedTheme = context.getSharedPreferences("local.oss.chronicle", Context.MODE_PRIVATE)
                                .getString("key_dark_palette", "graphite") ?: "graphite",
                            windowHours = reference.diagnosticWindowHours,
                            timestampMs = reference.snapshotTimestampMs,
                            capturedEvents = capturedEvents,
                            reportId = reference.reportId,
                        )
                    }.isSuccess
                }
            }
            if (!complete) return null
            return DiagnosticEmailExport(
                reportId = reference.reportId,
                uri = FileProvider.getUriForFile(context, "${context.packageName}.feedback-files", file),
                diagnosticWindowHours = reference.diagnosticWindowHours,
                snapshotTimestampMs = reference.snapshotTimestampMs,
            )
        } finally {
            synchronized(activeDiagnosticExports) { activeDiagnosticExports -= file.absolutePath }
        }
    }

    private fun repackageExistingDiagnosticArchive(
        source: File,
        destination: File,
        reference: DiagnosticExportReference,
    ): Boolean {
        return runCatching {
            var manifestWritten = false
            ZipInputStream(source.inputStream().buffered()).use { input ->
                ZipOutputStream(destination.outputStream().buffered()).use { output ->
                    var entry = input.nextEntry
                    while (entry != null) {
                        if (entry.name == "manifest.json") {
                            val original = JSONObject(input.readBytes().toString(Charsets.UTF_8))
                            original.put("reportId", reference.reportId)
                            original.put("appVersion", BuildConfig.VERSION_NAME)
                            original.put("buildNumber", BuildConfig.VERSION_CODE)
                            original.put("requestedHistoryHours", reference.diagnosticWindowHours)
                            original.put("diagnosticPeriod", "${reference.diagnosticWindowHours} hours")
                            original.put("capturedAtMs", reference.snapshotTimestampMs)
                            original.put("snapshotTimestampMs", reference.snapshotTimestampMs)
                            output.putNextEntry(ZipEntry("manifest.json"))
                            output.write(original.toString().toByteArray(Charsets.UTF_8))
                            output.closeEntry()
                            manifestWritten = true
                        } else {
                            output.putNextEntry(ZipEntry(entry.name))
                            input.copyTo(output)
                            output.closeEntry()
                        }
                        input.closeEntry()
                        entry = input.nextEntry
                    }
                    if (!manifestWritten) {
                        output.putNextEntry(ZipEntry("manifest.json"))
                        output.write(JSONObject().apply {
                            put("reportId", reference.reportId)
                            put("appVersion", BuildConfig.VERSION_NAME)
                            put("buildNumber", BuildConfig.VERSION_CODE)
                            put("requestedHistoryHours", reference.diagnosticWindowHours)
                            put("diagnosticPeriod", "${reference.diagnosticWindowHours} hours")
                            put("capturedAtMs", reference.snapshotTimestampMs)
                            put("snapshotTimestampMs", reference.snapshotTimestampMs)
                        }.toString().toByteArray(Charsets.UTF_8))
                        output.closeEntry()
                    }
                }
            }
            true
        }.getOrElse {
            false
        }
    }

    fun copyAttachment(uri: Uri, reportId: String, contentResolver: android.content.ContentResolver): FeedbackAttachment? {
        val mime = contentResolver.getType(uri) ?: "application/octet-stream"
        if (!mime.startsWith("image/")) return null
        val destinationName = "${UUID.randomUUID()}.${mime.substringAfter('/', "bin")}".take(120)
        val destination = File(attachmentRoot, "$reportId/$destinationName")
        destination.parentFile?.mkdirs()
        val copied = contentResolver.openInputStream(uri)?.use { input ->
            copyBounded(input, destination, ATTACHMENT_MAX_BYTES)
        } ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(destination.absolutePath, bounds)
        return if (copied && destination.exists() && destination.length() in 1..ATTACHMENT_MAX_BYTES && bounds.outWidth > 0 && bounds.outHeight > 0) {
            FeedbackAttachment(destinationName, "$reportId/$destinationName", mime, destination.length())
        } else {
            destination.delete()
            null
        }
    }

    suspend fun submitForWorker(reportId: String): SubmissionResult {
        val report = get(reportId) ?: return SubmissionResult.Rejected("report_missing")
        if (report.submissionStatus == FeedbackSubmissionStatus.ACCEPTED) return SubmissionResult.Accepted(report.reportId)
        val normalized = report.normalizedForSubmission()
        val validation = FeedbackReportValidator.validate(
            normalized.type,
            normalized.category,
            normalized.summary,
            normalized.description,
            normalized.severity,
            normalized.frequency,
            normalized.stepsToReproduce,
            normalized.contactEmail,
        )
        if (!validation.valid) {
            val reason = "local_validation_${validation.errors.firstOrNull() ?: "invalid_report"}"
            update(report.copy(submissionStatus = FeedbackSubmissionStatus.FAILED_PERMANENTLY, lastSubmissionError = reason))
            return SubmissionResult.Rejected(reason)
        }
        val uploading = normalized.copy(
            submissionStatus = FeedbackSubmissionStatus.UPLOADING,
            lastSubmissionError = null,
            submissionAttemptCount = report.submissionAttemptCount + 1,
            lastSubmissionAttemptAtMs = System.currentTimeMillis(),
            nextSubmissionAttemptAtMs = null,
        )
        update(uploading)
        return transport.submit(uploading)
    }

    private fun write(report: FeedbackReport) {
        root.mkdirs()
        val destination = File(root, "${report.reportId}.json")
        val temporary = File(root, "${report.reportId}.tmp")
        temporary.writeText(FeedbackReportCodec.toJson(report))
        if (!temporary.renameTo(destination)) {
            temporary.delete()
            destination.writeText(FeedbackReportCodec.toJson(report))
        }
    }

    private fun read(file: File): FeedbackReport? {
        // Queue records are written by this repository. Parsing is deliberately conservative;
        // malformed files are ignored rather than uploaded or exposed to the user.
        return runCatching {
            val json = org.json.JSONObject(file.readText())
            val type = FeedbackReportType.valueOf(json.getString("type"))
            val contextJson = json.getJSONObject("deviceContext")
            val usageJson = json.getJSONObject("usageSummary")
            val events = json.optJSONArray("diagnosticEvents")?.let { array ->
                (0 until array.length()).map { index ->
                    val item = array.getJSONObject(index)
                    val detail = item.optJSONObject("detail")?.let { obj -> obj.keys().asSequence().associateWith { key -> obj.optString(key) } }.orEmpty()
                    DiagnosticEvent(item.getLong("timestampMs"), item.getString("category"), item.getString("action"), detail, item.optString("correlationRef").ifBlank { null })
                }
            }.orEmpty()
            val attachments = json.optJSONArray("attachments")?.let { array ->
                (0 until array.length()).map { index ->
                    val item = array.getJSONObject(index)
                    FeedbackAttachment(item.getString("displayName"), item.getString("relativePath"), item.getString("mimeType"), item.getLong("sizeBytes"))
                }
            }.orEmpty()
            FeedbackReport(
                schemaVersion = json.optInt("schemaVersion", LEGACY_SCHEMA_VERSION), reportId = json.getString("reportId"), createdAtMs = json.getLong("createdAtMs"),
                type = type, category = optionalText(json, "category").orEmpty(), summary = optionalText(json, "summary"), subcategory = optionalText(json, "subcategory"),
                severity = FeedbackReportValidator.legacySeverity(optionalText(json, "severity")), frequency = optionalText(json, "frequency")?.let { runCatching { FeedbackFrequency.valueOf(it) }.getOrNull() },
                description = optionalText(json, "description"), stepsToReproduce = optionalText(json, "stepsToReproduce"),
                expectedBehavior = optionalText(json, "expectedBehavior"), actualBehavior = optionalText(json, "actualBehavior"),
                feedbackText = optionalText(json, "feedbackText"), requestedImprovement = optionalText(json, "requestedImprovement"),
                problemToSolve = optionalText(json, "problemToSolve"), contactEmail = optionalText(json, "contactEmail"), releaseChannel = json.optString("releaseChannel", "UNKNOWN"), networkState = json.optString("networkState", "UNKNOWN"), playbackSource = json.optString("playbackSource", "UNKNOWN"), playbackState = json.optString("playbackState", "UNKNOWN"), plexConnectionState = json.optString("plexConnectionState", "UNKNOWN"), diagnosticsReference = optionalText(json, "diagnosticsReference"),
                deviceContext = DeviceContext(contextJson.getString("appVersion"), contextJson.getInt("buildCode"), contextJson.getString("androidVersion"), contextJson.getInt("apiLevel"), contextJson.getString("manufacturer"), contextJson.getString("model"), contextJson.getString("architecture"), contextJson.getString("screenConfiguration"), contextJson.getString("windowLayout"), contextJson.getString("selectedTheme"), contextJson.getString("networkType"), contextJson.getString("availableStorageCategory"), contextJson.getString("memoryPressure")),
                usageSummary = UsageSummary(usageJson.getInt("windowHours"), usageJson.getBoolean("approximate"), usageJson.getInt("activeListeningMinutes"), usageJson.getInt("listeningSessions"), usageJson.getInt("pauseResumeActions"), usageJson.getInt("seekOperations"), usageJson.getInt("downloadedPlaybackEvents"), usageJson.getInt("streamedPlaybackEvents"), usageJson.getInt("offlineEvents"), usageJson.getInt("backgroundPlaybackEvents"), mapFromJson(usageJson.optJSONObject("featureUse")), mapFromJson(usageJson.optJSONObject("errorsByCategory"))),
                diagnosticsIncluded = json.optBoolean("diagnosticsIncluded", false), diagnosticWindowHours = json.optInt("diagnosticWindowHours", DIAGNOSTIC_RETENTION_HOURS), diagnosticEvents = events, attachments = attachments, consentGiven = json.optBoolean("consentGiven", false),
                submissionStatus = persistedSubmissionStatus(json.optString("submissionStatus", FeedbackSubmissionStatus.QUEUED.name)), lastSubmissionError = json.optString("lastSubmissionError").takeIf { it.isNotBlank() },
                submissionAttemptCount = json.optInt("submissionAttemptCount", 0),
                lastSubmissionAttemptAtMs = json.optLong("lastSubmissionAttemptAtMs", 0L).takeIf { it > 0L },
                nextSubmissionAttemptAtMs = json.optLong("nextSubmissionAttemptAtMs", 0L).takeIf { it > 0L },
                extendedDiagnosticRelativePath = optionalText(json, "extendedDiagnosticRelativePath"),
                extendedDiagnosticSizeBytes = json.optLong("extendedDiagnosticSizeBytes", 0L).takeIf { it > 0L },
                extendedDiagnosticCapturedAtMs = json.optLong("extendedDiagnosticCapturedAtMs", 0L).takeIf { it > 0L },
                extendedDiagnosticAvailableMs = json.optLong("extendedDiagnosticAvailableMs", 0L).takeIf { it > 0L },
                extendedDiagnosticStatus = runCatching { ExtendedDiagnosticStatus.valueOf(json.optString("extendedDiagnosticStatus", "NONE")) }.getOrDefault(ExtendedDiagnosticStatus.NONE),
                extendedDiagnosticLastError = optionalText(json, "extendedDiagnosticLastError"),
                extendedDiagnosticAttemptCount = json.optInt("extendedDiagnosticAttemptCount", 0),
            )
        }.getOrNull()
    }

    private fun mapFromJson(value: org.json.JSONObject?): Map<String, Int> = value?.keys()?.asSequence()?.associateWith { value.optInt(it) }.orEmpty()

    private fun optionalText(json: org.json.JSONObject, key: String): String? {
        if (!json.has(key) || json.isNull(key)) return null
        return json.optString(key).trim().takeUnless { it.isEmpty() || it.equals("null", ignoreCase = true) }
    }

    private fun enqueueWorker(reportId: String, initialDelayMs: Long = 0L) {
        val request = OneTimeWorkRequestBuilder<FeedbackSubmissionWorker>()
            .setInputData(androidx.work.workDataOf(FeedbackSubmissionWorker.REPORT_ID to reportId))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(initialDelayMs, TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30L, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork("feedback-$reportId", ExistingWorkPolicy.KEEP, request)
    }

    private fun enqueueDeletionWorker(reportId: String, initialDelayMs: Long = 0L) {
        val request = OneTimeWorkRequestBuilder<FeedbackSubmissionWorker>()
            .setInputData(androidx.work.workDataOf(FeedbackSubmissionWorker.REPORT_ID to reportId, FeedbackSubmissionWorker.OPERATION to FeedbackSubmissionWorker.DELETE_OPERATION))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(initialDelayMs, TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30L, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork("feedback-delete-$reportId", ExistingWorkPolicy.KEEP, request)
    }

    private fun enqueueExtendedWorker(reportId: String, initialDelayMs: Long = 0L) {
        val request = OneTimeWorkRequestBuilder<FeedbackSubmissionWorker>()
            .setInputData(androidx.work.workDataOf(FeedbackSubmissionWorker.REPORT_ID to reportId, FeedbackSubmissionWorker.OPERATION to FeedbackSubmissionWorker.EXTENDED_DIAGNOSTICS_OPERATION))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(initialDelayMs, TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30L, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork("feedback-extended-$reportId", ExistingWorkPolicy.KEEP, request)
    }

    private fun prepareExtendedSnapshot(report: FeedbackReport, events: List<DiagnosticEvent>, theme: String, captureAtMs: Long): FeedbackReport {
        val archive = File(attachmentRoot, "${report.reportId}/extended-diagnostics-10h.zip")
        val metadata = FeedbackDiagnosticsRegistry.journal(context).createArchive(archive, theme, DIAGNOSTIC_RETENTION_HOURS, captureAtMs, events, report.reportId)
        return if (metadata.sizeBytes <= ATTACHMENT_MAX_BYTES) report.copy(
            extendedDiagnosticRelativePath = "${report.reportId}/${archive.name}",
            extendedDiagnosticSizeBytes = metadata.sizeBytes,
            extendedDiagnosticCapturedAtMs = captureAtMs,
            extendedDiagnosticAvailableMs = metadata.actualAvailableMs,
            extendedDiagnosticStatus = ExtendedDiagnosticStatus.AVAILABLE,
        ) else {
            archive.delete()
            report
        }
    }

    private fun expireExtendedSnapshots(nowMs: Long = System.currentTimeMillis()) {
        root.listFiles { file -> file.extension == "json" }.orEmpty().forEach { file ->
            val report = read(file) ?: return@forEach
            val captured = report.extendedDiagnosticCapturedAtMs ?: return@forEach
            if (report.extendedDiagnosticStatus in setOf(ExtendedDiagnosticStatus.AVAILABLE, ExtendedDiagnosticStatus.FAILED) && nowMs - captured >= EXTENDED_DIAGNOSTIC_RETENTION_MS) {
                report.extendedDiagnosticRelativePath?.let { File(attachmentRoot, it).delete() }
                write(report.copy(extendedDiagnosticStatus = ExtendedDiagnosticStatus.EXPIRED, extendedDiagnosticRelativePath = null))
            }
        }
    }

    private fun copyBounded(input: InputStream, output: File, maxBytes: Long): Boolean {
        output.outputStream().use { target ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var total = 0L
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                total += read
                if (total > maxBytes) return false
                target.write(buffer, 0, read)
            }
        }
        return true
    }

    private fun releaseChannel(): String = when {
        BuildConfig.DEBUG -> "DEBUG"
        BuildConfig.BUILD_TYPE == "beta" -> "BETA"
        else -> "RELEASE"
    }

    companion object {
        @Volatile private var instance: FeedbackRepository? = null

        fun from(context: Context): FeedbackRepository = instance ?: synchronized(this) {
            instance ?: FeedbackRepository(context.applicationContext).also { instance = it }
        }
    }
}

sealed class DiagnosticArchivePreparation {
    data class Ready(val report: FeedbackReport, val metadata: DiagnosticArchiveMetadata) : DiagnosticArchivePreparation()
    data class TooLarge(val sizeBytes: Long) : DiagnosticArchivePreparation()
}

data class BulkSendSummary(val queued: Int, val incomplete: Int, val skipped: Int)

private fun configuredFeedbackTransport(context: Context): FeedbackSubmissionTransport {
    val baseUrl = BuildConfig.FEEDBACK_API_BASE_URL.trim()
    return if (baseUrl.isBlank()) UnconfiguredFeedbackTransport() else HttpFeedbackSubmissionTransport(context, baseUrl)
}
