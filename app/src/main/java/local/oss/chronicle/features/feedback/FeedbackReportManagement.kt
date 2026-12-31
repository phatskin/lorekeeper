package local.oss.chronicle.features.feedback

enum class FeedbackReportTab { PENDING, SENT }

fun FeedbackReport.managementTab(): FeedbackReportTab =
    if (submissionStatus == FeedbackSubmissionStatus.ACCEPTED) FeedbackReportTab.SENT else FeedbackReportTab.PENDING

fun reportsForTab(reports: Iterable<FeedbackReport>, tab: FeedbackReportTab): List<FeedbackReport> =
    reports.filter { it.managementTab() == tab }.sortedByDescending { it.createdAtMs }

