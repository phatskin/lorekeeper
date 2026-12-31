package local.oss.chronicle.features.currentlyplaying

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.os.Bundle
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.Toast
import android.widget.Toast.LENGTH_SHORT
import androidx.appcompat.widget.PopupMenu
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import com.google.android.material.slider.Slider
import androidx.recyclerview.widget.LinearLayoutManager
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import local.oss.chronicle.application.MainActivity
import local.oss.chronicle.R
import local.oss.chronicle.application.MainActivityViewModel.BottomSheetState.COLLAPSED
import local.oss.chronicle.data.model.Chapter
import local.oss.chronicle.data.sources.plex.PlexConfig
import local.oss.chronicle.databinding.FragmentCurrentlyPlayingBinding
import local.oss.chronicle.features.bookdetails.ChapterListAdapter
import local.oss.chronicle.features.bookdetails.StoryCompletionEditor
import local.oss.chronicle.features.bookdetails.StoryCompletionEditorState
import local.oss.chronicle.features.bookdetails.TrackClickListener
import local.oss.chronicle.features.player.SleepTimer
import local.oss.chronicle.features.player.SleepTimer.SleepTimerAction
import local.oss.chronicle.features.player.AudioStutterDiagnosticsRegistry
import local.oss.chronicle.features.player.AudioStutterDiagnosticsStore
import local.oss.chronicle.util.observeEvent
import local.oss.chronicle.views.ChronicleModalDialog
import local.oss.chronicle.views.ModalBottomSheetSpeedChooser
import timber.log.Timber
import javax.inject.Inject

/** Responsible for playback controls and displaying the currently playing media */
@ExperimentalCoroutinesApi
class CurrentlyPlayingFragment : Fragment() {
    private lateinit var currentlyPlayingInterface: MainActivity.CurrentlyPlayingInterface
    private var bookmarkPanelDialog: android.app.Dialog? = null
    private var sleepTimerPauseDialog: android.app.Dialog? = null
    private var storyCompletionDialog: android.app.Dialog? = null

    @Inject
    lateinit var plexConfig: PlexConfig

    @Inject
    lateinit var viewModelFactory: CurrentlyPlayingViewModel.Factory

    @Inject
    lateinit var localBroadcastManager: LocalBroadcastManager

    private val viewModel: CurrentlyPlayingViewModel by lazy {
        ViewModelProvider(this, viewModelFactory).get(CurrentlyPlayingViewModel::class.java)
    }

    companion object {
        fun newInstance() = CurrentlyPlayingFragment()
    }

    override fun onAttach(context: Context) {
        currentlyPlayingInterface = (context as MainActivity).getCurrentlyPlayingInterface()
        context.activityComponent!!.inject(this)
        super.onAttach(context as Context)
    }

    override fun onStart() {
        super.onStart()
        localBroadcastManager.registerReceiver(
            viewModel.onUpdateSleepTimer,
            IntentFilter(SleepTimer.ACTION_SLEEP_TIMER_STATE),
        )
        localBroadcastManager.sendBroadcast(
            Intent(SleepTimer.ACTION_SLEEP_TIMER_CHANGE).apply {
                putExtra(SleepTimer.ARG_SLEEP_TIMER_ACTION, SleepTimerAction.QUERY)
                putExtra(SleepTimer.ARG_SLEEP_TIMER_DURATION_MILLIS, 0L)
            },
        )
    }

    override fun onStop() {
        localBroadcastManager.unregisterReceiver(viewModel.onUpdateSleepTimer)
        sleepTimerPauseDialog?.dismiss()
        sleepTimerPauseDialog = null
        super.onStop()
    }

    private fun showSleepTimerPauseDialog(remainingMillis: Long) {
        val remaining = DateUtils.formatElapsedTime((remainingMillis.coerceAtLeast(0L) / 1000L))
        sleepTimerPauseDialog = ChronicleModalDialog.show(
            context = requireContext(),
            title = getString(R.string.sleep_timer_paused_title),
            message = getString(R.string.sleep_timer_paused_message, remaining),
            positiveText = getString(R.string.sleep_timer_maintain_remaining),
            negativeText = getString(R.string.sleep_timer_cancel),
            onNegative = { dialog ->
                sendSleepTimerAction(SleepTimerAction.PAUSE_CANCEL)
                dialog.dismiss()
            },
            onPositive = { dialog ->
                sendSleepTimerAction(SleepTimerAction.PAUSE_MAINTAIN)
                dialog.dismiss()
            },
        ).also { dialog ->
            dialog.setOnDismissListener {
                if (sleepTimerPauseDialog === dialog) sleepTimerPauseDialog = null
            }
        }
    }

