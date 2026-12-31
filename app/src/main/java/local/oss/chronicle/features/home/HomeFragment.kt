package local.oss.chronicle.features.home

import android.os.Bundle
import android.view.*
import android.widget.Toast
import android.widget.Toast.LENGTH_SHORT
import androidx.appcompat.widget.SearchView
import androidx.core.view.MenuHost
import androidx.core.view.MenuProvider
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModelProvider
import local.oss.chronicle.R
import local.oss.chronicle.application.MainActivity
import local.oss.chronicle.data.local.PrefsRepo
import local.oss.chronicle.data.local.PrefsRepo.Companion.BOOK_COVER_STYLE_SQUARE
import local.oss.chronicle.data.local.PrefsRepo.Companion.VIEW_STYLE_COVER_GRID
import local.oss.chronicle.data.model.Audiobook
import local.oss.chronicle.data.sources.plex.PlexConfig
import local.oss.chronicle.databinding.FragmentHomeBinding
import local.oss.chronicle.features.library.AudiobookAdapter
import local.oss.chronicle.features.library.AudiobookSearchAdapter
import local.oss.chronicle.features.library.LibraryFragment.AudiobookClick
import local.oss.chronicle.features.currentlyplaying.CurrentlyPlaying
import local.oss.chronicle.features.download.DownloadMenuAction
import local.oss.chronicle.features.download.AudiobookContextMenu
import local.oss.chronicle.features.download.DownloadCancellationDialog
import local.oss.chronicle.features.download.DownloadRemovalDialog
import local.oss.chronicle.features.download.PlaybackMenuAction
import local.oss.chronicle.features.download.PlaybackMenuActionExecutor
import local.oss.chronicle.features.download.PlaybackMenuActionProjection
import local.oss.chronicle.features.player.MediaServiceConnection
import local.oss.chronicle.navigation.Navigator
import kotlinx.coroutines.ExperimentalCoroutinesApi
import javax.inject.Inject

@OptIn(ExperimentalCoroutinesApi::class)
class HomeFragment : Fragment() {
    @Inject
    lateinit var viewModelFactory: HomeViewModel.Factory

    private lateinit var viewModel: HomeViewModel

    @Inject
    lateinit var prefsRepo: PrefsRepo

    @Inject
    lateinit var navigator: Navigator

    @Inject
    lateinit var plexConfig: PlexConfig

    @Inject
    lateinit var currentlyPlaying: CurrentlyPlaying

    @Inject
    lateinit var mediaServiceConnection: MediaServiceConnection

