package local.oss.chronicle.features.bookdetails

import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import local.oss.chronicle.R
import local.oss.chronicle.data.model.Chapter
import local.oss.chronicle.data.model.MediaItemTrack
import local.oss.chronicle.databinding.DialogStoryCompletionPickerBinding
import local.oss.chronicle.features.storycompletion.LogicalStoryChapter
import local.oss.chronicle.features.storycompletion.StoryCompletionCalculator
import local.oss.chronicle.features.storycompletion.StoryCompletionMode
import local.oss.chronicle.features.storycompletion.StoryCompletionPreference

/** The shared, presentation-only editor for a book's story completion endpoint. */
data class StoryCompletionEditorState(
    val chapters: List<Chapter>,
    val tracks: List<MediaItemTrack>,
    val preference: StoryCompletionPreference?,
    val onReset: () -> Unit,
    val onChapterSelected: (Chapter) -> Unit,
    val onTimestampSelected: (Long) -> Unit,
)

object StoryCompletionEditor {
    fun show(
        fragment: Fragment,
        state: StoryCompletionEditorState,
    ): AlertDialog {
        val binding = DialogStoryCompletionPickerBinding.inflate(fragment.layoutInflater)
        val choices = StoryCompletionCalculator.logicalChapterChoices(state.chapters, state.tracks)
        lateinit var dialog: AlertDialog
        val adapter = StoryCompletionChapterAdapter { selectedChapter ->
            binding.storyCompletionFullOption.isChecked = false
            binding.selectedChapterLabel = selectedChapterLabel(fragment, selectedChapter)
        }

        binding.storyCompletionChapterList.layoutManager = LinearLayoutManager(fragment.requireContext())
        val density = fragment.resources.displayMetrics.density
        binding.storyCompletionChapterList.layoutParams = binding.storyCompletionChapterList.layoutParams.apply {
            height = (fragment.resources.displayMetrics.heightPixels * 0.32f).toInt()
                .coerceIn((160 * density).toInt(), (320 * density).toInt())
        }
        binding.storyCompletionChapterList.adapter = adapter
        adapter.submitList(choices)

        val savedIdentity = state.preference
            ?.takeIf { it.mode == StoryCompletionMode.CHAPTER }
            ?.chapterIdentity
        adapter.setSelectedIdentity(savedIdentity)
        val savedChapter = choices.firstOrNull { it.identity == savedIdentity }
        binding.storyCompletionFullOption.isChecked = savedChapter == null
        binding.selectedChapterLabel = savedChapter?.let { selectedChapterLabel(fragment, it) }
            ?: choices.takeIf { it.isEmpty() }
                ?.let { fragment.getString(R.string.story_completion_no_chapters) }
                .orEmpty()

        binding.storyCompletionFullOption.setOnClickListener {
            adapter.setSelectedIdentity(null)
            binding.selectedChapterLabel = ""
        }
        binding.storyCompletionTimestampButton.setOnClickListener {
            showTimestampInput(fragment) {
                state.onTimestampSelected(it)
                dialog.dismiss()
            }
        }
        binding.storyCompletionSaveButton.setOnClickListener {
            val selected = choices.firstOrNull { it.identity == adapter.selectedIdentity() }
            if (binding.storyCompletionFullOption.isChecked || selected == null) {
                state.onReset()
            } else {
                state.onChapterSelected(selected.representative)
            }
            dialog.dismiss()
        }

        dialog = MaterialAlertDialogBuilder(fragment.requireContext())
            .setTitle(R.string.story_completion_picker_prompt)
            .setView(binding.root)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.show()
        return dialog
    }

    private fun showTimestampInput(
        fragment: Fragment,
        onTimestampSelected: (Long) -> Unit,
    ) {
        val input = EditText(fragment.requireContext()).apply {
            hint = fragment.getString(R.string.story_completion_timestamp_hint)
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
        }
        MaterialAlertDialogBuilder(fragment.requireContext())
            .setTitle(R.string.story_completion_timestamp)
            .setMessage(R.string.story_completion_explanation)
            .setView(input)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                StoryCompletionCalculator.parseTimestampMs(input.text.toString())?.let(onTimestampSelected)
                    ?: Toast.makeText(
                        fragment.requireContext(),
                        R.string.story_completion_invalid_timestamp,
                        Toast.LENGTH_SHORT,
                    ).show()
            }
            .show()
    }

    private fun selectedChapterLabel(
        fragment: Fragment,
        chapter: LogicalStoryChapter,
    ): String {
        val number = if (chapter.discNumber > 1) {
            "${chapter.discNumber}.${chapter.index}"
        } else {
            chapter.index.toString()
        }
        return fragment.getString(R.string.story_completion_selected_label, "$number. ${chapter.title}")
    }
}
