package local.oss.chronicle.features.appearance

import android.content.SharedPreferences
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.mockk.*
import local.oss.chronicle.R
import local.oss.chronicle.data.local.PrefsRepo
import local.oss.chronicle.data.local.SharedPreferencesPrefsRepo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class AppearanceTest {
    @Test
    fun `invalid ids fall back to safe defaults`() {
        assertEquals(AppearanceMode.FOLLOW_SYSTEM, AppearanceMode.fromId("removed_mode"))
        assertEquals(DarkPalette.GRAPHITE, DarkPalette.fromId("removed_palette"))
    }

    @Test
    fun `all dark palettes and paper are selectable`() {
        assertEquals(
            listOf("graphite", "midnight", "forest", "obsidian", "slate"),
            AppearancePalettes.dark.map { it.id },
        )
        assertEquals("paper", AppearancePalettes.light.id)
        assertEquals(
            listOf("graphite", "midnight", "forest", "obsidian", "slate", "paper"),
            AppearancePalettes.all.map { it.id },
        )
    }

    @Test
    fun `mode and palette changes persist and do not write duplicates`() {
        var mode = AppearanceMode.DARK.id
        var palette = DarkPalette.GRAPHITE.id
        val prefs = mockk<PrefsRepo>()
        every { prefs.appearanceMode } answers { mode }
        every { prefs.appearanceMode = any() } answers { mode = firstArg() }
        every { prefs.darkPalette } answers { palette }
        every { prefs.darkPalette = any() } answers { palette = firstArg() }

        assertTrue(AppearanceManager.setMode(prefs, AppearanceMode.LIGHT))
        assertFalse(AppearanceManager.setMode(prefs, AppearanceMode.LIGHT))
        assertTrue(AppearanceManager.setDarkPalette(prefs, DarkPalette.SLATE))
        assertFalse(AppearanceManager.setDarkPalette(prefs, DarkPalette.SLATE))
        assertEquals("light", mode)
        assertEquals("slate", palette)
    }

    @Test
    fun `visual palette selection applies the matching light or dark mode`() {
        var mode = AppearanceMode.FOLLOW_SYSTEM.id
        var palette = DarkPalette.GRAPHITE.id
        val prefs = mockk<PrefsRepo>()
        every { prefs.appearanceMode } answers { mode }
        every { prefs.appearanceMode = any() } answers { mode = firstArg() }
        every { prefs.darkPalette } answers { palette }
        every { prefs.darkPalette = any() } answers { palette = firstArg() }

        assertTrue(AppearanceManager.setVisualPalette(prefs, AppearancePalettes.PAPER_ID))
        assertEquals(AppearanceMode.LIGHT.id, mode)
        assertTrue(AppearanceManager.setVisualPalette(prefs, DarkPalette.SLATE.id))
        assertEquals(AppearanceMode.DARK.id, mode)
        assertEquals(DarkPalette.SLATE.id, palette)
    }

    @Test
    fun `legacy preference storage defaults to dark graphite without clearing other data`() {
        val preferences = mockk<SharedPreferences>()
        val editor = mockk<SharedPreferences.Editor>(relaxed = true)
        every { preferences.getString(PrefsRepo.KEY_APPEARANCE_MODE, "dark") } returns null
        every { preferences.getString(PrefsRepo.KEY_DARK_PALETTE, "graphite") } returns null
        every { preferences.edit() } returns editor
        every { editor.putString(any(), any()) } returns editor
        every { editor.apply() } just runs

        val repo = SharedPreferencesPrefsRepo(preferences)

        assertEquals("dark", repo.appearanceMode)
        assertEquals("graphite", repo.darkPalette)

        repo.appearanceMode = "follow_system"
        repo.darkPalette = "midnight"

        verify { editor.putString(PrefsRepo.KEY_APPEARANCE_MODE, "follow_system") }
        verify { editor.putString(PrefsRepo.KEY_DARK_PALETTE, "midnight") }
    }

    @Test
    fun `explicit light and dark modes resolve to the selected theme resource`() {
        var mode = AppearanceMode.LIGHT.id
        var palette = DarkPalette.OBSIDIAN.id
        val prefs = mockk<PrefsRepo>()
        every { prefs.appearanceMode } answers { mode }
        every { prefs.darkPalette } answers { palette }
        val context = ApplicationProvider.getApplicationContext<Context>()

        assertEquals(R.style.Theme_Lorekeeper_Paper, AppearanceManager.themeRes(context, prefs))
        mode = AppearanceMode.DARK.id
        assertEquals(R.style.Theme_Lorekeeper_Obsidian, AppearanceManager.themeRes(context, prefs))
    }
}
