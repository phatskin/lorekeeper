package local.oss.chronicle.features.bookdetails

import android.content.res.Resources.NotFoundException
import android.graphics.PorterDuff
import android.util.TypedValue
import android.widget.ImageView
import androidx.annotation.AnyRes
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.databinding.BindingAdapter
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.RecyclerView
import local.oss.chronicle.data.model.Chapter
import okhttp3.internal.toHexString
import timber.log.Timber

@BindingAdapter("chapterList")
fun bindChapterList(
    recyclerView: RecyclerView,
    chapters: List<Chapter>?,
) {
    val adapter = findChapterListAdapter(recyclerView.adapter)
        ?: throw IllegalStateException(
            "chapterList binding requires a ChapterListAdapter, " +
                "directly or within a ConcatAdapter",
        )
    adapter.submitChapters(chapters ?: emptyList())
}

/**
 * Finds the chapter adapter used by the chapterList binding.
 *
 * The currently-playing screen composes bookmarks and chapters with a
 * [ConcatAdapter], while the audiobook-details screen uses the chapter
 * adapter directly. Keep this lookup recursive so the binding remains valid
 * if another composed section is added later.
 */
internal fun findChapterListAdapter(
    adapter: RecyclerView.Adapter<*>?,
): ChapterListAdapter? =
    when (adapter) {
        is ChapterListAdapter -> adapter
        is ConcatAdapter -> adapter.adapters
            .asSequence()
            .mapNotNull(::findChapterListAdapter)
            .firstOrNull()
        else -> null
    }

@BindingAdapter("android:src")
fun bindImageDrawableSource(
    imageView: ImageView,
    @DrawableRes drawableRes: Int,
) {
    imageView.setImageResource(drawableRes)
}

@BindingAdapter("tint")
fun bindTintResource(
    imageView: ImageView,
    @AnyRes colorRes: Int,
) {
    if (colorRes != 0) {
        try {
            val resolved = TypedValue()
            val color =
                if (imageView.context.theme.resolveAttribute(colorRes, resolved, true)) {
                    if (resolved.resourceId != 0) {
                        ContextCompat.getColor(imageView.context, resolved.resourceId)
                    } else {
                        resolved.data
                    }
                } else {
                    ContextCompat.getColor(imageView.context, colorRes)
                }
            imageView.setColorFilter(
                color,
                PorterDuff.Mode.SRC_IN,
            )
        } catch (rnf: NotFoundException) {
            Timber.e("Could not bind tint with res: 0x${colorRes.toHexString()}")
        }
    }
}
