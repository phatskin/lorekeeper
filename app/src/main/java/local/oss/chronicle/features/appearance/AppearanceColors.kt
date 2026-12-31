package local.oss.chronicle.features.appearance

import android.content.Context
import android.util.TypedValue
import androidx.annotation.AttrRes
import androidx.core.content.ContextCompat

/** Resolves a palette token from the current activity theme. */
fun Context.lorekeeperColor(@AttrRes attr: Int): Int {
    val value = TypedValue()
    check(theme.resolveAttribute(attr, value, true)) { "Missing Lorekeeper colour attribute: $attr" }
    return if (value.resourceId != 0) {
        ContextCompat.getColor(this, value.resourceId)
    } else {
        value.data
    }
}
