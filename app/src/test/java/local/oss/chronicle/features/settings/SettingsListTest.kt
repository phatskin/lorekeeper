package local.oss.chronicle.features.settings

import android.content.Context
import android.widget.CompoundButton
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.constraintlayout.widget.ConstraintLayout
import io.mockk.*
import local.oss.chronicle.data.local.PrefsRepo
import local.oss.chronicle.databinding.PreferenceItemSwitchBinding
import local.oss.chronicle.views.BottomSheetChooser.FormattableString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class SettingsListTest {
    private lateinit var prefsRepo: PrefsRepo
    private lateinit var storedValues: MutableMap<String, Boolean>
    private lateinit var writes: MutableList<Pair<String, Boolean>>

    @Before
    fun setUp() {
        storedValues = mutableMapOf()
        writes = mutableListOf()
        prefsRepo = mockk(relaxed = true)

        every { prefsRepo.containsKey(any()) } answers {
            storedValues.containsKey(firstArg())
        }
        every { prefsRepo.getBoolean(any()) } answers {
            storedValues[firstArg()] ?: false
        }
        every { prefsRepo.setBoolean(any(), any()) } answers {
            val key = firstArg<String>()
            val value = secondArg<Boolean>()
            writes += key to value
            storedValues[key] = value
        }
    }

    @Test
    fun `binding a switch does not write shared preferences`() {
        storedValues[SKIP_SILENCE_KEY] = false

        val holder = holder()
        holder.bind(booleanPreference(SKIP_SILENCE_KEY, defaultValue = true))

        assertTrue(holder.binding.preferenceSwitch.isChecked.not())
        assertTrue(writes.isEmpty())
    }

    @Test
    fun `rebinding a holder to another preference does not write either preference`() {
        storedValues[SKIP_SILENCE_KEY] = false
        storedValues[AUTO_REWIND_KEY] = true
        val holder = holder()

        holder.bind(booleanPreference(SKIP_SILENCE_KEY, defaultValue = true))
        holder.bind(booleanPreference(AUTO_REWIND_KEY, defaultValue = false))

        assertTrue(holder.binding.preferenceSwitch.isChecked)
        assertTrue(writes.isEmpty())
        assertEquals(false, storedValues[SKIP_SILENCE_KEY])
        assertEquals(true, storedValues[AUTO_REWIND_KEY])
    }

    @Test
    fun `rebinding with opposite checked values does not invoke the previous listener`() {
        storedValues[SKIP_SILENCE_KEY] = false
        storedValues[AUTO_REWIND_KEY] = true
        val holder = holder()

        holder.bind(booleanPreference(SKIP_SILENCE_KEY, defaultValue = true))
        holder.bind(booleanPreference(AUTO_REWIND_KEY, defaultValue = false))

        assertTrue(holder.binding.preferenceSwitch.isChecked)
        assertTrue(writes.isEmpty())
    }

    @Test
    fun `recycling preserves independently stored values including skip silent audio off`() {
        storedValues[SKIP_SILENCE_KEY] = false
        storedValues[AUTO_REWIND_KEY] = true
        val holder = holder()

        repeat(4) {
            holder.bind(booleanPreference(SKIP_SILENCE_KEY, defaultValue = true))
            assertFalse(holder.binding.preferenceSwitch.isChecked)
            holder.bind(booleanPreference(AUTO_REWIND_KEY, defaultValue = false))
            assertTrue(holder.binding.preferenceSwitch.isChecked)
        }

        holder.bind(booleanPreference(SKIP_SILENCE_KEY, defaultValue = true))

        assertFalse(holder.binding.preferenceSwitch.isChecked)
        assertTrue(writes.isEmpty())
        assertEquals(false, storedValues[SKIP_SILENCE_KEY])
    }

    @Test
    fun `explicit switch interaction persists only its key once`() {
        storedValues[SKIP_SILENCE_KEY] = false
        val holder = holder()
        holder.bind(booleanPreference(SKIP_SILENCE_KEY, defaultValue = true))

        holder.binding.preferenceSwitch.isChecked = !holder.binding.preferenceSwitch.isChecked

        assertEquals(listOf(SKIP_SILENCE_KEY to true), writes)
    }

    @Test
    fun `explicit row interaction persists only its key once`() {
        storedValues[AUTO_REWIND_KEY] = false
        val holder = holder()
        holder.bind(booleanPreference(AUTO_REWIND_KEY, defaultValue = true))

        holder.binding.preferenceSwitchContent.performClick()

        assertTrue(holder.binding.preferenceSwitch.isChecked)
        assertEquals(listOf(AUTO_REWIND_KEY to true), writes)
    }

    @Test
    fun `unchanged requested value is not written`() {
        storedValues[SKIP_SILENCE_KEY] = true
        val holder = holder()
        holder.bind(booleanPreference(SKIP_SILENCE_KEY, defaultValue = false))

        holder.binding.preferenceSwitch.isChecked = true

        assertTrue(writes.isEmpty())
    }

    @Test
    fun `diff callback uses keyed identity and includes boolean defaults in contents`() {
        val callback = SettingsList.PreferenceItemDiffCallback()
        val old = booleanPreference("same-key", defaultValue = false, title = "old")
        val sameIdentity = booleanPreference("same-key", defaultValue = true, title = "new")
        val differentIdentity = booleanPreference("other-key", defaultValue = false, title = "old")

        assertTrue(callback.areItemsTheSame(old, sameIdentity))
        assertFalse(callback.areItemsTheSame(old, differentIdentity))
        assertFalse(callback.areContentsTheSame(old, sameIdentity))
        assertTrue(callback.areContentsTheSame(old, old))
    }

    private fun holder(): SettingsList.PreferencesListAdapter.SwitchPreferenceViewHolder {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val switch = mockk<com.google.android.material.switchmaterial.SwitchMaterial>(relaxed = true)
        var switchChecked = false
        var checkedChangeListener: CompoundButton.OnCheckedChangeListener? = null
        every { switch.isChecked } answers { switchChecked }
        every { switch.isChecked = any() } answers {
            val requestedValue = firstArg<Boolean>()
            if (switchChecked != requestedValue) {
                switchChecked = requestedValue
                checkedChangeListener?.onCheckedChanged(switch, requestedValue)
            }
        }
        every { switch.setOnCheckedChangeListener(any()) } answers {
            checkedChangeListener = firstArg()
        }
        val content = ConstraintLayout(context)
        val binding = TestPreferenceItemSwitchBinding(context, switch, content)
        return SettingsList.PreferencesListAdapter.SwitchPreferenceViewHolder(binding, prefsRepo)
    }

    private fun booleanPreference(
        key: String,
        defaultValue: Boolean,
        title: String = key,
    ) = PreferenceModel(
        type = PreferenceType.BOOLEAN,
        title = FormattableString.from(title),
        key = key,
        defaultValue = defaultValue,
    )

    private companion object {
        const val SKIP_SILENCE_KEY = PrefsRepo.KEY_SKIP_SILENCE
        const val AUTO_REWIND_KEY = PrefsRepo.KEY_AUTO_REWIND_ENABLED
    }

    private class TestPreferenceItemSwitchBinding(
        context: Context,
        switch: com.google.android.material.switchmaterial.SwitchMaterial,
        content: ConstraintLayout,
    ) :
        PreferenceItemSwitchBinding(
            null,
            content,
            0,
            TextView(context),
            switch,
            content,
            TextView(context),
        ) {
        override fun setModel(model: PreferenceModel?) {}

        override fun executeBindings() {}

        override fun onFieldChange(
            localFieldId: Int,
            objectThatChanged: Any?,
            fieldId: Int,
        ): Boolean = false

        override fun setVariable(
            variableId: Int,
            value: Any?,
        ): Boolean = false

        override fun invalidateAll() {}

        override fun hasPendingBindings(): Boolean = false
    }
}
