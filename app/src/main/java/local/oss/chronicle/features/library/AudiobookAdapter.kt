package local.oss.chronicle.features.library

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import local.oss.chronicle.data.local.PrefsRepo.Companion.VIEW_STYLE_COVER_GRID
import local.oss.chronicle.data.local.PrefsRepo.Companion.VIEW_STYLE_DETAILS_LIST
import local.oss.chronicle.data.local.PrefsRepo.Companion.VIEW_STYLE_TEXT_LIST
import local.oss.chronicle.data.model.Audiobook
import local.oss.chronicle.features.download.DownloadState
import local.oss.chronicle.databinding.GridItemAudiobookBinding
import local.oss.chronicle.databinding.ListItemAudiobookTextOnlyBinding
import local.oss.chronicle.databinding.ListItemAudiobookWithDetailsBinding

class AudiobookAdapter(
    initialViewStyle: String,
    private val isVertical: Boolean,
    private val isSquare: Boolean,
    private val audiobookClick: LibraryFragment.AudiobookClick,
    private val audiobookLongClick: ((Audiobook, View) -> Unit)? = null,
) : ListAdapter<Audiobook, RecyclerView.ViewHolder>(AudiobookDiffCallback()) {
    private val COVER_GRID = 1
    private val TEXT_ONLY = 2
    private val DETAILS = 3
    var viewStyle: String = initialViewStyle
        set(value) {
            viewStyleInt =
                when (value) {
                    VIEW_STYLE_COVER_GRID -> COVER_GRID
                    VIEW_STYLE_TEXT_LIST -> TEXT_ONLY
                    VIEW_STYLE_DETAILS_LIST -> DETAILS
                    else -> throw IllegalStateException("Unknown view style")
                }
            notifyDataSetChanged()
            field = value
        }
    private var viewStyleInt: Int =
        when (initialViewStyle) {
            VIEW_STYLE_COVER_GRID -> COVER_GRID
            VIEW_STYLE_TEXT_LIST -> TEXT_ONLY
            VIEW_STYLE_DETAILS_LIST -> DETAILS
            else -> throw IllegalStateException("Unknown view style")
        }

    private var serverConnected: Boolean = false
    private var downloadStates: Map<String, DownloadState> = emptyMap()
    private var attachedRecyclerView: RecyclerView? = null

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        attachedRecyclerView = recyclerView
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        if (attachedRecyclerView === recyclerView) attachedRecyclerView = null
        super.onDetachedFromRecyclerView(recyclerView)
    }

    override fun getItemId(position: Int): Long {
        return getItem(position).id.toLong()
    }

    override fun getItemViewType(position: Int): Int {
        return viewStyleInt
    }

    override fun onCreateViewHolder(
        parent: ViewGroup,
        viewType: Int,
    ): RecyclerView.ViewHolder {
        return when (viewType) {
            COVER_GRID -> ViewHolder.from(parent, isVertical, isSquare)
            TEXT_ONLY -> TextOnlyViewHolder.from(parent)
            DETAILS -> DetailsStyleViewHolder.from(parent, isSquare)
            else -> throw IllegalStateException("Unknown view type")
        }
    }

    override fun onBindViewHolder(
        holder: RecyclerView.ViewHolder,
        position: Int,
    ) {
        when (holder) {
            is ViewHolder -> {
                holder.bind(
                    getItem(position),
                    audiobookClick,
                    serverConnected,
                    downloadStates[getItem(position).id],
                    audiobookLongClick,
                )
            }
            is TextOnlyViewHolder -> {
                holder.bind(getItem(position), audiobookClick, audiobookLongClick)
            }
            is DetailsStyleViewHolder -> {
                holder.bind(getItem(position), audiobookClick, serverConnected, isSquare, audiobookLongClick)
            }
            else -> throw IllegalStateException("Unknown view type")
        }
    }

    fun setServerConnected(serverConnected: Boolean) {
        if (this.serverConnected == serverConnected) return
        this.serverConnected = serverConnected
        // Connection state is only an input to artwork URL resolution. Rebinding the entire
        // adapter here restarts visible Fresco requests and replaces loaded covers with their
        // placeholders while Plex connectivity is recovering.
    }

    fun setDownloadStates(downloadStates: Map<String, DownloadState>) {
        if (this.downloadStates == downloadStates) return
        val changedBookIds = AudiobookDownloadStateDiff.changedBookIds(this.downloadStates, downloadStates)
        this.downloadStates = downloadStates
        // Progress updates are frequent. Rebinding the entire list invalidates PopupMenu anchors
        // and can make a long-press menu disappear while the user is choosing an action. Update
        // visible grid holders in place and use a payload only for off-screen grid items.
        if (viewStyleInt != COVER_GRID) return
        val recyclerView = attachedRecyclerView
        changedBookIds.forEach { bookId ->
            val position = currentList.indexOfFirst { it.id == bookId }
            if (position < 0) return@forEach
            val holder = recyclerView?.findViewHolderForAdapterPosition(position)
            if (holder is ViewHolder) {
                holder.updateDownloadState(downloadStates[bookId])
            } else if (recyclerView != null) {
                notifyItemChanged(position, DOWNLOAD_STATE_PAYLOAD)
            }
        }
    }

    override fun onBindViewHolder(
        holder: RecyclerView.ViewHolder,
        position: Int,
        payloads: MutableList<Any>,
    ) {
        if (payloads.contains(PROGRESS_PAYLOAD)) {
            when (holder) {
                is ViewHolder -> holder.updateProgress(getItem(position))
                is DetailsStyleViewHolder -> holder.updateProgress(getItem(position))
            }
            return
        }
        if (payloads.contains(DOWNLOAD_STATE_PAYLOAD) && holder is ViewHolder) {
            holder.updateDownloadState(downloadStates[getItem(position).id])
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    class ViewHolder(
        val binding: GridItemAudiobookBinding,
        private val isVertical: Boolean,
        private val isSquare: Boolean,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(
            audiobook: Audiobook,
            audiobookClick: LibraryFragment.AudiobookClick,
            serverConnected: Boolean,
            downloadState: DownloadState?,
            audiobookLongClick: ((Audiobook, View) -> Unit)?,
        ) {
            binding.isSquare = isSquare
            binding.audiobook = audiobook
            binding.isVertical = isVertical
            binding.audiobookClick = audiobookClick
            binding.serverConnected = serverConnected
            binding.bookDownloadState = downloadState
            binding.executePendingBindings()
            AudiobookLongPress.install(binding.root, audiobook, audiobookLongClick)
        }

        fun updateDownloadState(downloadState: DownloadState?) {
            binding.bookDownloadState = downloadState
            binding.executePendingBindings()
        }

        fun updateProgress(audiobook: Audiobook) {
            binding.bookProgress.progress = audiobook.progress.toInt()
            binding.bookProgress.visibility =
                if (audiobook.progress > 0L) View.VISIBLE else View.GONE
        }

        companion object {
            fun from(
                viewGroup: ViewGroup,
                isVertical: Boolean,
                isSquare: Boolean,
            ): ViewHolder {
                val inflater = LayoutInflater.from(viewGroup.context)
                val binding = GridItemAudiobookBinding.inflate(inflater, viewGroup, false)
                return ViewHolder(binding, isVertical, isSquare)
            }
        }
    }

    class TextOnlyViewHolder(val binding: ListItemAudiobookTextOnlyBinding) :
        RecyclerView.ViewHolder(binding.root) {
        fun bind(
            audiobook: Audiobook,
            audiobookClick: LibraryFragment.AudiobookClick,
            audiobookLongClick: ((Audiobook, View) -> Unit)?,
        ) {
            binding.audiobook = audiobook
            binding.audiobookClick = audiobookClick
            binding.executePendingBindings()
            AudiobookLongPress.install(binding.root, audiobook, audiobookLongClick)
        }

        companion object {
            fun from(viewGroup: ViewGroup): TextOnlyViewHolder {
                val inflater = LayoutInflater.from(viewGroup.context)
                val binding =
                    ListItemAudiobookTextOnlyBinding.inflate(inflater, viewGroup, false)
                return TextOnlyViewHolder(binding)
            }
        }
    }

    internal companion object {
        const val DOWNLOAD_STATE_PAYLOAD = "download-state"
        const val PROGRESS_PAYLOAD = "book-progress"
    }
}

internal object AudiobookDownloadStateDiff {
    fun changedBookIds(
        oldStates: Map<String, DownloadState>,
        newStates: Map<String, DownloadState>,
    ): Set<String> = (oldStates.keys + newStates.keys).filter { oldStates[it] != newStates[it] }.toSet()
}

class DetailsStyleViewHolder(
    val binding: ListItemAudiobookWithDetailsBinding,
    val isSquare: Boolean,
) : RecyclerView.ViewHolder(binding.root) {
    fun bind(
        audiobook: Audiobook,
        audiobookClick: LibraryFragment.AudiobookClick,
        serverConnected: Boolean,
        isSquare: Boolean,
        audiobookLongClick: ((Audiobook, View) -> Unit)?,
    ) {
        binding.isSquare = isSquare
        binding.audiobook = audiobook
        binding.audiobookClick = audiobookClick
        binding.serverConnected = serverConnected
        binding.executePendingBindings()
        AudiobookLongPress.install(binding.root, audiobook, audiobookLongClick)
    }

    fun updateProgress(audiobook: Audiobook) {
        binding.bookProgress.progress = audiobook.progress.toInt()
        binding.bookProgress.visibility =
            if (audiobook.progress > 0L) View.VISIBLE else View.GONE
    }

    companion object {
        fun from(
            viewGroup: ViewGroup,
            isSquare: Boolean,
        ): DetailsStyleViewHolder {
            val inflater = LayoutInflater.from(viewGroup.context)
            val binding =
                ListItemAudiobookWithDetailsBinding.inflate(inflater, viewGroup, false)
            return DetailsStyleViewHolder(binding, isSquare)
        }
    }
}

class AudiobookDiffCallback : DiffUtil.ItemCallback<Audiobook>() {
    override fun areItemsTheSame(
        oldItem: Audiobook,
        newItem: Audiobook,
    ): Boolean {
        return oldItem.id == newItem.id
    }

    /** Changes which require a redraw of the view */
    override fun areContentsTheSame(
        oldItem: Audiobook,
        newItem: Audiobook,
    ): Boolean {
        return oldItem.thumb == newItem.thumb && oldItem.title == newItem.title &&
            oldItem.author == newItem.author && oldItem.isCached == newItem.isCached &&
            oldItem.progress == newItem.progress
    }

    override fun getChangePayload(
        oldItem: Audiobook,
        newItem: Audiobook,
    ): Any? {
        val progressOnly = oldItem.copy(progress = newItem.progress) == newItem
        return if (progressOnly && oldItem.progress != newItem.progress) {
            AudiobookAdapter.PROGRESS_PAYLOAD
        } else {
            null
        }
    }
}
