package local.oss.chronicle.features.feedback

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters

class FeedbackSubmissionWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {
    override suspend fun doWork(): Result {
        val reportId = inputData.getString(REPORT_ID) ?: return Result.failure()
        val repository = FeedbackRepository.from(applicationContext)
        val report = repository.get(reportId) ?: return Result.success()
        if (inputData.getString(OPERATION) == EXTENDED_DIAGNOSTICS_OPERATION) return when (val result = repository.submitExtendedForWorker(reportId)) {
            is SubmissionResult.Accepted -> {
                FeedbackDiagnosticsRegistry.record("FEEDBACK", "EXTENDED_DIAGNOSTICS_ACCEPTED")
                repository.completeExtendedUpload(reportId)
                Result.success()
            }
            is SubmissionResult.Retryable -> {
                FeedbackDiagnosticsRegistry.record("FEEDBACK", "EXTENDED_DIAGNOSTICS_RETRY", mapOf("reason" to result.reason))
                repository.failExtendedUpload(reportId, result.reason, true, result.retryAfterMs ?: (30_000L * (1L shl runAttemptCount.coerceIn(0, 10))).coerceAtMost(24L * 60L * 60L * 1000L))
                Result.success()
            }
            is SubmissionResult.Rejected -> {
                FeedbackDiagnosticsRegistry.record("FEEDBACK", "EXTENDED_DIAGNOSTICS_FAILED", mapOf("reason" to result.reason))
                repository.failExtendedUpload(reportId, result.reason, false)
                Result.failure()
            }
            SubmissionResult.NotConfigured -> {
                repository.failExtendedUpload(reportId, "backend_not_configured", false)
                Result.failure()
            }
        }
        if (inputData.getString(OPERATION) == DELETE_OPERATION) return when (val result = repository.deleteForWorker(reportId)) {
            is SubmissionResult.Accepted -> { FeedbackDiagnosticsRegistry.record("FEEDBACK", "DELETION_ACCEPTED"); Result.success() }
            is SubmissionResult.Retryable -> { FeedbackDiagnosticsRegistry.record("FEEDBACK", "DELETION_RETRY", mapOf("reason" to result.reason)); if (result.retryAfterMs != null) { repository.scheduleDeletionRetry(reportId, result.retryAfterMs); Result.success() } else Result.retry() }
            is SubmissionResult.Rejected -> { FeedbackDiagnosticsRegistry.record("FEEDBACK", "DELETION_FAILED", mapOf("reason" to result.reason)); repository.update(report.copy(submissionStatus = FeedbackSubmissionStatus.FAILED_PERMANENTLY, lastSubmissionError = result.reason)); Result.failure() }
            SubmissionResult.NotConfigured -> { FeedbackDiagnosticsRegistry.record("FEEDBACK", "DELETION_FAILED", mapOf("reason" to "backend_not_configured")); repository.update(report.copy(submissionStatus = FeedbackSubmissionStatus.FAILED_PERMANENTLY, lastSubmissionError = "backend_not_configured")); Result.failure() }
        }
        return when (val result = repository.submitForWorker(reportId)) {
            is SubmissionResult.Accepted -> {
                FeedbackDiagnosticsRegistry.record("FEEDBACK", "SUBMISSION_ACCEPTED")
                repository.rememberRemoteCapability(reportId, result.capability)
                val latest = repository.get(reportId) ?: report
                repository.update(latest.copy(submissionStatus = FeedbackSubmissionStatus.ACCEPTED, lastSubmissionError = null))
                Result.success()
            }
            is SubmissionResult.Retryable -> {
                FeedbackDiagnosticsRegistry.record("FEEDBACK", "SUBMISSION_RETRY", mapOf("reason" to result.reason))
                val latest = repository.get(reportId) ?: report
                repository.update(latest.copy(submissionStatus = FeedbackSubmissionStatus.RETRYING, lastSubmissionError = result.reason))
                val delayMs = result.retryAfterMs ?: (30_000L * (1L shl runAttemptCount.coerceIn(0, 10))).coerceAtMost(24L * 60L * 60L * 1000L)
                repository.scheduleRetry(reportId, delayMs)
                Result.success()
            }
            is SubmissionResult.Rejected -> {
                FeedbackDiagnosticsRegistry.record("FEEDBACK", "SUBMISSION_FAILED", mapOf("reason" to result.reason))
                val latest = repository.get(reportId) ?: report
                repository.update(latest.copy(submissionStatus = FeedbackSubmissionStatus.FAILED_PERMANENTLY, lastSubmissionError = result.reason))
                Result.failure()
            }
            SubmissionResult.NotConfigured -> {
                FeedbackDiagnosticsRegistry.record("FEEDBACK", "SUBMISSION_FAILED", mapOf("reason" to "backend_not_configured"))
                val latest = repository.get(reportId) ?: report
                repository.update(latest.copy(submissionStatus = FeedbackSubmissionStatus.FAILED_PERMANENTLY, lastSubmissionError = "backend_not_configured"))
                Result.failure()
            }
        }
    }

    companion object {
        const val REPORT_ID = "report_id"
        const val OPERATION = "operation"
        const val DELETE_OPERATION = "delete_remote"
        const val EXTENDED_DIAGNOSTICS_OPERATION = "extended_diagnostics"
    }
}