    override fun onCreate(savedInstanceState: Bundle?) {
        (requireActivity() as MainActivity).activityComponent!!.inject(this)
        super.onCreate(savedInstanceState)
        viewModel = ViewModelProvider(this, viewModelFactory).get(HomeViewModel::class.java)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View? {
        val binding = FragmentHomeBinding.inflate(inflater, container, false)

        binding.lifecycleOwner = viewLifecycleOwner
        binding.viewModel = viewModel
        binding.plexConfig = plexConfig

        binding.recentlyAddedRecyclerview.adapter = makeAudiobookAdapter()
        binding.recentlyAddedRecyclerview.itemAnimator?.changeDuration = 0
        binding.onDeckRecyclerview.adapter = makeAudiobookAdapter(includeContinueListeningAction = true)
        binding.onDeckRecyclerview.itemAnimator?.changeDuration = 0
        binding.activeDownloadsRecyclerview.adapter = makeAudiobookAdapter()
        binding.activeDownloadsRecyclerview.itemAnimator?.changeDuration = 0
        binding.downloadedRecyclerview.adapter = makeAudiobookAdapter()
        binding.downloadedRecyclerview.itemAnimator?.changeDuration = 0
        binding.searchResultsList.adapter =
            AudiobookSearchAdapter(
                object : AudiobookClick {
                    override fun onClick(audiobook: Audiobook) {
                        openAudiobookDetails(audiobook)
                    }
                },
                audiobookLongClick = { audiobook, anchor ->
                    showAudiobookContextMenu(audiobook, anchor)
                },
            )

        binding.swipeToRefresh.setOnRefreshListener {
            viewModel.refreshData()
        }

        viewModel.isRefreshing.observe(
            viewLifecycleOwner,
            Observer {
                binding.swipeToRefresh.isRefreshing = it
            },
        )

        viewModel.messageForUser.observe(
            viewLifecycleOwner,
            Observer {
                if (!it.hasBeenHandled) {
                    Toast.makeText(context, it.getContentIfNotHandled(), LENGTH_SHORT).show()
                }
            },
        )

        viewModel.downloadStates.observe(viewLifecycleOwner) { states ->
            listOf(
                binding.activeDownloadsRecyclerview,
                binding.recentlyAddedRecyclerview,
                binding.onDeckRecyclerview,
                binding.downloadedRecyclerview,
            ).forEach { recyclerView ->
                (recyclerView.adapter as? AudiobookAdapter)?.setDownloadStates(states)
            }
        }

        binding.connectionBanner.onRetry = viewModel::retryConnection
        plexConfig.connectionStatus.observe(viewLifecycleOwner) { status ->
            binding.connectionBanner.render(status)
        }

        (activity as MainActivity).setSupportActionBar(binding.toolbar)

        return binding.root
    }

    override fun onViewCreated(
        view: View,
        savedInstanceState: Bundle?,
    ) {
        super.onViewCreated(view, savedInstanceState)

        val menuHost: MenuHost = requireActivity()
        menuHost.addMenuProvider(
            object : MenuProvider {
                override fun onCreateMenu(
                    menu: Menu,
                    menuInflater: MenuInflater,
                ) {
                    menuInflater.inflate(R.menu.home_menu, menu)
                    val searchView = menu.findItem(R.id.search).actionView as SearchView
                    val searchItem = menu.findItem(R.id.search)

                    searchItem.setOnActionExpandListener(
                        object : MenuItem.OnActionExpandListener {
                            override fun onMenuItemActionExpand(item: MenuItem): Boolean {
                                viewModel.setSearchActive(true)
                                return true
                            }

                            override fun onMenuItemActionCollapse(item: MenuItem): Boolean {
                                viewModel.setSearchActive(false)
                                return true
                            }
                        },
                    )

                    searchView.setOnQueryTextListener(
                        object : SearchView.OnQueryTextListener {
                            override fun onQueryTextSubmit(query: String?): Boolean {
                                return true
                            }

                            override fun onQueryTextChange(newText: String?): Boolean {
                                if (newText != null) {
                                    viewModel.search(newText)
                                }
                                return true
                            }
                        },
                    )
                }

                override fun onMenuItemSelected(menuItem: MenuItem): Boolean {
                    return when (menuItem.itemId) {
                        R.id.search -> true
                        else -> false
                    }
                }
            },
            viewLifecycleOwner,
            Lifecycle.State.RESUMED,
        )
    }

    private fun makeAudiobookAdapter(
        includeContinueListeningAction: Boolean = false,
    ): AudiobookAdapter {
        return AudiobookAdapter(
            initialViewStyle = VIEW_STYLE_COVER_GRID,
            isVertical = false,
            isSquare = prefsRepo.bookCoverStyle == BOOK_COVER_STYLE_SQUARE,
            audiobookClick =
                object : AudiobookClick {
                    override fun onClick(audiobook: Audiobook) {
                        openAudiobookDetails(audiobook)
                    }
                },
            audiobookLongClick = { audiobook, anchor ->
                showAudiobookContextMenu(audiobook, anchor, includeContinueListeningAction)
            },
        )
    }

    private fun showAudiobookContextMenu(
        audiobook: Audiobook,
        anchor: View,
        includeContinueListeningAction: Boolean = false,
    ) {
        AudiobookContextMenu.show(
            context = requireContext(),
            anchor = anchor,
            audiobook = audiobook,
            downloadState = viewModel.downloadStates.value?.get(audiobook.id),
            playbackAction = playbackMenuAction(audiobook),
            onPlaybackAction = ::performPlaybackMenuAction,
            onDownloadAction = { selectedAudiobook, action ->
                if (action == DownloadMenuAction.REMOVE_DOWNLOAD) {
                    confirmRemoveDownload(selectedAudiobook)
                } else if (action == DownloadMenuAction.CANCEL_DOWNLOAD) {
                    confirmCancelDownload(selectedAudiobook)
                } else {
                    viewModel.performDownloadMenuAction(selectedAudiobook, action)
                }
            },
            onRemoveFromContinueListening = if (includeContinueListeningAction) {
                { viewModel.removeFromContinueListening(audiobook.id) }
            } else {
                null
            },
        )
    }

    private fun playbackMenuAction(audiobook: Audiobook): PlaybackMenuAction =
        PlaybackMenuActionProjection.forBook(
            bookId = audiobook.id,
            selectedBookId = currentlyPlaying.currentBook()?.id,
            playbackState = mediaServiceConnection.playbackState.value?.state
                ?: android.support.v4.media.session.PlaybackStateCompat.STATE_NONE,
        )

    private fun performPlaybackMenuAction(
        audiobook: Audiobook,
        action: PlaybackMenuAction,
    ) {
        PlaybackMenuActionExecutor.execute(
            audiobook = audiobook,
            action = action,
            mediaServiceConnection = mediaServiceConnection,
            offlineMode = viewModel.offlineMode.value == true || !plexConfig.isNetworkAvailable,
            onUnavailable = {
                Toast.makeText(requireContext(), R.string.playback_command_unavailable, LENGTH_SHORT).show()
            },
        )
    }

    private fun confirmRemoveDownload(audiobook: Audiobook) {
        DownloadRemovalDialog.show(
            context = requireContext(),
            audiobook = audiobook,
            currentlyPlaying = currentlyPlaying,
            mediaServiceConnection = mediaServiceConnection,
        ) {
            viewModel.removeDownload(audiobook.id)
        }
    }

    private fun confirmCancelDownload(audiobook: Audiobook) {
        DownloadCancellationDialog.show(requireContext()) {
            viewModel.performDownloadMenuAction(audiobook, DownloadMenuAction.CANCEL_DOWNLOAD)
        }
    }

    fun openAudiobookDetails(audiobook: Audiobook) {
        navigator.showDetails(audiobook.id, audiobook.title, audiobook.isCached)
    }

    companion object {
        const val TAG: String = "home tag"

        @JvmStatic
        fun newInstance() = HomeFragment()
    }
}
