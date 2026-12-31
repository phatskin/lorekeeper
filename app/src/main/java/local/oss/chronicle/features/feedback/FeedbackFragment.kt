package local.oss.chronicle.features.feedback

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.graphics.BitmapFactory
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import local.oss.chronicle.R
import local.oss.chronicle.BuildConfig
import local.oss.chronicle.features.appearance.lorekeeperColor
import java.util.UUID
import java.util.Locale
import kotlin.math.roundToInt

@Suppress("SetTextI18n", "HardcodedText")
class FeedbackFragment : Fragment() {
    private lateinit var repository: FeedbackRepository
    private lateinit var root: LinearLayout
    private lateinit var typeField: AutoCompleteTextView
    private lateinit var categoryField: AutoCompleteTextView
    private lateinit var severityField: AutoCompleteTextView
    private lateinit var frequencyField: AutoCompleteTextView
    private lateinit var description: TextInputEditText
    private lateinit var descriptionLayout: TextInputLayout
    private lateinit var steps: TextInputEditText
    private lateinit var contactEmail: TextInputEditText
    private lateinit var includeDiagnostics: CheckBox
    private lateinit var diagnosticWindowField: AutoCompleteTextView
    private lateinit var consent: CheckBox
    private lateinit var attachmentLabel: TextView
    private lateinit var attachmentContainer: LinearLayout
    private lateinit var submissionStatusLabel: TextView
    private lateinit var retryButton: MaterialButton
    private lateinit var additionalDetails: LinearLayout
    private lateinit var additionalToggle: MaterialButton
    private val attachments = mutableListOf<FeedbackAttachment>()
    private var draftId = "draft-${UUID.randomUUID()}"
    private var queueInProgress = false
    private var quickDraft: FeedbackQuickDraft? = null
    private var previousMiniPlayerVisibility: Int? = null
    private var diagnosticCaptureAtMs: Long = System.currentTimeMillis()

