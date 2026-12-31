package local.oss.chronicle.features.debug

import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.res.ResourcesCompat
import local.oss.chronicle.R
import local.oss.chronicle.application.ChronicleApplication
import local.oss.chronicle.features.appearance.AppearanceManager
import local.oss.chronicle.features.appearance.lorekeeperColor

/**
 * A manually launched, debug-only comparison surface for C1.1 typography review.
 * It deliberately has no production navigation entry point and contains no app state.
 */
class TypographyEvaluationActivity : AppCompatActivity() {

    private val screenTitleSp = TypographyEvaluationSpec.screenTitleSp
    private val sectionTitleSp = TypographyEvaluationSpec.sectionTitleSp
    private val bookTitleSp = TypographyEvaluationSpec.bookTitleSp
    private val metadataSp = TypographyEvaluationSpec.metadataSp
    private val statusSp = TypographyEvaluationSpec.statusSp
    private val buttonSp = TypographyEvaluationSpec.buttonSp

    private val surfaceApp by lazy { lorekeeperColor(R.attr.lorekeeperBackground) }
    private val surfaceRaised by lazy { lorekeeperColor(R.attr.lorekeeperSurface) }
    private val primary by lazy { lorekeeperColor(R.attr.lorekeeperPrimaryText) }
    private val secondary by lazy { lorekeeperColor(R.attr.lorekeeperSecondaryText) }
    private val muted by lazy { lorekeeperColor(R.attr.lorekeeperMutedText) }
    private val pending by lazy { lorekeeperColor(R.attr.lorekeeperWarning) }
    private val actionContainer by lazy { lorekeeperColor(R.attr.lorekeeperElevatedSurface) }
    private val actionText by lazy { lorekeeperColor(R.attr.lorekeeperOnAccent) }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(
            AppearanceManager.themeRes(
                this,
                ChronicleApplication.get().appComponent.prefsRepo(),
            ),
        )
        super.onCreate(savedInstanceState)
        setTitle(R.string.typography_evaluation_title)
        setContentView(buildSurface())
    }

    private fun buildSurface(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(surfaceApp)
            isFillViewport = false
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(24), dp(16), dp(32))
        }
        scroll.addView(content, ViewGroup.LayoutParams(MATCH, WRAP))

        content.addView(text(
            getString(R.string.typography_evaluation_title),
            screenTitleSp,
            primary,
            Typeface.BOLD,
            bottom = 8,
        ))
        content.addView(text(
            getString(R.string.typography_evaluation_subtitle),
            metadataSp,
            secondary,
            Typeface.NORMAL,
            bottom = 24,
        ))

        candidates().forEachIndexed { index, candidate ->
            content.addView(buildCandidateCard(candidate))
            if (index != candidates().lastIndex) {
                content.addView(space(16))
            }
        }
        return scroll
    }

    private fun buildCandidateCard(candidate: Candidate): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = roundedBackground(surfaceRaised, 12)
        }
        val typeface = ResourcesCompat.getFont(this, candidate.fontRes)
            ?: Typeface.DEFAULT

        card.addView(text(
            candidate.name,
            18f,
            primary,
            Typeface.BOLD,
            bottom = 16,
            typeface = typeface,
        ).apply { isAccessibilityHeading = true })
        card.addView(text(
            getString(R.string.typography_role_section),
            sectionTitleSp,
            primary,
            Typeface.BOLD,
            bottom = 8,
            typeface = typeface,
        ).apply { isAccessibilityHeading = true })
        card.addView(text(
            getString(R.string.typography_book_title),
            bookTitleSp,
            primary,
            Typeface.NORMAL,
            bottom = 4,
            typeface = typeface,
        ))
        card.addView(text(
            getString(R.string.typography_author),
            metadataSp,
            secondary,
            Typeface.NORMAL,
            bottom = 12,
            typeface = typeface,
        ))
        card.addView(text(
            getString(R.string.typography_chapter),
            metadataSp,
            secondary,
            Typeface.NORMAL,
            bottom = 2,
            typeface = typeface,
        ))
        card.addView(text(
            getString(R.string.typography_remaining),
            metadataSp,
            secondary,
            Typeface.NORMAL,
            bottom = 16,
            typeface = typeface,
        ))

        card.addView(text(
            getString(R.string.typography_downloading),
            sectionTitleSp,
            primary,
            Typeface.BOLD,
            bottom = 8,
            typeface = typeface,
        ).apply { isAccessibilityHeading = true })
        card.addView(text(
            getString(R.string.typography_download_progress),
            statusSp,
            pending,
            Typeface.NORMAL,
            bottom = 16,
            typeface = typeface,
        ))

        card.addView(text(
            getString(R.string.typography_offline),
            sectionTitleSp,
            primary,
            Typeface.BOLD,
            bottom = 8,
            typeface = typeface,
        ).apply { isAccessibilityHeading = true })
        card.addView(text(
            getString(R.string.typography_offline_summary),
            metadataSp,
            secondary,
            Typeface.NORMAL,
            bottom = 12,
            typeface = typeface,
        ))

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.START
        }
        actions.addView(actionButton(R.string.typography_download, typeface))
        actions.addView(space(8, horizontal = true))
        actions.addView(actionButton(R.string.typography_play, typeface))
        card.addView(actions)
        card.addView(text(
            getString(R.string.typography_character_samples),
            metadataSp,
            muted,
            Typeface.NORMAL,
            top = 16,
            typeface = typeface,
        ))
        return card
    }

    private fun actionButton(labelRes: Int, typeface: Typeface): Button = Button(this).apply {
        text = getString(labelRes)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, buttonSp)
        setTextColor(actionText)
        this.typeface = Typeface.create(typeface, Typeface.BOLD)
        minHeight = dp(48)
        minimumHeight = dp(48)
        minWidth = dp(48)
        minimumWidth = dp(48)
        setPadding(dp(16), 0, dp(16), 0)
        background = roundedBackground(actionContainer, 8)
        stateListAnimator = null
        contentDescription = text
    }

    private fun text(
        value: String,
        sizeSp: Float,
        color: Int,
        style: Int,
        top: Int = 0,
        bottom: Int = 0,
        typeface: Typeface = Typeface.DEFAULT,
    ): TextView = TextView(this).apply {
        text = value
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color)
        this.typeface = Typeface.create(typeface, style)
        includeFontPadding = true
        setLineSpacing(0f, 1.15f)
        setPadding(0, dp(top), 0, dp(bottom))
        layoutParams = LinearLayout.LayoutParams(MATCH, WRAP)
    }

    private fun candidates(): List<Candidate> = listOf(
        Candidate("Atkinson Hyperlegible Next", R.font.atkinson_hyperlegible_next),
        Candidate("Inter", R.font.inter_variable),
        Candidate("Manrope (current C1)", R.font.manrope),
        Candidate("Roboto", R.font.roboto_variable),
    )

    private fun roundedBackground(color: Int, radiusDp: Int) =
        android.graphics.drawable.GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
        }

    private fun space(sizeDp: Int, horizontal: Boolean = false) = View(this).apply {
        layoutParams = if (horizontal) {
            LinearLayout.LayoutParams(dp(sizeDp), 1)
        } else {
            LinearLayout.LayoutParams(1, dp(sizeDp))
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private data class Candidate(val name: String, val fontRes: Int)

    private companion object {
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
