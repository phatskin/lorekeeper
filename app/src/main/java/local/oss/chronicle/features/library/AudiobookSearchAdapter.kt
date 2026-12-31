package local.oss.chronicle.features.library

import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.View
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import local.oss.chronicle.data.model.Audiobook
import local.oss.chronicle.databinding.ListItemSearchResultAudiobookBinding
import local.oss.chronicle.features.library.LibraryFragment.AudiobookClick

class AudiobookSearchAdapter(
    private val audiobookClick: AudiobookClick,
    private val audiobookLongClick: ((Audiobook, View) -> Unit)? = null,
) : ListAdapter<Audiobook, AudiobookSearchAdapter.ViewHolder>(
    AudiobookDiffCallback(),
) {
    private var serverConnected: Boolean = false

    override fun onCreateViewHolder(
        parent: ViewGroup,
        viewType: Int,
    ): ViewHolder {
        return ViewHolder.from(parent)
    }

    override fun onBindViewHolder(
        holder: ViewHolder,
        position: Int,
    ) {
        holder.bind(getItem(position), audiobookClick, serverConnected, audiobookLongClick)
    }

    fun setServerConnected(serverConnected: Boolean) {
        if (this.serverConnected == serverConnected) return
        this.serverConnected = serverConnected
        // Artwork binding must not be restarted for a connection-state-only change.
    }

    class ViewHolder private constructor(val binding: ListItemSearchResultAudiobookBinding) :
        RecyclerView.ViewHolder(binding.root) {
            fun bind(
                audiobook: Audiobook,
                searchResultClick: AudiobookClick,
                isConnected: Boolean,
                audiobookLongClick: ((Audiobook, View) -> Unit)?,
            ) {
                binding.audiobook = audiobook
                binding.searchResultClick = searchResultClick
                binding.serverConnected = isConnected
                binding.executePendingBindings()
                AudiobookLongPress.install(binding.root, audiobook, audiobookLongClick)
            }

            companion object {
                fun from(viewGroup: ViewGroup): ViewHolder {
                    val inflater = LayoutInflater.from(viewGroup.context)
                    val binding =
                        ListItemSearchResultAudiobookBinding.inflate(inflater, viewGroup, false)
                    return ViewHolder(binding)
                }
            }
        }
}
