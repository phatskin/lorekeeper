package local.oss.chronicle.features.bookdetails

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import local.oss.chronicle.databinding.ListItemStoryCompletionChapterBinding
import local.oss.chronicle.features.storycompletion.LogicalStoryChapter

class StoryCompletionChapterAdapter(
    private val onSelected: (LogicalStoryChapter) -> Unit,
) : RecyclerView.Adapter<StoryCompletionChapterAdapter.ViewHolder>() {
    private var items: List<LogicalStoryChapter> = emptyList()
    private var selectedIdentity: String? = null

    fun submitList(items: List<LogicalStoryChapter>) {
        this.items = items
        notifyDataSetChanged()
    }

    fun setSelectedIdentity(identity: String?) {
        selectedIdentity = identity
        notifyDataSetChanged()
    }

    fun selectedIdentity(): String? = selectedIdentity

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder = ViewHolder(
        ListItemStoryCompletionChapterBinding.inflate(LayoutInflater.from(parent.context), parent, false),
    )

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(items[position], items[position].identity == selectedIdentity)
    }

    override fun getItemCount(): Int = items.size

    inner class ViewHolder(
        private val binding: ListItemStoryCompletionChapterBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: LogicalStoryChapter, selected: Boolean) {
            binding.chapter = item
            binding.selected = selected
            binding.root.setOnClickListener {
                // The row is the RadioButton itself. One listener handles both a row tap
                // and a tap on the radio control; dispatching performClick() here would
                // re-enter this same listener recursively.
                val position = bindingAdapterPosition
                val currentItem = items.getOrNull(position)
                    ?: item.takeIf { items.any { candidate -> candidate.identity == item.identity } }
                    ?: return@setOnClickListener
                selectedIdentity = currentItem.identity
                onSelected(currentItem)
                notifyDataSetChanged()
            }
            binding.executePendingBindings()
        }
    }
}
