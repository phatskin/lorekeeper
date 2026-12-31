package local.oss.chronicle.features.currentlyplaying

import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import local.oss.chronicle.R
import local.oss.chronicle.data.model.Bookmark

class BookmarkAdapter(
    private val chapterTitle: (Bookmark) -> String,
    private val onClick: (Bookmark) -> Unit,
    private val onLongClick: (Bookmark, View) -> Unit,
) : ListAdapter<Bookmark, BookmarkAdapter.ViewHolder>(DIFF_CALLBACK) {
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder =
        ViewHolder(LayoutInflater.from(parent.context).inflate(R.layout.list_item_bookmark, parent, false))

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position), chapterTitle, onClick, onLongClick)
    }

    class ViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val title = itemView.findViewById<TextView>(R.id.bookmark_title)
        private val context = itemView.findViewById<TextView>(R.id.bookmark_context)

        fun bind(
            bookmark: Bookmark,
            chapterTitle: (Bookmark) -> String,
            onClick: (Bookmark) -> Unit,
            onLongClick: (Bookmark, View) -> Unit,
        ) {
            title.text = bookmark.title.ifBlank { chapterTitle(bookmark) }
            val timestamp = DateUtils.formatElapsedTime(bookmark.positionMs.coerceAtLeast(0L) / 1000L)
            val note = bookmark.note.takeIf { it.isNotBlank() }?.let { " — $it" }.orEmpty()
            context.text = "${chapterTitle(bookmark)} · $timestamp$note"
            itemView.setOnClickListener { onClick(bookmark) }
            itemView.setOnLongClickListener {
                onLongClick(bookmark, itemView)
                true
            }
        }
    }

    private companion object {
        val DIFF_CALLBACK = object : DiffUtil.ItemCallback<Bookmark>() {
            override fun areItemsTheSame(oldItem: Bookmark, newItem: Bookmark): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: Bookmark, newItem: Bookmark): Boolean =
                oldItem == newItem
        }
    }
}