    private val screenshotPicker = registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        uris.take(3 - attachments.size).forEach { uri ->
            repository.copyAttachment(uri, draftId, requireContext().contentResolver)?.let(attachments::add)
        }
        if (uris.size + attachments.size > 3) toast("Up to 3 screenshots can be attached")
        renderAttachments()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        repository = FeedbackRepository.from(requireContext())
        quickDraft = FeedbackQuickDraftCodec.decode(requireArguments().getString(ARG_QUICK_DRAFT))
        draftId = savedInstanceState?.getString("draftId") ?: quickDraft?.draftId ?: draftId
        diagnosticCaptureAtMs = savedInstanceState?.getLong("diagnosticCaptureAtMs", System.currentTimeMillis()) ?: System.currentTimeMillis()
        repository.cleanupAbandonedDraftAttachments(setOf(draftId))
    }

    override fun onStart() {
        super.onStart()
        previousMiniPlayerVisibility = requireActivity().findViewById<View>(R.id.currently_playing_container)?.visibility
        requireActivity().findViewById<View>(R.id.currently_playing_container)?.visibility = View.GONE
    }

    override fun onStop() {
        previousMiniPlayerVisibility?.let { requireActivity().findViewById<View>(R.id.currently_playing_container)?.visibility = it }
        previousMiniPlayerVisibility = null
        super.onStop()
    }

    override fun onCreateView(inflater: android.view.LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val context = requireContext()
        root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(context.lorekeeperColor(R.attr.lorekeeperBackground)); setPadding(0, 0, 0, dp(8)) }
        addHeading("Help & Feedback", 24f)
        addText("Choose a type, describe what you want to share, and review it before submitting.")
        typeField = addDropdown("What would you like to send?", listOf("Feedback", "Submit a bug", "Suggestion"))
        categoryField = addDropdown("Category (required for bugs)", listOf("Not specified") + FeedbackCategory.all.map { it.displayName })
        descriptionLayout = TextInputLayout(context).apply { hint = "Describe your feedback or issue"; boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE; isCounterEnabled = true; counterMaxLength = REPORT_DESCRIPTION_LIMIT }
        description = TextInputEditText(context).apply { minLines = 4; maxLines = 8; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE }
        descriptionLayout.addView(description); root.addView(descriptionLayout, marginParams())
        additionalToggle = MaterialButton(context).apply { styleFeedbackSecondary(context); text = "Additional details (optional)"; setOnClickListener { additionalDetails.visibility = if (additionalDetails.visibility == View.VISIBLE) View.GONE else View.VISIBLE } }
        root.addView(additionalToggle, marginParams())
        additionalDetails = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        severityField = addDropdown("Severity (optional)", listOf("Minor", "Moderate", "Major", "Critical"), additionalDetails)
        frequencyField = addDropdown("Frequency (optional)", listOf("Once", "Rarely", "Sometimes", "Frequently", "Every time"), additionalDetails)
        steps = addInput("Steps to reproduce (optional)", true, REPORT_STEPS_LIMIT, additionalDetails)
        root.addView(additionalDetails, root.indexOfChild(additionalToggle) + 1, marginParams())
        contactEmail = addInput("Contact email (optional)", false, REPORT_EMAIL_LIMIT).apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS }

        attachmentLabel = TextView(context).apply { setTextColor(context.lorekeeperColor(R.attr.lorekeeperSecondaryText)) }
        attachmentContainer = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        root.addView(MaterialButton(context).apply { styleFeedbackSecondary(context); text = "Add screenshots (optional)"; setOnClickListener { screenshotPicker.launch("image/*") } }, marginParams())
        root.addView(attachmentLabel, marginParams())
        root.addView(attachmentContainer, marginParams())
        renderAttachments()
        includeDiagnostics = CheckBox(context).apply { text = "Include sanitized diagnostics"; isChecked = false; setTextColor(context.lorekeeperColor(R.attr.lorekeeperPrimaryText)) }
        consent = CheckBox(context).apply { text = "I consent to transmitting this report to Lorekeeper support"; setTextColor(context.lorekeeperColor(R.attr.lorekeeperPrimaryText)) }
        root.addView(includeDiagnostics, marginParams())
        diagnosticWindowField = addDropdown("Diagnostic history", listOf("Last 2 hours (recommended)", "Last 10 hours"))
        diagnosticWindowField.setText("Last 2 hours (recommended)", false)
        root.addView(consent, marginParams())
        root.addView(MaterialButton(context).apply { styleFeedbackSecondary(context); text = "My Reports"; setOnClickListener { showReports() } }, marginParams())
        root.addView(MaterialButton(context).apply { styleFeedbackSecondary(context); text = "Send diagnostics"; setOnClickListener { showDiagnosticComposer() } }, marginParams())
        root.addView(MaterialButton(context).apply { styleFeedbackSecondary(context); text = "Export diagnostics"; setOnClickListener { showExportDiagnosticsChooser() } }, marginParams())
        root.addView(MaterialButton(context).apply { styleFeedbackSecondary(context); text = "Delete unsent reports"; setOnClickListener { deleteUnsentReports() } }, marginParams())
        if (savedInstanceState == null) {
            quickDraft?.let {
                description.setText(it.description)
                includeDiagnostics.isChecked = it.includeDiagnostics
                attachments.clear(); attachments.addAll(it.attachments); renderAttachments()
            }
        }
        typeField.setText(quickDraft?.type?.let(::typeLabel).orEmpty(), false)
        categoryField.setText("Not specified", false)
        typeField.setOnItemClickListener { _, _, _, _ -> updateVisibility() }; updateVisibility()
        restoreState(savedInstanceState)
        val screen = FrameLayout(context).apply { setBackgroundColor(context.lorekeeperColor(R.attr.lorekeeperBackground)) }
        val scroll = ScrollView(context).apply { isFillViewport = true; clipToPadding = false; setPadding(0, 0, 0, dp(140)); addView(root) }
        screen.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val footer = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(context.lorekeeperColor(R.attr.lorekeeperSurface)); setPadding(dp(16), dp(8), dp(16), dp(8)) }
        submissionStatusLabel = TextView(context).apply { setTextColor(context.lorekeeperColor(R.attr.lorekeeperSecondaryText)) }
        footer.addView(submissionStatusLabel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        footer.addView(MaterialButton(context).apply { styleFeedbackPrimary(context); text = "Review before submitting"; setOnClickListener { reviewReport() } }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        retryButton = MaterialButton(context).apply { styleFeedbackPrimary(context); text = "Retry failed reports"; visibility = View.GONE; setOnClickListener { retryFailedReports() } }
        footer.addView(retryButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        screen.addView(footer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, android.view.Gravity.BOTTOM))
        ViewCompat.setOnApplyWindowInsetsListener(screen) { _, insets ->
            val system = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            footer.setPadding(dp(16), dp(8), dp(16), maxOf(dp(8), system.bottom))
            insets
        }
        refreshSubmissionStatus()
        return screen
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("draftId", draftId); outState.putString("type", typeField.text.toString()); outState.putString("category", categoryField.text.toString())
        outState.putString("severity", severityField.text.toString()); outState.putString("frequency", frequencyField.text.toString())
        outState.putString("description", description.text?.toString()); outState.putString("steps", steps.text?.toString()); outState.putString("email", contactEmail.text?.toString())
        outState.putBoolean("diagnostics", includeDiagnostics.isChecked); outState.putString("diagnosticWindow", diagnosticWindowField.text.toString()); outState.putBoolean("consent", consent.isChecked); outState.putLong("diagnosticCaptureAtMs", diagnosticCaptureAtMs)
    }

    private fun restoreState(state: Bundle?) {
        if (state == null) return
        listOf(typeField to "type", categoryField to "category", severityField to "severity", frequencyField to "frequency").forEach { (field, key) -> state.getString(key)?.let { field.setText(it, false) } }
        description.setText(state.getString("description")); steps.setText(state.getString("steps")); contactEmail.setText(state.getString("email"))
        includeDiagnostics.isChecked = state.getBoolean("diagnostics", false); state.getString("diagnosticWindow")?.let { diagnosticWindowField.setText(it, false) }; consent.isChecked = state.getBoolean("consent", false); updateVisibility()
    }

    private fun addHeading(text: String, size: Float) { root.addView(TextView(requireContext()).apply { this.text = text; textSize = size; setTextColor(context.lorekeeperColor(R.attr.lorekeeperPrimaryText)); setPadding(24, 28, 24, 8) }) }
    private fun addText(text: String) { root.addView(TextView(requireContext()).apply { this.text = text; setTextColor(context.lorekeeperColor(R.attr.lorekeeperSecondaryText)); setPadding(24, 0, 24, 16) }) }
    private fun addDropdown(label: String, options: List<String>, parent: ViewGroup = root): AutoCompleteTextView {
        val layout = TextInputLayout(requireContext()).apply { hint = label; boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE; endIconMode = TextInputLayout.END_ICON_DROPDOWN_MENU }
        val input = AutoCompleteTextView(requireContext()).apply {
            setAdapter(ArrayAdapter(requireContext(), android.R.layout.simple_dropdown_item_1line, options))
            inputType = InputType.TYPE_NULL
            keyListener = null
            threshold = 0
            isCursorVisible = false
            setOnClickListener { showDropDown() }
            setOnFocusChangeListener { _, focused -> if (focused) showDropDown() }
        }
        layout.addView(input); parent.addView(layout, marginParams()); return input
    }
    private fun addInput(label: String, multiline: Boolean, limit: Int, parent: ViewGroup = root): TextInputEditText {
        val layout = TextInputLayout(requireContext()).apply { hint = label; boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE; isCounterEnabled = true; counterMaxLength = limit }
        val input = TextInputEditText(requireContext()).apply { minLines = if (multiline) 3 else 1; maxLines = if (multiline) 8 else 1; inputType = if (multiline) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE else InputType.TYPE_CLASS_TEXT }
        layout.addView(input); parent.addView(layout, marginParams()); return input
    }
    private fun updateVisibility() {
        val bug = selectedTypeOrNull() == FeedbackReportType.BUG
        (categoryField.parent as? View)?.visibility = if (bug) View.VISIBLE else View.GONE
        additionalToggle.visibility = if (bug) View.VISIBLE else View.GONE
        includeDiagnostics.visibility = if (bug) View.VISIBLE else View.GONE
        diagnosticWindowField.visibility = if (bug) View.VISIBLE else View.GONE
        if (!bug) additionalDetails.visibility = View.GONE
        if (!bug) includeDiagnostics.isChecked = false
        descriptionLayout.hint = when (selectedTypeOrNull()) {
            FeedbackReportType.BUG -> "What went wrong?"
            FeedbackReportType.FEEDBACK -> "Tell us about your experience."
            FeedbackReportType.FEATURE -> "What would you like us to add or improve?"
            null -> "Describe your feedback or issue"
        }
    }

    private fun reviewReport() {
        if (queueInProgress) return
        if (!consent.isChecked) { toast("Transmission consent is required before submitting"); return }
        val type = selectedTypeOrNull()
        if (type == null) { toast("Choose Feedback, Submit a bug, or Suggestion"); return }
        val bug = type == FeedbackReportType.BUG
        val severity = if (bug) severityField.text.toString().uppercase().replace(' ', '_').let { runCatching { FeedbackSeverity.valueOf(it) }.getOrNull() } else null
        val frequency = if (bug) frequencyField.text.toString().uppercase().replace(' ', '_').let { runCatching { FeedbackFrequency.valueOf(it) }.getOrNull() } else null
        val selectedCategory = FeedbackCategory.all.firstOrNull { it.displayName == categoryField.text.toString() }
        if (bug && selectedCategory == null) { toast("Choose a category for this bug report"); return }
        val category = if (bug) selectedCategory?.id.orEmpty() else ""
        val (report, validation) = repository.createReport(type, category, null, description.text?.toString(), severity, frequency, if (bug) steps.text?.toString() else null, contactEmail.text?.toString(), if (bug) includeDiagnostics.isChecked else false, selectedDiagnosticHours(), attachments.toList(), diagnosticCaptureAtMs)
        if (report == null) { toast("Please complete: ${validation.errors.joinToString(", ")}"); return }
        showReview(report)
    }

    private fun showReview(report: FeedbackReport, standaloneDiagnostics: Boolean = false) {
        val context = requireContext()
        val prepared = if (report.diagnosticsIncluded) repository.prepareDiagnosticArchive(report, selectedTheme()) else null
        val preparedReport = when (prepared) {
            is DiagnosticArchivePreparation.TooLarge -> { toast("Diagnostic archive is ${formatBytes(prepared.sizeBytes)}, above the 5 MB upload limit. Use Export diagnostics to save it locally."); return }
            is DiagnosticArchivePreparation.Ready -> prepared.report
            null -> report
        }
        val diagnostics = CheckBox(context).apply { text = "App diagnostics attached"; isChecked = preparedReport.diagnosticsIncluded }
        val screenshots = CheckBox(context).apply { text = if (preparedReport.attachments.none { it.mimeType.startsWith("image/") }) "No screenshots attached" else "${preparedReport.attachments.count { it.mimeType.startsWith("image/") }} screenshot(s) attached"; isChecked = preparedReport.attachments.any { it.mimeType.startsWith("image/") } }
        val reviewText = buildString {
            append(humanReviewText(preparedReport))
            if (prepared is DiagnosticArchivePreparation.Ready) {
                appendLine()
                appendLine("Diagnostic history: last ${prepared.metadata.requestedHours} hours")
                appendLine("Available: ${formatDuration(prepared.metadata.actualAvailableMs)} • Archive: ${formatBytes(prepared.metadata.sizeBytes)}")
                appendLine("Events: ${prepared.metadata.eventCount} • Incidents: ${prepared.metadata.incidentCount}")
            }
        }
        val standaloneConsent = if (standaloneDiagnostics) CheckBox(context).apply { text = "I consent to transmitting these diagnostics to Lorekeeper support" } else null
        val layout = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 8, 32, 0) }; layout.addView(TextView(context).apply { text = reviewText; setTextColor(context.lorekeeperColor(R.attr.lorekeeperPrimaryText)) }); if (preparedReport.type == FeedbackReportType.BUG) layout.addView(diagnostics); layout.addView(screenshots); standaloneConsent?.let(layout::addView)
        val dialog = MaterialAlertDialogBuilder(context).setTitle("Review before submitting").setView(layout).setNegativeButton("Edit report", null).setPositiveButton("Submit report", null).create()
        var submitted = false
        dialog.setOnShowListener {
            styleFeedbackDialogButtons(dialog)
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (!(standaloneConsent?.isChecked ?: consent.isChecked)) { toast("Transmission consent is required before submitting"); return@setOnClickListener }
                queueInProgress = true
                val selectedAttachments = preparedReport.attachments.filter { attachment -> attachment.mimeType == "application/zip" && diagnostics.isChecked || attachment.mimeType.startsWith("image/") && screenshots.isChecked }
                if (!diagnostics.isChecked) repository.deleteDiagnosticArchive(preparedReport)
                repository.enqueue(preparedReport.copy(consentGiven = true, diagnosticsIncluded = diagnostics.isChecked, diagnosticEvents = if (diagnostics.isChecked) preparedReport.diagnosticEvents else emptyList(), usageSummary = if (diagnostics.isChecked) preparedReport.usageSummary else UsageSummaryBuilder.build(emptyList(), preparedReport.diagnosticWindowHours), attachments = selectedAttachments))
                submitted = true
                dialog.dismiss()
                // The dialog is gone and this report is durably queued; allow the
                // user to create another report without permitting double-submit
                // clicks inside the same dialog.
                queueInProgress = false
                submissionStatusLabel.text = if (hasValidatedInternet()) "Report queued for upload." else "Waiting for internet connection."
                retryButton.visibility = View.GONE
            }
        }
        dialog.setOnDismissListener { if (!submitted) repository.deleteDiagnosticArchive(preparedReport) }
        dialog.show()
    }

    private fun renderAttachments() {
        if (!::attachmentLabel.isInitialized) return
        attachmentLabel.text = if (attachments.isEmpty()) "No screenshots attached" else "${attachments.size} screenshot(s) selected"
        attachmentContainer.removeAllViews()
        attachments.forEach { attachment ->
            val row = LinearLayout(requireContext()).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
            val image = android.widget.ImageView(requireContext()).apply {
                setImageBitmap(BitmapFactory.decodeFile(java.io.File(requireContext().filesDir, "feedback/attachments/${attachment.relativePath}").absolutePath))
                scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                contentDescription = "Screenshot preview ${attachment.displayName}"
            }
            row.addView(image, LinearLayout.LayoutParams(dp(96), dp(96)).apply { marginEnd = dp(8) })
            row.addView(MaterialButton(requireContext()).apply { styleFeedbackSecondary(requireContext()); text = "Remove"; contentDescription = "Remove ${attachment.displayName}"; setOnClickListener { attachments.remove(attachment); java.io.File(requireContext().filesDir, "feedback/attachments/${attachment.relativePath}").delete(); renderAttachments() } })
            attachmentContainer.addView(row, marginParams())
        }
    }
    private fun showReports() {
        val context = requireContext()
        val reports = { repository.listReports() }
        val selectedIds = linkedSetOf<String>()
        var currentTab = 0 // 0 = pending, 1 = sent
        var editMode = false
        val dialogHolder = arrayOfNulls<androidx.appcompat.app.AlertDialog>(1)
        val outer = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), 0, dp(8), 0) }
        val tabRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val pendingTab = MaterialButton(context).apply { styleFeedbackSecondary(context); minHeight = dp(48) }
        val sentTab = MaterialButton(context).apply { styleFeedbackSecondary(context); minHeight = dp(48) }
        val editButton = MaterialButton(context).apply { styleFeedbackSecondary(context); text = "Edit"; minHeight = dp(48) }
        tabRow.addView(pendingTab, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        tabRow.addView(sentTab, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        tabRow.addView(editButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        outer.addView(tabRow)
        val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(context).apply { isFillViewport = true; addView(list) }
        outer.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val actionBar = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE; setPadding(0, dp(8), 0, 0) }
        outer.addView(actionBar)

        fun showExtendedConsent(report: FeedbackReport) {
            val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), 0, dp(24), 0) }
            content.addView(TextView(context).apply {
                text = "Original diagnostic history: ${report.diagnosticWindowHours} hours\nAvailable history: ${formatDuration(report.extendedDiagnosticAvailableMs ?: 0L)}\nCaptured: ${java.text.DateFormat.getDateTimeInstance().format(java.util.Date(report.extendedDiagnosticCapturedAtMs ?: report.createdAtMs))}\nArchive size: ${formatBytes(report.extendedDiagnosticSizeBytes ?: 0L)}\n\nThis uploads the separately retained 10-hour archive to the same private report."
                setTextColor(context.lorekeeperColor(R.attr.lorekeeperPrimaryText))
            }, marginParams(8))
            val consentBox = CheckBox(context).apply { text = "I consent to sending this extended diagnostic archive" }
            content.addView(consentBox, marginParams())
            val dialog = MaterialAlertDialogBuilder(context).setTitle("Send extended diagnostics").setView(content).setNegativeButton("Cancel", null).setPositiveButton("Send", null).create()
            dialog.setOnShowListener {
                styleFeedbackDialogButtons(dialog)
                dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    if (!consentBox.isChecked) { toast("Consent is required"); return@setOnClickListener }
                    if (repository.queueExtendedDiagnostics(report.reportId)) { toast("Extended diagnostics queued"); dialog.dismiss() }
                    else toast("Extended diagnostics are no longer available")
                }
            }
            dialog.show()
        }

        lateinit var render: () -> Unit
        render = {
            val all = reports()
            val pending = reportsForTab(all, FeedbackReportTab.PENDING)
            val sent = reportsForTab(all, FeedbackReportTab.SENT)
            val shown = if (currentTab == 0) pending else sent
            pendingTab.text = "Pending (${pending.size})"
            sentTab.text = "Sent (${sent.size})"
            editButton.text = if (editMode) "Done" else "Edit"
            list.removeAllViews()
            if (shown.isEmpty()) {
                list.addView(TextView(context).apply {
                    text = if (currentTab == 0) "No pending reports. Reports waiting for internet or retry are kept here." else "No submitted reports yet."
                    setTextColor(context.lorekeeperColor(R.attr.lorekeeperPrimaryText))
                }, marginParams(16))
            }
            shown.forEach { report ->
                val card = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(8), dp(8), dp(8)) }
                val header = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
                if (editMode) header.addView(CheckBox(context).apply { isChecked = selectedIds.contains(report.reportId); contentDescription = "Select report"; setOnCheckedChangeListener { _, checked -> if (checked) selectedIds.add(report.reportId) else selectedIds.remove(report.reportId); render() } }, LinearLayout.LayoutParams(dp(48), dp(48)))
                header.addView(TextView(context).apply {
                    text = buildString {
                        append(report.summary ?: "(untitled report)"); append('\n')
                        append(typeLabel(report.type)); append(" • "); append(java.text.DateFormat.getDateTimeInstance().format(java.util.Date(report.createdAtMs))); append('\n')
                        append(statusLabel(report.submissionStatus))
                        if (report.diagnosticsIncluded) append(" • Diagnostics ${report.diagnosticWindowHours}h")
                        if (report.attachments.any { it.mimeType.startsWith("image/") }) append(" • Screenshot attached")
                        if (report.extendedDiagnosticStatus != ExtendedDiagnosticStatus.NONE) append("\nExtended diagnostics: ${extendedStatusLabel(report.extendedDiagnosticStatus)}")
                        report.lastSubmissionError?.let { append("\n${friendlySubmissionError(it)}") }
                    }
                    setTextColor(context.lorekeeperColor(R.attr.lorekeeperPrimaryText))
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                card.addView(header)
                val reportIdRow = LinearLayout(context).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
                reportIdRow.addView(TextView(context).apply {
                    text = "Report ID: ${report.reportId}"
                    setTextColor(context.lorekeeperColor(R.attr.lorekeeperSecondaryText))
                    contentDescription = "Report ID ${report.reportId}"
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                reportIdRow.addView(MaterialButton(context).apply {
                    styleFeedbackSecondary(context)
                    text = "Copy ID"
                    contentDescription = "Copy Report ID"
                    setOnClickListener {
                        context.getSystemService(ClipboardManager::class.java)
                            ?.setPrimaryClip(ClipData.newPlainText("Lorekeeper Report ID", report.reportId))
                        toast("Report ID copied")
                    }
                })
                card.addView(reportIdRow)
                if (!editMode && hasDiagnosticEvidence(report)) {
                    card.addView(MaterialButton(context).apply {
                        styleFeedbackSecondary(context)
                        text = "Export diagnostics via email"
                        setOnClickListener { showExportDiagnosticsChooser(report) }
                    }, marginParams())
                }
                if (!editMode && currentTab == 0 && report.submissionStatus == FeedbackSubmissionStatus.FAILED_PERMANENTLY) card.addView(MaterialButton(context).apply { styleFeedbackPrimary(context); text = "Retry now"; setOnClickListener { repository.scheduleRetry(report.reportId, 0L); render(); toast("Retry scheduled") } }, marginParams())
                if (!editMode && currentTab == 1 && report.extendedDiagnosticStatus in setOf(ExtendedDiagnosticStatus.AVAILABLE, ExtendedDiagnosticStatus.FAILED)) card.addView(MaterialButton(context).apply { styleFeedbackPrimary(context); text = "Send extended diagnostics"; setOnClickListener { showExtendedConsent(report) } }, marginParams())
                list.addView(card, marginParams(12))
            }
            actionBar.removeAllViews()
            actionBar.visibility = if (editMode) View.VISIBLE else View.GONE
            if (editMode) {
                val controls = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
                controls.addView(TextView(context).apply { text = "${selectedIds.size} selected"; setTextColor(context.lorekeeperColor(R.attr.lorekeeperPrimaryText)) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                controls.addView(MaterialButton(context).apply { styleFeedbackSecondary(context); text = "Select all"; setOnClickListener { selectedIds.clear(); selectedIds.addAll(shown.map { it.reportId }); render() } })
                controls.addView(MaterialButton(context).apply { styleFeedbackSecondary(context); text = "Deselect"; setOnClickListener { selectedIds.clear(); render() } })
                actionBar.addView(controls)
                val actions = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                if (currentTab == 0) actions.addView(MaterialButton(context).apply { styleFeedbackPrimary(context); text = "Send"; isEnabled = selectedIds.isNotEmpty(); setOnClickListener { val summary = repository.bulkSend(selectedIds); toast("Queued ${summary.queued}; incomplete ${summary.incomplete}"); selectedIds.clear(); render(); refreshSubmissionStatus() } }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                actions.addView(MaterialButton(context).apply { styleFeedbackSecondary(context); text = "Delete"; isEnabled = selectedIds.isNotEmpty(); setOnClickListener {
                    val ids = selectedIds.toList(); val message = if (currentTab == 0) "Remove ${ids.size} pending report(s) and their local attachments?" else "Request remote deletion for ${ids.size} submitted report(s) and private attachments?"
                    MaterialAlertDialogBuilder(context).setTitle("Delete reports?").setMessage(message).setNegativeButton("Cancel", null).setPositiveButton("Delete") { _, _ -> if (currentTab == 0) ids.forEach(repository::delete) else ids.forEach(repository::requestRemoteDeletion); selectedIds.clear(); render(); refreshSubmissionStatus() }.show()
                } }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                actionBar.addView(actions)
            }
        }
        pendingTab.setOnClickListener { currentTab = 0; selectedIds.clear(); editMode = false; render() }
        sentTab.setOnClickListener { currentTab = 1; selectedIds.clear(); editMode = false; render() }
        editButton.setOnClickListener { editMode = !editMode; if (!editMode) selectedIds.clear(); render() }
        render()
        val dialog = MaterialAlertDialogBuilder(context).setTitle("My Reports").setView(outer).setPositiveButton("Close", null).create()
        dialogHolder[0] = dialog
        dialog.setOnShowListener { styleFeedbackDialogButtons(dialog); ViewCompat.setOnApplyWindowInsetsListener(outer) { view, insets -> val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars()); view.setPadding(view.paddingLeft, view.paddingTop, view.paddingRight, bars.bottom + dp(8)); insets } }
        dialog.show()
    }
    private fun confirmDeleteSubmitted(reports: List<FeedbackReport>) {
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle("Delete submitted reports?")
            .setMessage("This requests permanent deletion from Lorekeeper, including any private screenshots.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                reports.forEach { repository.requestRemoteDeletion(it.reportId) }
                refreshSubmissionStatus()
            }
            .create()
        dialog.setOnShowListener { styleFeedbackDialogButtons(dialog) }
        dialog.show()
    }
    private fun showDiagnosticComposer() {
        val context = requireContext()
        val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 8, 32, 0) }
        val hours = addDropdown("Diagnostic history", listOf("Last 2 hours (recommended)", "Last 10 hours"), content)
        hours.setText("Last 2 hours (recommended)", false)
        val commentLayout = TextInputLayout(context).apply { hint = "Comment (optional)" }
        val comment = TextInputEditText(context).apply { minLines = 2; maxLines = 5; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE }
        commentLayout.addView(comment)
        content.addView(commentLayout, marginParams())
        val dialog = MaterialAlertDialogBuilder(context).setTitle("Send diagnostics").setMessage("Diagnostics are sanitized and attached as a private ZIP archive.").setView(content).setNegativeButton("Cancel", null).setPositiveButton("Review diagnostics", null).create()
        dialog.setOnShowListener {
            styleFeedbackDialogButtons(dialog)
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val (report, validation) = repository.createDiagnosticReport(comment.text?.toString(), if (hours.text.toString().contains("10")) 10 else 2)
                if (report == null) { toast("Unable to prepare diagnostics: ${validation.errors.joinToString(", ")}"); return@setOnClickListener }
                dialog.dismiss()
                showReview(report, standaloneDiagnostics = true)
            }
        }
        dialog.show()
    }

    private fun showExportDiagnosticsChooser(report: FeedbackReport? = null) {
        val context = requireContext()
        val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 8, 32, 0) }
        val hours = addDropdown("Diagnostic history", listOf("Last 2 hours (recommended)", "Last 10 hours"), content)
        hours.setText(if (report == null) "Last 2 hours (recommended)" else "Last ${report.diagnosticWindowHours} hours", false)
        if (report != null) hours.isEnabled = false
        val contactLayout = TextInputLayout(context).apply { hint = "Contact email (optional)" }
        val contact = TextInputEditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            setText(report?.contactEmail.orEmpty())
        }
        contactLayout.addView(contact)
        content.addView(contactLayout, marginParams())
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle("Export diagnostics by email")
            .setMessage("A sanitized ZIP will be attached to an email draft for your review. Nothing is sent automatically.")
            .setView(content)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Open email", null)
            .create()
        dialog.setOnShowListener {
            styleFeedbackDialogButtons(dialog)
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                dialog.dismiss()
                exportDiagnostics(
                    hours = report?.diagnosticWindowHours ?: if (hours.text.toString().contains("10")) 10 else 2,
                    report = report,
                    contactEmail = contact.text?.toString()?.trim().takeUnless { it.isNullOrBlank() },
                )
            }
        }
        dialog.show()
    }

    private fun exportDiagnostics(hours: Int, report: FeedbackReport?, contactEmail: String?) {
        val export = if (report == null) repository.exportDiagnostics(hours) else repository.exportDiagnosticsForReport(report)
        if (export == null) {
            toast("No diagnostics available")
            return
        }
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_EMAIL, arrayOf("phatgamevids@gmail.com"))
            putExtra(Intent.EXTRA_SUBJECT, DiagnosticEmailComposer.subject(export.reportId, BuildConfig.VERSION_NAME))
            putExtra(Intent.EXTRA_TEXT, DiagnosticEmailComposer.body(
                reportId = export.reportId,
                appVersion = BuildConfig.VERSION_NAME,
                buildNumber = BuildConfig.VERSION_CODE,
                windowHours = export.diagnosticWindowHours,
                snapshotTimestampMs = export.snapshotTimestampMs,
                contactEmail = contactEmail ?: report?.contactEmail,
            ))
            putExtra(Intent.EXTRA_STREAM, export.uri)
            clipData = ClipData.newRawUri("diagnostics", export.uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        if (sendIntent.resolveActivity(requireContext().packageManager) == null) {
            toast("No compatible email application is installed")
            return
        }
        try {
            startActivity(Intent.createChooser(sendIntent, "Send diagnostics by email"))
        } catch (_: ActivityNotFoundException) {
            toast("No compatible email application is installed")
        }
    }
    private fun styleFeedbackDialogButtons(dialog: androidx.appcompat.app.AlertDialog) {
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)?.styleFeedbackPrimary(requireContext())
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)?.styleFeedbackSecondary(requireContext())
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEUTRAL)?.styleFeedbackSecondary(requireContext())
    }
    private fun deleteUnsentReports() {
        val reports = repository.listReports().filter { it.submissionStatus != FeedbackSubmissionStatus.ACCEPTED }
        if (reports.isEmpty()) { toast("No unsent reports to delete"); return }
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle("Delete unsent reports?")
            .setMessage("This removes ${reports.size} locally queued report(s).")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ -> reports.forEach { repository.delete(it.reportId) }; refreshSubmissionStatus() }
            .create()
        dialog.setOnShowListener { styleFeedbackDialogButtons(dialog) }
        dialog.show()
    }
    private fun refreshSubmissionStatus() {
        if (!::submissionStatusLabel.isInitialized) return
        val reports = repository.listReports().take(5)
        val latest = reports.firstOrNull()
        submissionStatusLabel.text = when {
            latest == null -> "No reports on this device"
            latest.submissionStatus == FeedbackSubmissionStatus.ACCEPTED -> "Report submitted successfully."
            latest.submissionStatus == FeedbackSubmissionStatus.FAILED_PERMANENTLY -> "Upload failed — action required: ${friendlySubmissionError(latest.lastSubmissionError)}"
            latest.submissionStatus == FeedbackSubmissionStatus.RETRYING -> "Upload failed — retry scheduled: ${friendlySubmissionError(latest.lastSubmissionError)}"
            latest.submissionStatus == FeedbackSubmissionStatus.UPLOADING -> "Sending report…"
            latest.submissionStatus == FeedbackSubmissionStatus.QUEUED -> if (hasValidatedInternet()) "Queued for upload." else "Waiting for internet connection."
            else -> "Recent report: ${statusLabel(latest.submissionStatus)}"
        }
        if (::retryButton.isInitialized) retryButton.visibility = if (reports.any { it.submissionStatus == FeedbackSubmissionStatus.FAILED_PERMANENTLY }) View.VISIBLE else View.GONE
    }
    private fun retryFailedReports() {
        repository.listReports().filter { it.submissionStatus == FeedbackSubmissionStatus.FAILED_PERMANENTLY }.forEach { repository.scheduleRetry(it.reportId, 0L) }
        refreshSubmissionStatus()
    }
    private fun hasValidatedInternet(): Boolean {
        val connectivity = requireContext().getSystemService(ConnectivityManager::class.java)
        val network = connectivity.activeNetwork ?: return false
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }
    private fun friendlySubmissionError(error: String?): String = when (error) {
        null, "", "network_unavailable" -> if (hasValidatedInternet()) "temporary connection problem" else "waiting for internet"
        "invalid_backend_response", "missing_redirect_location" -> "service response could not be confirmed"
        "backend_not_confirmed" -> "service did not confirm receipt"
        "backend_not_configured" -> "feedback service is not configured"
        else -> error.replace('_', ' ')
    }
    private fun hasDiagnosticEvidence(report: FeedbackReport): Boolean =
        report.diagnosticsIncluded && (
            report.diagnosticEvents.isNotEmpty() ||
                report.attachments.any { it.mimeType == "application/zip" }
            )
    private fun humanReviewText(report: FeedbackReport): String = buildString {
        appendLine("Type: ${typeLabel(report.type)}")
        appendLine("Category: ${FeedbackCategory.fromId(report.category)?.displayName ?: "Not specified"}")
        if (!report.summary.isNullOrBlank()) appendLine("Summary: ${report.summary}")
        appendLine()
        appendLine(report.description.orEmpty())
        if (report.severity != null || report.frequency != null || !report.stepsToReproduce.isNullOrBlank()) {
            appendLine(); appendLine("Additional details:")
            report.severity?.let { appendLine("Severity: ${it.name.lowercase().replace('_', ' ')}") }
            report.frequency?.let { appendLine("Frequency: ${it.name.lowercase().replace('_', ' ')}") }
            if (!report.stepsToReproduce.isNullOrBlank()) {
                appendLine("Steps to reproduce:")
                appendLine(report.stepsToReproduce)
            }
        }
        appendLine(); appendLine(if (report.attachments.isEmpty()) "Screenshots: none" else "Screenshots: ${report.attachments.size} attached")
        appendLine(if (report.diagnosticsIncluded) "App diagnostics attached" else "App diagnostics: not attached")
        appendLine("Contact email: ${if (report.contactEmail.isNullOrBlank()) "not included" else "included"}")
    }
    private fun selectedDiagnosticHours(): Int = if (diagnosticWindowField.text.toString().contains("10")) 10 else 2
    private fun selectedTheme(): String = requireContext().getSharedPreferences("local.oss.chronicle", android.content.Context.MODE_PRIVATE).getString("key_dark_palette", "graphite") ?: "graphite"
    private fun formatBytes(bytes: Long): String = if (bytes < 1024L * 1024L) "${(bytes / 1024.0).roundToInt()} KB" else "${String.format(Locale.ROOT, "%.2f", bytes / (1024.0 * 1024.0))} MB"
    private fun formatDuration(milliseconds: Long): String {
        if (milliseconds <= 0L) return "0 minutes"
        val minutes = milliseconds / 60_000L
        return if (minutes < 60) "$minutes minutes" else "${minutes / 60}h ${minutes % 60}m"
    }
    private fun selectedTypeOrNull() = when (typeField.text.toString()) { "Feedback" -> FeedbackReportType.FEEDBACK; "Suggestion" -> FeedbackReportType.FEATURE; "Submit a bug" -> FeedbackReportType.BUG; else -> null }
    private fun typeLabel(type: FeedbackReportType) = when (type) { FeedbackReportType.BUG -> "Submit a bug"; FeedbackReportType.FEEDBACK -> "Feedback"; FeedbackReportType.FEATURE -> "Suggestion" }
    private fun statusLabel(status: FeedbackSubmissionStatus) = when (status) { FeedbackSubmissionStatus.QUEUED -> "Queued"; FeedbackSubmissionStatus.UPLOADING -> "Uploading"; FeedbackSubmissionStatus.ACCEPTED -> "Submitted"; FeedbackSubmissionStatus.RETRYING -> "Retrying"; FeedbackSubmissionStatus.FAILED_PERMANENTLY -> "Failed"; FeedbackSubmissionStatus.DELETING_REMOTE -> "Deleting"; FeedbackSubmissionStatus.DELETE_RETRYING -> "Deletion retrying" }
    private fun extendedStatusLabel(status: ExtendedDiagnosticStatus) = when (status) { ExtendedDiagnosticStatus.NONE -> "Not available"; ExtendedDiagnosticStatus.AVAILABLE -> "Available"; ExtendedDiagnosticStatus.QUEUED -> "Queued"; ExtendedDiagnosticStatus.UPLOADING -> "Sending"; ExtendedDiagnosticStatus.FAILED -> "Upload failed"; ExtendedDiagnosticStatus.SUBMITTED -> "Submitted"; ExtendedDiagnosticStatus.EXPIRED -> "Expired" }
    private fun marginParams(bottom: Int = 8) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(24, 0, 24, bottom) }
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    private fun View.parentOrNull(): View? = parent as? View
    private fun toast(message: String) = Toast.makeText(requireContext(), message, Toast.LENGTH_LONG).show()
    companion object {
        const val TAG = "FeedbackFragment"
        private const val ARG_QUICK_DRAFT = "quick_bug_report_draft"
        fun newInstance(draft: FeedbackQuickDraft? = null) = FeedbackFragment().apply { draft?.let { arguments = Bundle().apply { putString(ARG_QUICK_DRAFT, FeedbackQuickDraftCodec.encode(it)) } } }
    }
}
