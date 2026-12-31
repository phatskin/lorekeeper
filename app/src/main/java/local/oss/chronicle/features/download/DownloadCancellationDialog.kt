package local.oss.chronicle.features.download

import android.app.Dialog
import android.content.Context
import local.oss.chronicle.R
import local.oss.chronicle.views.ChronicleModalDialog
import java.util.concurrent.atomic.AtomicBoolean

/** Explicit confirmation for cancelling queued or active download work. */
object DownloadCancellationDialog {
    fun show(
        context: Context,
        onConfirmed: () -> Unit,
    ): Dialog {
        val confirmation = DownloadCancellationConfirmation(onConfirmed)
        return ChronicleModalDialog.show(
            context = context,
            title = context.getString(R.string.cancel_download_title),
            message = context.getString(R.string.cancel_download_message),
            positiveText = context.getString(R.string.download_menu_cancel_download),
            negativeText = context.getString(R.string.cancel),
            destructive = true,
        ) { dialog ->
            if (confirmation.confirm()) {
                dialog.dismiss()
                confirmation.dispatch()
            }
        }
    }
}

internal class DownloadCancellationConfirmation(
    private val onConfirmed: () -> Unit,
) {
    private val confirmed = AtomicBoolean(false)

    fun confirm(): Boolean = confirmed.compareAndSet(false, true)

    fun dispatch() = onConfirmed()
}
