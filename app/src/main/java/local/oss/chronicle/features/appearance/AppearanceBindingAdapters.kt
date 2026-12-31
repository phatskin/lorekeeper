package local.oss.chronicle.features.appearance

import android.widget.TextView
import androidx.databinding.BindingAdapter
import local.oss.chronicle.R

@BindingAdapter("lorekeeperActiveTextColor")
fun bindLorekeeperActiveTextColor(
    textView: TextView,
    isActive: Boolean,
) {
    textView.setTextColor(
        textView.context.lorekeeperColor(
            if (isActive) R.attr.lorekeeperAccent else R.attr.lorekeeperPrimaryText,
        ),
    )
}
