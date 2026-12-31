package local.oss.chronicle.views

import android.app.Dialog
import android.content.Context
import android.view.ContextThemeWrapper
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import local.oss.chronicle.R
import local.oss.chronicle.application.Injector
import local.oss.chronicle.features.appearance.AppearanceManager
import local.oss.chronicle.features.appearance.lorekeeperColor
import kotlin.math.min

/** Shared compact modal shell for Chronicle forms and confirmations. */
object ChronicleModalDialog {
    fun show(
        context: Context,
        title: CharSequence,
        message: CharSequence? = null,
        content: View? = null,
        positiveText: CharSequence,
        negativeText: CharSequence? = context.getString(R.string.cancel),
        destructive: Boolean = false,
        onNegative: ((Dialog) -> Unit)? = null,
        onPositive: (Dialog) -> Unit,
    ): Dialog {
        val themedContext = ContextThemeWrapper(
            context,
            AppearanceManager.themeRes(context, Injector.get().prefsRepo()),
        )
        val modal = LayoutInflater.from(themedContext).inflate(R.layout.dialog_chronicle_modal, null)
        // Keep non-action touches inside the modal from falling through to the dialog/window.
        // The only operation that may invoke onPositive is the dedicated positive button below.
        modal.isClickable = true
        modal.isFocusable = true
        modal.findViewById<TextView>(R.id.modal_title).text = title
        modal.findViewById<TextView>(R.id.modal_message).apply {
            text = message
            visibility = if (message.isNullOrBlank()) View.GONE else View.VISIBLE
        }
        modal.findViewById<FrameLayout>(R.id.modal_content).apply {
            if (content == null) {
                visibility = View.GONE
            } else {
                addView(
                    content,
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }
        }

        val dialog = Dialog(themedContext, R.style.Theme_Chronicle_Modal).apply {
            setContentView(modal)
            setCancelable(true)
            setCanceledOnTouchOutside(true)
        }

        modal.findViewById<Button>(R.id.modal_cancel).apply {
            if (negativeText.isNullOrBlank()) {
                visibility = View.GONE
            } else {
                visibility = View.VISIBLE
                text = negativeText
                contentDescription = negativeText
                setOnClickListener {
                    onNegative?.invoke(dialog) ?: dialog.dismiss()
                }
            }
        }
        modal.findViewById<com.google.android.material.button.MaterialButton>(R.id.modal_positive).apply {
            visibility = View.VISIBLE
            isClickable = true
            isFocusable = true
            text = positiveText
            contentDescription = positiveText
            if (destructive) {
                backgroundTintList = android.content.res.ColorStateList.valueOf(
                    themedContext.lorekeeperColor(R.attr.lorekeeperError),
                )
                setTextColor(themedContext.lorekeeperColor(R.attr.lorekeeperPrimaryText))
            }
            setOnClickListener { onPositive(dialog) }
        }

        dialog.setOnShowListener {
            val window = dialog.window ?: return@setOnShowListener
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window.setDimAmount(0.60f)
            val horizontalPadding = (24 * themedContext.resources.displayMetrics.density).toInt()
            val maxWidth = (420 * themedContext.resources.displayMetrics.density).toInt()
            window.setLayout(
                min(themedContext.resources.displayMetrics.widthPixels - horizontalPadding * 2, maxWidth),
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        dialog.show()
        return dialog
    }

    fun createPanel(context: Context, content: View): Dialog {
        val themedContext = ContextThemeWrapper(
            context,
            AppearanceManager.themeRes(context, Injector.get().prefsRepo()),
        )
        return Dialog(themedContext, R.style.Theme_Chronicle_Modal).apply {
        setContentView(content)
        setCancelable(true)
        setCanceledOnTouchOutside(true)
        setOnShowListener {
            val window = window ?: return@setOnShowListener
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window.setDimAmount(0.60f)
            val density = themedContext.resources.displayMetrics.density
            val horizontalPadding = (16 * density).toInt()
            val maxWidth = (560 * density).toInt()
            val maxHeight = (560 * density).toInt()
            window.setLayout(
                min(themedContext.resources.displayMetrics.widthPixels - horizontalPadding * 2, maxWidth),
                min((themedContext.resources.displayMetrics.heightPixels * 0.82f).toInt(), maxHeight),
            )
        }
        }
    }
}
