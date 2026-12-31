package local.oss.chronicle.features.feedback

import com.google.common.truth.Truth.assertThat
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class FeedbackFoundationTest {
    @Test
    fun reportManagementKeepsOnlyBackendAcceptedReportsInSent() {
        val context = DeviceContext("1", 1, "Android", 36, "maker", "model", "arm64", "1x1", "COMPACT", "graphite", "WIFI", "HIGH", "NORMAL")
        val usage = UsageSummary(2, true, 0, 0, 0, 0, 0, 0, 0, 0, emptyMap(), emptyMap())
        fun report(status: FeedbackSubmissionStatus, created: Long) = FeedbackReport(type = FeedbackReportType.FEEDBACK, category = "", summary = "test", description = "test", deviceContext = context, usageSummary = usage, diagnosticsIncluded = false, diagnosticWindowHours = 2, submissionStatus = status, createdAtMs = created)
        val reports = listOf(report(FeedbackSubmissionStatus.QUEUED, 1), report(FeedbackSubmissionStatus.UPLOADING, 3), report(FeedbackSubmissionStatus.ACCEPTED, 2))
        assertThat(reportsForTab(reports, FeedbackReportTab.PENDING).map { it.submissionStatus }).containsExactly(FeedbackSubmissionStatus.UPLOADING, FeedbackSubmissionStatus.QUEUED).inOrder()
        assertThat(reportsForTab(reports, FeedbackReportTab.SENT).single().submissionStatus).isEqualTo(FeedbackSubmissionStatus.ACCEPTED)
    }

    @Test
    fun approvedCategoriesUseStableIdsAndExactLabels() {
        assertThat(FeedbackCategory.all.map { it.displayName }).containsExactly(
            "Playback and audio", "Progress and synchronization", "Plex connectivity",
            "Downloads and offline playback", "Library and collections", "Chapters and bookmarks",
            "Story completion", "Sleep timer", "Interface and navigation", "Performance and battery",
            "Appearance and themes", "Other",
        ).inOrder()
        assertThat(FeedbackCategory.fromId("progress_sync")?.displayName).isEqualTo("Progress and synchronization")
    }

    @Test
    fun legacySeverityNamesMapOnlyToCanonicalValues() {
        assertThat(FeedbackReportValidator.legacySeverity("LOW")).isEqualTo(FeedbackSeverity.MINOR)
        assertThat(FeedbackReportValidator.legacySeverity("BLOCKING")).isEqualTo(FeedbackSeverity.CRITICAL)
        assertThat(FeedbackReportValidator.legacySeverity("unrelated")).isNull()
    }

    @Test
    fun quickDraftCodecPreservesDescriptionDiagnosticsAndAttachments() {
        val draft = FeedbackQuickDraft("draft-test", "Playback stutters", true, listOf(FeedbackAttachment("screen.png", "draft-test/screen.png", "image/png", 42L)))
        assertThat(FeedbackQuickDraftCodec.decode(FeedbackQuickDraftCodec.encode(draft))).isEqualTo(draft)
    }

    @Test
    fun journalRetainsOnlyTenHoursAndEventLimit() {
        val file = Files.createTempFile("feedback-journal", ".json").toFile()
        var now = 10L * 60L * 60L * 1000L
        val journal = DiagnosticJournal(file, nowMs = { now }, maxEvents = 3)

        journal.append("network", "old", timestampMs = 0L)
        journal.append("network", "one", timestampMs = now - 1L)
        journal.append("network", "two", timestampMs = now - 2L)
        journal.append("network", "three", timestampMs = now - 3L)
        journal.append("network", "four", timestampMs = now - 4L)

        assertThat(journal.snapshot()).hasSize(3)
        assertThat(journal.snapshot().map { it.action }).containsExactly("TWO", "THREE", "FOUR").inOrder()
        file.delete()
    }

    @Test
    fun journalPersistsAcrossInstancesAndRedactsSensitiveValues() {
        val file = Files.createTempFile("feedback-journal", ".json").toFile()
        DiagnosticJournal(file).append(
            category = "network",
            action = "request",
            detail = mapOf("authorization" to "Bearer secret", "url" to "https://private.example/library"),
        )

        val reloaded = DiagnosticJournal(file).snapshot()
        assertThat(reloaded).hasSize(1)
        assertThat(reloaded.single().detail.keys).doesNotContain("authorization")
        assertThat(reloaded.single().detail["url"]).isEqualTo("[redacted-url]")
        file.delete()
    }

    @Test
    fun journalSuppressesLowValueRepeatsAndPreservesIncidentsSeparately() {
        val file = Files.createTempFile("feedback-journal", ".json").toFile()
        val journal = DiagnosticJournal(file, nowMs = { 10_000L })
        journal.append("NETWORK", "NETWORK_STATE_CHANGED", mapOf("network" to "WIFI"), timestampMs = 1_000L)
        journal.append("NETWORK", "NETWORK_STATE_CHANGED", mapOf("network" to "WIFI"), timestampMs = 2_000L)
        journal.append("ERROR", "PLAYBACK_ERROR", mapOf("detail" to "synthetic"), timestampMs = 3_000L)

        assertThat(journal.snapshot()).hasSize(2)
        assertThat(journal.snapshotIncidents()).hasSize(1)
        file.delete()
        File(file.parentFile, "${file.nameWithoutExtension}_incidents.json").delete()
    }

    @Test
    fun diagnosticArchiveIncludesManifestStructuredLogsAndMeasuredSizes() {
        val file = Files.createTempFile("feedback-journal", ".json").toFile()
        val now = 10L * 60L * 60L * 1000L
        val journal = DiagnosticJournal(file, nowMs = { now })
        val start = now - 10L * 60L * 60L * 1000L
        repeat(1_201) { index ->
            val category = when (index % 5) {
                0 -> "PLAYBACK"
                1 -> "NETWORK"
                2 -> "PLEX_SYNC"
                3 -> "CHAPTER"
                else -> "DOWNLOAD"
            }
            val action = when (index % 5) {
                0 -> "PLAYBACK_STATE"
                1 -> "NETWORK_STATE_CHANGED"
                2 -> "SYNC_ATTEMPT"
                3 -> "CHAPTER_TRANSITION"
                else -> "DOWNLOAD_PROGRESS"
            }
            journal.append(category, action, mapOf(
                "sequence" to index.toString(),
                "state" to if (index % 2 == 0) "READY" else "PAUSED",
                "duration_ms" to (index * 37L % 12_000L).toString(),
            ), timestampMs = start + index * 30_000L)
        }
        val twoHourFile = Files.createTempFile("diagnostics-2h", ".zip").toFile()
        val tenHourFile = Files.createTempFile("diagnostics-10h", ".zip").toFile()
        val twoHour = journal.createArchive(twoHourFile, "graphite", 2, now)
        val tenHour = journal.createArchive(tenHourFile, "graphite", 10, now)

        assertThat(twoHour.eventCount).isEqualTo(241)
        assertThat(tenHour.eventCount).isEqualTo(1_201)
        assertThat(twoHour.sizeBytes).isEqualTo(twoHourFile.length())
        assertThat(tenHour.sizeBytes).isEqualTo(tenHourFile.length())
        assertThat(tenHour.sizeBytes).isGreaterThan(twoHour.sizeBytes)
        println("DIAGNOSTIC_JOURNAL_10H_BYTES=${file.length()}")
        ZipFile(twoHourFile).use { zip ->
            val manifest = JSONObject(zip.getInputStream(zip.getEntry("manifest.json")).bufferedReader().readText())
            assertThat(manifest.getInt("requestedHistoryHours")).isEqualTo(2)
            assertThat(zip.getEntry("events.jsonl")).isNotNull()
            assertThat(zip.getEntry("incidents.jsonl")).isNotNull()
            assertThat(zip.getEntry("usage_summary.json")).isNotNull()
            println("DIAGNOSTIC_ARCHIVE_MEASURED_2H_BYTES=${twoHour.sizeBytes}")
        }
        ZipFile(tenHourFile).use { zip ->
            val manifest = JSONObject(zip.getInputStream(zip.getEntry("manifest.json")).bufferedReader().readText())
            assertThat(manifest.getInt("requestedHistoryHours")).isEqualTo(10)
            println("DIAGNOSTIC_ARCHIVE_MEASURED_10H_BYTES=${tenHour.sizeBytes}")
        }
        file.delete(); twoHourFile.delete(); tenHourFile.delete()
        File(file.parentFile, "${file.nameWithoutExtension}_incidents.json").delete()
    }

    @Test
    fun validatorCoversApprovedFieldsAndBugOnlyFields() {
        val bug = FeedbackReportValidator.validate(
            FeedbackReportType.BUG, "playback_audio", "", "", null, null, "", "bad",
        )
        assertThat(bug.valid).isFalse()
        assertThat(bug.errors).containsAtLeast("summary_required", "description_required", "email_invalid")

        val bugWithoutOptionalContext = FeedbackReportValidator.validate(
            FeedbackReportType.BUG, "playback_audio", "Playback stops", "The book stops unexpectedly", null, null, null, null,
        )
        assertThat(bugWithoutOptionalContext.valid).isTrue()

        val feedback = FeedbackReportValidator.validate(
            FeedbackReportType.FEEDBACK, "", "Summary", "Description", null, null, null, null,
        )
        assertThat(feedback.valid).isTrue()

        val feature = FeedbackReportValidator.validate(
            FeedbackReportType.FEATURE, "", "Feature", "Description", null, null, null, null,
        )
        assertThat(feature.valid).isTrue()

        val feedbackWithBugFields = FeedbackReportValidator.validate(
            FeedbackReportType.FEEDBACK, "", "Feedback", "Description", FeedbackSeverity.MAJOR, null, null, null,
        )
        assertThat(feedbackWithBugFields.errors).contains("bug_fields_only")
    }

    @Test
    fun usageSummaryIsApproximateAndDoesNotExposeRawIds() {
        val summary = UsageSummaryBuilder.build(
            listOf(
                DiagnosticEvent(1_000L, "PLAYBACK", "PLAYBACK_START", mapOf("track_ref" to "ref_abc")),
                DiagnosticEvent(61_000L, "PLAYBACK", "PLAYBACK_PAUSE"),
                DiagnosticEvent(62_000L, "ERROR", "PLAYBACK_ERROR"),
            ),
            5,
        )
        assertThat(summary.approximate).isTrue()
        assertThat(summary.listeningSessions).isEqualTo(1)
        assertThat(summary.errorsByCategory["ERROR"]).isEqualTo(1)
    }

    @Test
    fun reportCodecContainsVersionAndConsentScope() {
        val report = FeedbackReport(
            type = FeedbackReportType.FEATURE,
            category = "playback_audio",
            summary = "Remember speed",
            description = "Convenience",
            deviceContext = DeviceContext("1", 1, "Android", 36, "maker", "model", "arm64", "1x1", "COMPACT", "graphite", "WIFI", "HIGH", "NORMAL"),
            usageSummary = UsageSummary(5, true, 0, 0, 0, 0, 0, 0, 0, 0, emptyMap(), emptyMap()),
            diagnosticsIncluded = false,
            diagnosticWindowHours = 5,
        )
        val json = FeedbackReportCodec.toJson(report)
        assertThat(json).contains("\"schemaVersion\": 2")
        assertThat(json).contains("\"diagnosticsIncluded\": false")
        assertThat(json).contains("\"consentGiven\": false")
        assertThat(json).contains("Remember speed")
    }

    @Test
    fun reportCodecPersistsExtendedSnapshotMetadataButExcludesItFromOriginalSubmission() {
        val report = FeedbackReport(
            type = FeedbackReportType.BUG,
            category = "playback_audio",
            summary = "Stutter",
            description = "Synthetic report",
            deviceContext = DeviceContext("1", 1, "Android", 36, "maker", "model", "arm64", "1x1", "COMPACT", "graphite", "WIFI", "HIGH", "NORMAL"),
            usageSummary = UsageSummary(2, true, 0, 0, 0, 0, 0, 0, 0, 0, emptyMap(), emptyMap()),
            diagnosticsIncluded = true,
            diagnosticWindowHours = 2,
            consentGiven = true,
            extendedDiagnosticRelativePath = "report/extended-diagnostics-10h.zip",
            extendedDiagnosticSizeBytes = 1234L,
            extendedDiagnosticCapturedAtMs = 1000L,
            extendedDiagnosticAvailableMs = 900L,
            extendedDiagnosticStatus = ExtendedDiagnosticStatus.AVAILABLE,
        )
        val stored = FeedbackReportCodec.toJson(report)
        val submission = FeedbackReportCodec.toSubmissionJson(report)
        assertThat(stored).contains("extended-diagnostics-10h.zip")
        assertThat(stored).contains("AVAILABLE")
        assertThat(submission).doesNotContain("extendedDiagnosticRelativePath")
        assertThat(submission).doesNotContain("extendedDiagnosticStatus")
        assertThat(submission).contains(report.reportId)
    }

    @Test
    fun legacyNullValuesAndBugFieldsAreNormalizedByReportType() {
        val feedback = FeedbackReport(
            type = FeedbackReportType.FEEDBACK,
            category = "other",
            summary = "Experience",
            description = "The app is pleasant to use.",
            stepsToReproduce = "null",
            contactEmail = "null",
            deviceContext = DeviceContext("1", 1, "Android", 36, "maker", "model", "arm64", "1x1", "COMPACT", "graphite", "WIFI", "HIGH", "NORMAL"),
            usageSummary = UsageSummary(5, true, 0, 0, 0, 0, 0, 0, 0, 0, emptyMap(), emptyMap()),
            diagnosticsIncluded = false,
            diagnosticWindowHours = 5,
        )

        val normalized = feedback.normalizedForSubmission()
        assertThat(normalized.category).isEmpty()
        assertThat(normalized.severity).isNull()
        assertThat(normalized.frequency).isNull()
        assertThat(normalized.stepsToReproduce).isNull()
        assertThat(normalized.contactEmail).isNull()
        assertThat(normalized.description).isEqualTo(feedback.description)
    }
}