    private fun sendSleepTimerAction(action: SleepTimerAction) {
        localBroadcastManager.sendBroadcast(
            Intent(SleepTimer.ACTION_SLEEP_TIMER_CHANGE).apply {
                putExtra(SleepTimer.ARG_SLEEP_TIMER_ACTION, action)
                putExtra(SleepTimer.ARG_SLEEP_TIMER_DURATION_MILLIS, 0L)
            },
        )
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        // Activity and context are non-null on view creation. This informs lint about that
        val binding = FragmentCurrentlyPlayingBinding.inflate(inflater, container, false)

        viewModel.showUserMessage.observeEvent(viewLifecycleOwner) { message ->
            Toast.makeText(context, message, LENGTH_SHORT).show()
        }

        viewModel.sleepTimerPauseDecision.observeEvent(viewLifecycleOwner) { remainingMillis ->
            if (sleepTimerPauseDialog == null) showSleepTimerPauseDialog(remainingMillis)
        }

        viewModel.isPlaying.observe(viewLifecycleOwner) { playing ->
            if (playing == true) {
                sleepTimerPauseDialog?.dismiss()
                sleepTimerPauseDialog = null
            }
        }

        binding.viewModel = viewModel
        binding.plexConfig = plexConfig
        binding.lifecycleOwner = viewLifecycleOwner
        binding.detailsToolbar.title = getString(R.string.now_playing_heading)
        // The chapter timeline has no discrete stops. Removing the Material stop marker also
        // avoids the stray vertical indicator shown at the left while duration is unresolved.
        binding.chapterProgressSeekbar.trackStopIndicatorSize = 0

        val adapter =
            ChapterListAdapter(
                object : TrackClickListener {
                    override fun onClick(chapter: Chapter) {
                        viewModel.jumpToChapter(chapter.startTimeOffset, chapter.trackId)
                    }
                },
                includeChaptersHeading = true,
            )

        val bookmarkAdapter = BookmarkAdapter(
            chapterTitle = viewModel::chapterTitleForBookmark,
            onClick = viewModel::jumpToBookmark,
            onLongClick = { bookmark, anchor -> showBookmarkContextMenu(bookmark, anchor) },
        )

        binding.chapterProgressSeekbar.addOnSliderTouchListener(
            object : Slider.OnSliderTouchListener {
                override fun onStartTrackingTouch(slider: Slider) {
                    viewModel.startSliding()
                }

                override fun onStopTrackingTouch(slider: Slider) {
                    viewModel.seekTo(slider.value.toDouble() / slider.valueTo)
                }
            },
        )

        binding.chapterProgressSeekbar.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                binding.chapterProgress.text = DateUtils.formatElapsedTime(
                    StringBuilder(),
                    value.toLong() / 1000,
                )
            }
        }

        binding.chapterProgressSeekbar.setLabelFormatter { value: Float ->
            DateUtils.formatElapsedTime(
                StringBuilder(),
                value.toLong() / 1000,
            )
        }

        viewModel.activeChapter.observe(viewLifecycleOwner) { chapter ->
            Timber.i(
                "Current chapter: track=${chapter.trackId.substringAfterLast(':')} " +
                    "disc=${chapter.discNumber} chapter=${chapter.index}",
            )
            adapter.updateCurrentChapter(
                trackId = chapter.trackId,
                discNumber = chapter.discNumber,
                chapterIndex = chapter.index,
            )
        }

        binding.tracks.adapter = adapter

        binding.bookmarksButton.setOnClickListener { showBookmarkPanel() }

        val updateReturnToPlayerVisibility = {
            val visibleRect = Rect()
            val controlsVisible = binding.detailsPausePlay.getGlobalVisibleRect(visibleRect) &&
                visibleRect.height() > 0
            binding.returnToPlayer.visibility = ReturnToPlayerUi.visibility(controlsVisible)
        }
        binding.appBarLayout.addOnOffsetChangedListener { _, _ -> updateReturnToPlayerVisibility() }
        binding.root.post { updateReturnToPlayerVisibility() }
        binding.returnToPlayer.setOnClickListener {
            ReturnToPlayerUi.scrollToPlayer(binding.appBarLayout, binding.tracks)
        }

        binding.detailsToolbar.setNavigationOnClickListener {
            currentlyPlayingInterface.setBottomSheetState(COLLAPSED)
        }

        // Diagnostics remain build-variant controlled by the menu resource; Story Completion is
        // present in every variant and is handled by the same shared editor as Book Details.
        binding.detailsToolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.menu_mark_audio_stutter -> {
                    val marked = AudioStutterDiagnosticsRegistry.markManualIncident()
                    Toast.makeText(
                        requireContext(),
                        if (marked) R.string.audio_stutter_marked else R.string.audio_stutter_unavailable,
                        LENGTH_SHORT,
                    ).show()
                    true
                }
                R.id.menu_share_audio_stutter_reports -> {
                    viewLifecycleOwner.lifecycleScope.launch {
                        val reportText = withContext(Dispatchers.IO) {
                            AudioStutterDiagnosticsStore.from(requireContext()).allReportsText()
                        }
                        if (reportText.isBlank()) {
                            Toast.makeText(requireContext(), R.string.audio_stutter_no_reports, LENGTH_SHORT).show()
                        } else {
                            startActivity(
                                Intent.createChooser(
                                    Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_SUBJECT, "Lorekeeper audio stutter diagnostics")
                                        putExtra(Intent.EXTRA_TEXT, reportText)
                                    },
                                    getString(R.string.share_audio_stutter_reports),
                                ),
                            )
                        }
                    }
                    true
                }
                R.id.set_story_completion_point -> {
                    showStoryCompletionPicker()
                    true
                }
                else -> false
            }
        }

        viewModel.showModalBottomSheetSpeedChooser.observe(viewLifecycleOwner) { eventShowChooser ->
            if (!eventShowChooser.hasBeenHandled) {
                ModalBottomSheetSpeedChooser().show(
                    childFragmentManager,
                    ModalBottomSheetSpeedChooser.TAG,
                )
                eventShowChooser.getContentIfNotHandled()
            }
        }

        return binding.root
    }

    private fun showStoryCompletionPicker() {
        storyCompletionDialog?.dismiss()
        if (viewModel.audiobook.value == null) return
        storyCompletionDialog = StoryCompletionEditor.show(
            this,
            StoryCompletionEditorState(
                chapters = viewModel.chapters.value.orEmpty(),
                tracks = viewModel.tracks.value.orEmpty(),
                preference = viewModel.storyCompletionPreference.value,
                onReset = viewModel::resetStoryCompletionPoint,
                onChapterSelected = viewModel::setStoryCompletionChapter,
                onTimestampSelected = viewModel::setStoryCompletionTimestamp,
            ),
        ).also { dialog ->
            dialog.setOnDismissListener { storyCompletionDialog = null }
        }
    }

    private fun showBookmarkPanel() {
        val panel = layoutInflater.inflate(R.layout.dialog_bookmark_panel, null)
        val bookmarkList = panel.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.bookmark_list)
        val emptyState = panel.findViewById<View>(R.id.bookmark_empty_state)
        val bookmarkAdapter = BookmarkAdapter(
            chapterTitle = viewModel::chapterTitleForBookmark,
            onClick = viewModel::jumpToBookmark,
            onLongClick = { bookmark, anchor -> showBookmarkContextMenu(bookmark, anchor) },
        )
        bookmarkList.layoutManager = LinearLayoutManager(requireContext())
        bookmarkList.adapter = bookmarkAdapter
        viewModel.bookmarks.observe(viewLifecycleOwner) { bookmarks ->
            bookmarkAdapter.submitList(bookmarks)
            emptyState.visibility = if (bookmarks.isEmpty()) View.VISIBLE else View.GONE
            bookmarkList.visibility = if (bookmarks.isEmpty()) View.GONE else View.VISIBLE
        }
        panel.findViewById<View>(R.id.add_bookmark_panel_button).setOnClickListener {
            showBookmarkEditor(null)
        }

        bookmarkPanelDialog = ChronicleModalDialog.createPanel(requireContext(), panel).also { dialog ->
            dialog.setOnDismissListener { bookmarkPanelDialog = null }
            dialog.show()
        }
    }

    private fun showBookmarkEditor(existing: local.oss.chronicle.data.model.Bookmark?) {
        val content = layoutInflater.inflate(R.layout.dialog_bookmark_editor, null)
        val title = content.findViewById<EditText>(R.id.bookmark_title_input).apply {
            setText(existing?.title.orEmpty())
        }
        val note = content.findViewById<EditText>(R.id.bookmark_note_input).apply {
            setText(existing?.note.orEmpty())
        }
        ChronicleModalDialog.show(
            context = requireContext(),
            title = getString(if (existing == null) R.string.add_bookmark else R.string.edit_bookmark),
            content = content,
            positiveText = getString(R.string.save_bookmark),
        ) { dialog ->
            val positive = dialog.findViewById<com.google.android.material.button.MaterialButton>(R.id.modal_positive)
            positive?.isEnabled = false
            val accepted = if (existing == null) {
                viewModel.addCurrentBookmark(title.text.toString(), note.text.toString())
            } else {
                viewModel.updateBookmark(existing.copy(title = title.text.toString(), note = note.text.toString()))
                true
            }
            if (accepted) dialog.dismiss() else positive?.isEnabled = true
        }
    }

    private fun showBookmarkContextMenu(
        bookmark: local.oss.chronicle.data.model.Bookmark,
        anchor: View,
    ) {
        PopupMenu(requireContext(), anchor).apply {
            val removeItem = menu.add(R.string.remove_bookmark)
            setOnMenuItemClickListener {
                if (it === removeItem) {
                    showRemoveBookmarkConfirmation(bookmark)
                    true
                } else {
                    false
                }
            }
            show()
        }
    }

    private fun showRemoveBookmarkConfirmation(bookmark: local.oss.chronicle.data.model.Bookmark) {
        ChronicleModalDialog.show(
            context = requireContext(),
            title = getString(R.string.remove_bookmark_title),
            message = getString(R.string.remove_bookmark_message),
            positiveText = getString(R.string.remove_bookmark),
            destructive = true,
        ) { dialog ->
            dialog.dismiss()
            viewModel.deleteBookmark(bookmark)
        }
    }

    override fun onDestroyView() {
        bookmarkPanelDialog?.dismiss()
        bookmarkPanelDialog = null
        storyCompletionDialog?.dismiss()
        storyCompletionDialog = null
        super.onDestroyView()
    }
}
