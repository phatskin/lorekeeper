package local.oss.chronicle.features.appearance

import android.content.Context
import android.content.res.Configuration
import local.oss.chronicle.R
import local.oss.chronicle.data.local.PrefsRepo

/** The user-facing appearance modes supported by Lorekeeper. */
enum class AppearanceMode(val id: String, val displayNameRes: Int) {
    FOLLOW_SYSTEM("follow_system", R.string.appearance_mode_follow_system),
    DARK("dark", R.string.appearance_mode_dark),
    LIGHT("light", R.string.appearance_mode_light),
    ;

    companion object {
        fun fromId(id: String?): AppearanceMode =
            entries.firstOrNull { it.id == id } ?: FOLLOW_SYSTEM
    }
}

/** The selectable dark palettes. Paper is the single light palette for this phase. */
enum class DarkPalette(val id: String) {
    GRAPHITE("graphite"),
    MIDNIGHT("midnight"),
    FOREST("forest"),
    OBSIDIAN("obsidian"),
    SLATE("slate"),
    ;

    companion object {
        fun fromId(id: String?): DarkPalette =
            entries.firstOrNull { it.id == id } ?: GRAPHITE
    }
}

data class AppearancePalette(
    val id: String,
    val displayNameRes: Int,
    val previewColorRes: Int,
    val themeRes: Int,
)

/** Central palette identity and theme selection table. Colour values live in palette resources. */
object AppearancePalettes {
    const val PAPER_ID = "paper"

    val dark: List<AppearancePalette> =
        listOf(
            AppearancePalette(
                DarkPalette.GRAPHITE.id,
                R.string.appearance_palette_graphite,
                R.color.palette_graphite_accent,
                R.style.Theme_Lorekeeper_Graphite,
            ),
            AppearancePalette(
                DarkPalette.MIDNIGHT.id,
                R.string.appearance_palette_midnight,
                R.color.palette_midnight_accent,
                R.style.Theme_Lorekeeper_Midnight,
            ),
            AppearancePalette(
                DarkPalette.FOREST.id,
                R.string.appearance_palette_forest,
                R.color.palette_forest_accent,
                R.style.Theme_Lorekeeper_Forest,
            ),
            AppearancePalette(
                DarkPalette.OBSIDIAN.id,
                R.string.appearance_palette_obsidian,
                R.color.palette_obsidian_accent,
                R.style.Theme_Lorekeeper_Obsidian,
            ),
            AppearancePalette(
                DarkPalette.SLATE.id,
                R.string.appearance_palette_slate,
                R.color.palette_slate_accent,
                R.style.Theme_Lorekeeper_Slate,
            ),
        )

    val light =
        AppearancePalette(
            PAPER_ID,
            R.string.appearance_palette_paper,
            R.color.palette_paper_accent,
            R.style.Theme_Lorekeeper_Paper,
        )

    /** Ordered visual selector contents: the five dark palettes followed by Paper. */
    val all: List<AppearancePalette>
        get() = dark + light

    fun darkPalette(id: String?): AppearancePalette =
        dark.firstOrNull { it.id == DarkPalette.fromId(id).id } ?: dark.first()
}

object AppearanceManager {
    fun mode(prefsRepo: PrefsRepo): AppearanceMode =
        AppearanceMode.fromId(prefsRepo.appearanceMode)

    fun darkPalette(prefsRepo: PrefsRepo): AppearancePalette =
        AppearancePalettes.darkPalette(prefsRepo.darkPalette)

    fun selectedPalette(context: Context, prefsRepo: PrefsRepo): AppearancePalette {
        val selectedMode = mode(prefsRepo)
        val useDark =
            when (selectedMode) {
                AppearanceMode.DARK -> true
                AppearanceMode.LIGHT -> false
                AppearanceMode.FOLLOW_SYSTEM -> isSystemDark(context)
            }
        return if (useDark) darkPalette(prefsRepo) else AppearancePalettes.light
    }

    fun themeRes(context: Context, prefsRepo: PrefsRepo): Int {
        return selectedPalette(context, prefsRepo).themeRes
    }

    fun fullScreenDialogThemeRes(context: Context, prefsRepo: PrefsRepo): Int =
        when (themeRes(context, prefsRepo)) {
            R.style.Theme_Lorekeeper_Midnight -> R.style.Theme_Lorekeeper_Midnight_FullScreenDialog
            R.style.Theme_Lorekeeper_Forest -> R.style.Theme_Lorekeeper_Forest_FullScreenDialog
            R.style.Theme_Lorekeeper_Obsidian -> R.style.Theme_Lorekeeper_Obsidian_FullScreenDialog
            R.style.Theme_Lorekeeper_Slate -> R.style.Theme_Lorekeeper_Slate_FullScreenDialog
            R.style.Theme_Lorekeeper_Paper -> R.style.Theme_Lorekeeper_Paper_FullScreenDialog
            else -> R.style.Theme_Lorekeeper_Graphite_FullScreenDialog
        }

    fun isSystemDark(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    fun setMode(prefsRepo: PrefsRepo, mode: AppearanceMode): Boolean {
        if (prefsRepo.appearanceMode == mode.id) return false
        prefsRepo.appearanceMode = mode.id
        return true
    }

    fun setDarkPalette(prefsRepo: PrefsRepo, palette: DarkPalette): Boolean {
        if (prefsRepo.darkPalette == palette.id) return false
        prefsRepo.darkPalette = palette.id
        return true
    }

    /** Applies a visual selector choice while keeping the existing mode/palette preferences authoritative. */
    fun setVisualPalette(prefsRepo: PrefsRepo, paletteId: String): Boolean {
        val selected = AppearancePalettes.all.firstOrNull { it.id == paletteId } ?: return false
        return if (selected.id == AppearancePalettes.PAPER_ID) {
            setMode(prefsRepo, AppearanceMode.LIGHT)
        } else {
            val paletteChanged = setDarkPalette(prefsRepo, DarkPalette.fromId(selected.id))
            val modeChanged = setMode(prefsRepo, AppearanceMode.DARK)
            paletteChanged || modeChanged
        }
    }
}
