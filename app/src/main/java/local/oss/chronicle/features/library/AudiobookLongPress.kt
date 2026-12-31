package local.oss.chronicle.features.library

import android.view.View
import local.oss.chronicle.data.model.Audiobook

internal object AudiobookLongPress {
    fun install(
        view: View,
        audiobook: Audiobook,
        onLongClick: ((Audiobook, View) -> Unit)?,
    ) {
        view.setOnLongClickListener {
            onLongClick?.invoke(audiobook, view)
            onLongClick != null
        }
    }
}
