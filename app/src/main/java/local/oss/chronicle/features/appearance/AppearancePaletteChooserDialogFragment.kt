package local.oss.chronicle.features.appearance

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.fragment.app.DialogFragment
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import local.oss.chronicle.R
import local.oss.chronicle.application.Injector
import local.oss.chronicle.data.local.PrefsRepo

/** Lightweight native previews rendered from the real semantic theme attributes. */
class AppearancePaletteChooserDialogFragment : DialogFragment() {
    override fun onCreateDialog(savedInstanceState: Bundle?): android.app.Dialog {
        val context = requireContext()
        val preferences = Injector.get().prefsRepo()
        val selectedId = selectedPaletteId(context, preferences)
        val columns = if (resources.configuration.screenWidthDp >= 600) 3 else 2
        val grid = RecyclerView(context).apply {
            layoutManager = GridLayoutManager(context, columns)
            adapter = PalettePreviewAdapter(AppearancePalettes.all, selectedId) { palette ->
                parentFragmentManager.setFragmentResult(RESULT_KEY, Bundle().apply { putString(PALETTE_ID_KEY, palette.id) })
                dismissAllowingStateLoss()
            }
            isNestedScrollingEnabled = true
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.62f).toInt().coerceAtLeast(dp(context, 280)),
            )
            contentDescription = getString(R.string.appearance_palette_chooser_content_description)
        }
        return MaterialAlertDialogBuilder(context)
            .setTitle(R.string.settings_dark_theme_label)
            .setMessage(R.string.appearance_palette_chooser_explanation)
            .setView(grid)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
    }

    private fun selectedPaletteId(context: Context, prefs: PrefsRepo): String {
        return AppearanceManager.selectedPalette(context, prefs).id
    }

    private class PalettePreviewAdapter(
        private val palettes: List<AppearancePalette>,
        private val selectedId: String,
        private val onSelected: (AppearancePalette) -> Unit,
    ) : RecyclerView.Adapter<PalettePreviewAdapter.Holder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder = Holder(createCard(parent.context))

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.bind(palettes[position], selectedId == palettes[position].id, onSelected)
        }

        override fun getItemCount(): Int = palettes.size

        private fun createCard(parentContext: Context): FrameLayout {
            return FrameLayout(parentContext).apply {
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    setMargins(dp(parentContext, 4), dp(parentContext, 4), dp(parentContext, 4), dp(parentContext, 4))
                }
            }
        }

        class Holder(private val item: FrameLayout) : RecyclerView.ViewHolder(item) {
            fun bind(palette: AppearancePalette, selected: Boolean, onSelected: (AppearancePalette) -> Unit) {
                val themed = ContextThemeWrapper(item.context, palette.themeRes)
                val canvasColor = themed.lorekeeperColor(R.attr.lorekeeperBackground)
                val surface = themed.lorekeeperColor(R.attr.lorekeeperSurface)
                val elevated = themed.lorekeeperColor(R.attr.lorekeeperElevatedSurface)
                val accent = themed.lorekeeperColor(R.attr.lorekeeperAccent)
                val primary = themed.lorekeeperColor(R.attr.lorekeeperPrimaryText)
                val secondary = themed.lorekeeperColor(R.attr.lorekeeperSecondaryText)
                val onAccent = themed.lorekeeperColor(R.attr.lorekeeperOnAccent)
                item.removeAllViews()
                val card = LinearLayout(themed).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(themed, 6), dp(themed, 6), dp(themed, 6), dp(themed, 8))
                    background = rounded(surface, if (selected) accent else themed.lorekeeperColor(R.attr.lorekeeperDivider), if (selected) 2 else 1, themed)
                    isClickable = true
                    isFocusable = true
                    minimumHeight = dp(themed, 224)
                }
                val preview = LinearLayout(themed).apply {
                    orientation = LinearLayout.VERTICAL
                    background = solid(canvasColor)
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(themed, 184))
                }
                val toolbar = TextView(themed).apply {
                    text = "Lorekeeper"
                    textSize = 8f
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(themed, 6), 0, 0, 0)
                    setTextColor(primary)
                    background = solid(surface)
                }
                preview.addView(toolbar, ViewGroup.LayoutParams.MATCH_PARENT, dp(themed, 24))
                val body = LinearLayout(themed).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(dp(themed, 7), dp(themed, 8), dp(themed, 7), dp(themed, 6))
                }
                val artwork = FrameLayout(themed).apply { background = rounded(elevated, accent, 1, themed) }
                artwork.addView(View(themed).apply { setBackgroundColor(accent) }, FrameLayout.LayoutParams(dp(themed, 5), ViewGroup.LayoutParams.MATCH_PARENT))
                body.addView(artwork, LinearLayout.LayoutParams(dp(themed, 48), dp(themed, 72)))
                val books = LinearLayout(themed).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(themed, 8), 0, 0, 0) }
                repeat(2) { index ->
                    val book = LinearLayout(themed).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(themed, 5), dp(themed, 3), dp(themed, 5), dp(themed, 3))
                        background = solid(surface)
                    }
                    book.addView(View(themed).apply { setBackgroundColor(if (index == 0) accent else elevated) }, LinearLayout.LayoutParams(dp(themed, 28), dp(themed, 4)))
                    book.addView(TextView(themed).apply { text = if (index == 0) "Book" else "Chapter"; textSize = 7f; setTextColor(if (index == 0) primary else secondary) }, ViewGroup.LayoutParams.MATCH_PARENT, dp(themed, 14))
                    books.addView(book, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(themed, 32)).apply { bottomMargin = dp(themed, 5) })
                }
                body.addView(books, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                preview.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0).apply { weight = 1f })
                preview.addView(View(themed).apply { setBackgroundColor(accent) }, LinearLayout.LayoutParams(dp(themed, 74), dp(themed, 3)).apply { leftMargin = dp(themed, 8) })
                val miniPlayer = LinearLayout(themed).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(themed, 6), 0, dp(themed, 6), 0)
                    background = solid(surface)
                }
                miniPlayer.addView(View(themed).apply { setBackgroundColor(accent) }, LinearLayout.LayoutParams(dp(themed, 18), dp(themed, 18)))
                miniPlayer.addView(TextView(themed).apply { text = "Now playing"; textSize = 7f; setTextColor(primary); setPadding(dp(themed, 6), 0, 0, 0) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                miniPlayer.addView(TextView(themed).apply { text = "▶"; textSize = 8f; setTextColor(onAccent); gravity = Gravity.CENTER; background = solid(accent) }, LinearLayout.LayoutParams(dp(themed, 22), dp(themed, 22)))
                preview.addView(miniPlayer, ViewGroup.LayoutParams.MATCH_PARENT, dp(themed, 28))
                card.addView(preview)
                card.addView(TextView(themed).apply { text = themed.getString(palette.displayNameRes); textSize = 13f; gravity = Gravity.CENTER; setTextColor(primary); setPadding(0, dp(themed, 6), 0, 0) }, ViewGroup.LayoutParams.MATCH_PARENT, dp(themed, 28))
                item.addView(card)
                if (selected) {
                    item.addView(TextView(themed).apply { text = "✓"; textSize = 12f; gravity = Gravity.CENTER; setTextColor(onAccent); background = rounded(accent, accent, 1, themed) }, FrameLayout.LayoutParams(dp(themed, 24), dp(themed, 24), Gravity.TOP or Gravity.END))
                }
                val label = themed.getString(palette.displayNameRes)
                item.contentDescription = if (selected) themed.getString(R.string.appearance_palette_selected, label) else label
                card.contentDescription = item.contentDescription
                card.setOnClickListener { onSelected(palette) }
            }

            private fun solid(color: Int) = GradientDrawable().apply { setColor(color) }
            private fun rounded(fill: Int, stroke: Int, width: Int, context: Context) = GradientDrawable().apply { setColor(fill); setStroke(width, stroke); cornerRadius = dp(context, 8).toFloat() }
        }
    }

    companion object {
        const val TAG = "AppearancePaletteChooser"
        const val RESULT_KEY = "appearance_palette_selected"
        const val PALETTE_ID_KEY = "palette_id"
        private fun dp(context: Context, value: Int): Int = (value * context.resources.displayMetrics.density).toInt()
    }
}
