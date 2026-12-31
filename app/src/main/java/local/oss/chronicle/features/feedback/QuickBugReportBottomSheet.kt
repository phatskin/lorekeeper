package local.oss.chronicle.features.feedback

import android.content.Context
import android.graphics.BitmapFactory
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.FragmentManager
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import org.json.JSONArray
import org.json.JSONObject
import local.oss.chronicle.R
import local.oss.chronicle.application.MainActivity
import local.oss.chronicle.data.local.PrefsRepo
import local.oss.chronicle.features.player.MediaServiceConnection
import local.oss.chronicle.data.sources.plex.PlexConfig
import local.oss.chronicle.features.appearance.lorekeeperColor
import java.io.File
import java.util.UUID

data class FeedbackQuickDraft(
    val draftId: String,
    val description: String,
    val includeDiagnostics: Boolean,
    val attachments: List<FeedbackAttachment>,
    val type: FeedbackReportType = FeedbackReportType.BUG,
)

object FeedbackQuickDraftCodec {
    fun encode(draft: FeedbackQuickDraft): String = JSONObject().apply {
        put("draftId", draft.draftId); put("type", draft.type.name); put("description", draft.description); put("includeDiagnostics", draft.includeDiagnostics)
        put("attachments", JSONArray(draft.attachments.map { attachment -> JSONObject().apply { put("displayName", attachment.displayName); put("relativePath", attachment.relativePath); put("mimeType", attachment.mimeType); put("sizeBytes", attachment.sizeBytes) } }))
    }.toString()

    fun decode(value: String?): FeedbackQuickDraft? = runCatching {
        val json = JSONObject(value ?: return null)
        val array = json.optJSONArray("attachments") ?: JSONArray()
        FeedbackQuickDraft(
            draftId = json.getString("draftId"), type = runCatching { FeedbackReportType.valueOf(json.optString("type", "BUG")) }.getOrDefault(FeedbackReportType.BUG), description = json.optString("description"), includeDiagnostics = json.optBoolean("includeDiagnostics", false),
            attachments = (0 until array.length()).map { index -> array.getJSONObject(index).let { FeedbackAttachment(it.getString("displayName"), it.getString("relativePath"), it.getString("mimeType"), it.getLong("sizeBytes")) } },
        )
    }.getOrNull()
}

class QuickBugReportBottomSheet : BottomSheetDialogFragment() {
    private var draftId = "draft-${UUID.randomUUID()}"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        draftId = savedInstanceState?.getString("draftId") ?: draftId
        captureInitiationContext()
    }

    override fun onCreateView(inflater: android.view.LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val context = requireContext()
        val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(12)) }
        root.addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(ImageView(context).apply { setImageResource(R.drawable.ic_bug_report) }, LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(8) })
            addView(TextView(context).apply { text = "Help & Feedback"; textSize = 22f; setTextColor(context.lorekeeperColor(R.attr.lorekeeperPrimaryText)) })
        }, params())
        root.addView(TextView(context).apply { text = "What would you like to send?"; setTextColor(context.lorekeeperColor(R.attr.lorekeeperSecondaryText)); setPadding(0, 0, 0, dp(12)) })
        listOf(
            "Feedback" to FeedbackReportType.FEEDBACK,
            "Submit a bug" to FeedbackReportType.BUG,
            "Suggestion" to FeedbackReportType.FEATURE,
        ).forEach { (label, type) ->
            root.addView(MaterialButton(context).apply {
                styleFeedbackPrimary(context)
                text = label
                setOnClickListener { openForm(type) }
            }, params())
        }
        root.addView(MaterialButton(context).apply { styleFeedbackSecondary(context); text = "Cancel"; setOnClickListener { requestDismiss() } }, params())
        return ScrollView(context).apply { addView(root) }
    }

    override fun onSaveInstanceState(outState: Bundle) { outState.putString("draftId", draftId); super.onSaveInstanceState(outState) }

    override fun onCancel(dialog: android.content.DialogInterface) {
        if (isDirty()) {
            showDiscardConfirmation()
        } else super.onCancel(dialog)
    }

    private fun openForm(type: FeedbackReportType) {
        val draft = FeedbackQuickDraft(draftId, "", false, emptyList(), type)
        (requireActivity() as MainActivity).navigator.showFeedback(draft)
        dismissAllowingStateLoss()
    }

    private fun requestDismiss() { if (isDirty()) showDiscardConfirmation() else dismiss() }
    private fun showDiscardConfirmation() {
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.report_bug_discard_title)
            .setMessage(R.string.report_bug_discard_message)
            .setNegativeButton(R.string.report_bug_cancel, null)
            .setPositiveButton("Discard") { _, _ -> dismissAllowingStateLoss() }
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)?.styleFeedbackPrimary(requireContext())
            dialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE)?.styleFeedbackSecondary(requireContext())
        }
        dialog.show()
    }
    private fun isDirty() = false

    private fun captureInitiationContext() {
        val activity = requireActivity() as? MainActivity ?: return
        val prefs = (activity.application as local.oss.chronicle.application.ChronicleApplication).appComponent.prefsRepo()
        val device = DeviceContextCollector.collect(requireContext(), prefs.darkPalette)
        FeedbackDiagnosticsRegistry.record("BUG_REPORT", "INITIATED", mapOf(
            "screen" to (activity.supportFragmentManager.findFragmentById(R.id.fragNavHost)?.javaClass?.simpleName ?: "UNKNOWN"),
            "network_state" to device.networkType,
            "playback_state" to (activity.mediaServiceConnection.playbackState.value?.state?.toString() ?: "UNKNOWN"),
            "playback_source" to "UNKNOWN",
            "plex_connection_state" to ((activity.application as local.oss.chronicle.application.ChronicleApplication).appComponent.plexConfig().isConnected.value?.toString() ?: "UNKNOWN"),
        ))
    }

    private fun params() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    companion object {
        const val TAG = "QuickBugReportBottomSheet"
        fun show(fragmentManager: FragmentManager) { if (fragmentManager.findFragmentByTag(TAG) == null) QuickBugReportBottomSheet().show(fragmentManager, TAG) }
    }
}
