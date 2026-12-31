package local.oss.chronicle.features.feedback

object FeedbackReportValidator {
    fun validate(
        type: FeedbackReportType,
        category: String,
        summary: String?,
        description: String?,
        severity: FeedbackSeverity?,
        frequency: FeedbackFrequency?,
        steps: String?,
        email: String?,
    ): FeedbackValidationResult {
        val errors = mutableListOf<String>()
        val bug = type == FeedbackReportType.BUG
        if (bug && FeedbackCategory.fromId(category) == null) errors += "category_required"
        if (summary.isNullOrBlank()) errors += "summary_required"
        if (description.isNullOrBlank()) errors += "description_required"
        if (!bug && (severity != null || frequency != null || !steps.isNullOrBlank())) errors += "bug_fields_only"
        if (summary != null && summary.length > REPORT_SUMMARY_LIMIT) errors += "summary_too_long"
        if (description != null && description.length > REPORT_DESCRIPTION_LIMIT) errors += "description_too_long"
        if (steps != null && steps.length > REPORT_STEPS_LIMIT) errors += "steps_too_long"
        // Severity, frequency, and reproduction steps are optional bug context. The
        // report remains valid when the user cannot or does not want to provide them.
        val emailPattern = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")
        if (!email.isNullOrBlank() && (email.length > REPORT_EMAIL_LIMIT || !emailPattern.matches(email))) {
            errors += "email_invalid"
        }
        return FeedbackValidationResult(errors.isEmpty(), errors.distinct())
    }

    fun legacySeverity(value: String?): FeedbackSeverity? = when (value?.uppercase()) {
        "LOW" -> FeedbackSeverity.MINOR
        "MEDIUM" -> FeedbackSeverity.MODERATE
        "HIGH" -> FeedbackSeverity.MAJOR
        "BLOCKING" -> FeedbackSeverity.CRITICAL
        else -> runCatching { FeedbackSeverity.valueOf(value.orEmpty().uppercase()) }.getOrNull()
    }
}
