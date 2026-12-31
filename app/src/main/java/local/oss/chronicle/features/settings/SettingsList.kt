package local.oss.chronicle.features.settings

import android.content.Context
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.CompoundButton
import android.widget.FrameLayout
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import local.oss.chronicle.application.Injector
import local.oss.chronicle.data.local.PrefsRepo
import local.oss.chronicle.databinding.PreferenceItemClickableBinding
import local.oss.chronicle.databinding.PreferenceItemInformationBinding
import local.oss.chronicle.databinding.PreferenceItemSwitchBinding
import local.oss.chronicle.databinding.PreferenceItemTitleBinding

/**
 * A view which shows
 */
class SettingsList : FrameLayout {
    constructor(context: Context) : super(context, null)
    constructor(context: Context, attrs: AttributeSet?) : super(context, attrs, 0)
    constructor (context: Context, attrs: AttributeSet?, defStyle: Int) : super(
        context,
        attrs,
        defStyle,
    )

    private val prefsRepo = Injector.get().prefsRepo()
    private val prefAdapter = PreferencesListAdapter(prefsRepo)

    private var list: RecyclerView =
        RecyclerView(context).apply {
            adapter = prefAdapter
            layoutManager = LinearLayoutManager(context)
            layoutParams = LayoutParams(MATCH_PARENT, MATCH_PARENT)
        }

    fun setPreferences(prefs: List<PreferenceModel>) {
        prefAdapter.submitList(prefs)
    }

    init {
        addView(list)
    }

    class PreferencesListAdapter(private val prefsRepo: PrefsRepo) :
        ListAdapter<PreferenceModel, RecyclerView.ViewHolder>(PreferenceItemDiffCallback()) {
        override fun onCreateViewHolder(
            parent: ViewGroup,
            viewType: Int,
        ): RecyclerView.ViewHolder {
            return when (prefIntMap.filterValues { it == viewType }.keys.map { it }[0]) {
                PreferenceType.CLICKABLE -> ClickablePreferenceViewHolder.from(parent)
                PreferenceType.INFORMATION -> InformationPreferenceViewHolder.from(parent)
                PreferenceType.BOOLEAN -> SwitchPreferenceViewHolder.from(parent, prefsRepo)
                PreferenceType.INTEGER -> ClickablePreferenceViewHolder.from(parent)
                PreferenceType.FLOAT -> ClickablePreferenceViewHolder.from(parent)
                PreferenceType.TITLE -> TitlePreferenceViewHolder.from(parent)
            }
        }

        override fun onBindViewHolder(
            holder: RecyclerView.ViewHolder,
            position: Int,
        ) {
            when (holder) {
                is ClickablePreferenceViewHolder -> holder.bind(getItem(position))
                is InformationPreferenceViewHolder -> holder.bind(getItem(position))
                is SwitchPreferenceViewHolder -> holder.bind(getItem(position))
                is TitlePreferenceViewHolder -> holder.bind(getItem(position))
                else -> throw NoWhenBranchMatchedException()
            }
        }

        override fun getItemViewType(position: Int): Int {
            return prefIntMap.getValue(getItem(position).type)
        }

        class ClickablePreferenceViewHolder(val binding: PreferenceItemClickableBinding) :
            RecyclerView.ViewHolder(binding.root) {
            fun bind(preferenceModel: PreferenceModel) {
                binding.model = preferenceModel
                binding.executePendingBindings()
            }

            companion object {
                fun from(viewGroup: ViewGroup): ClickablePreferenceViewHolder {
                    val inflater = LayoutInflater.from(viewGroup.context)
                    val binding = PreferenceItemClickableBinding.inflate(inflater, viewGroup, false)
                    return ClickablePreferenceViewHolder(binding)
                }
            }
        }

        class InformationPreferenceViewHolder(val binding: PreferenceItemInformationBinding) :
            RecyclerView.ViewHolder(binding.root) {
            fun bind(preferenceModel: PreferenceModel) {
                binding.model = preferenceModel
                binding.executePendingBindings()
            }

            companion object {
                fun from(viewGroup: ViewGroup): InformationPreferenceViewHolder {
                    val inflater = LayoutInflater.from(viewGroup.context)
                    return InformationPreferenceViewHolder(
                        PreferenceItemInformationBinding.inflate(inflater, viewGroup, false),
                    )
                }
            }
        }

        class SwitchPreferenceViewHolder(
            val binding: PreferenceItemSwitchBinding,
            private val prefsRepo: PrefsRepo,
        ) : RecyclerView.ViewHolder(binding.root) {
            private var boundPreference: PreferenceModel? = null

            fun bind(preferenceModel: PreferenceModel) {
                binding.preferenceSwitch.setOnCheckedChangeListener(null)
                boundPreference = preferenceModel
                binding.model = preferenceModel
                binding.preferenceSwitch.isChecked =
                    readValue(preferenceModel)
                binding.preferenceSwitch.setOnCheckedChangeListener { _: CompoundButton, isChecked: Boolean ->
                    boundPreference?.let { currentPreference ->
                        persistIfChanged(currentPreference, isChecked)
                    }
                }
                binding.preferenceSwitchContent.setOnClickListener {
                    val newIsChecked = !binding.preferenceSwitch.isChecked
                    binding.preferenceSwitch.isChecked = newIsChecked
                }
                binding.executePendingBindings()
            }

            private fun readValue(preferenceModel: PreferenceModel): Boolean {
                return if (prefsRepo.containsKey(preferenceModel.key)) {
                    prefsRepo.getBoolean(preferenceModel.key)
                } else {
                    preferenceModel.defaultValue as Boolean
                }
            }

            private fun persistIfChanged(
                preferenceModel: PreferenceModel,
                requestedValue: Boolean,
            ) {
                if (readValue(preferenceModel) != requestedValue) {
                    prefsRepo.setBoolean(preferenceModel.key, requestedValue)
                }
            }

            companion object {
                fun from(
                    viewGroup: ViewGroup,
                    prefsRepo: PrefsRepo,
                ): SwitchPreferenceViewHolder {
                    val inflater = LayoutInflater.from(viewGroup.context)
                    val binding = PreferenceItemSwitchBinding.inflate(inflater, viewGroup, false)
                    return SwitchPreferenceViewHolder(binding, prefsRepo)
                }
            }
        }

        class TitlePreferenceViewHolder(val binding: PreferenceItemTitleBinding) :
            RecyclerView.ViewHolder(binding.root) {
            fun bind(preferenceModel: PreferenceModel) {
                binding.model = preferenceModel
                binding.executePendingBindings()
            }

            companion object {
                fun from(viewGroup: ViewGroup): TitlePreferenceViewHolder {
                    val inflater = LayoutInflater.from(viewGroup.context)
                    val binding = PreferenceItemTitleBinding.inflate(inflater, viewGroup, false)
                    return TitlePreferenceViewHolder(binding)
                }
            }
        }
    }

    class PreferenceItemDiffCallback : DiffUtil.ItemCallback<PreferenceModel>() {
        override fun areItemsTheSame(
            oldItem: PreferenceModel,
            newItem: PreferenceModel,
        ): Boolean {
            return preferenceIdentity(oldItem) == preferenceIdentity(newItem)
        }

        override fun areContentsTheSame(
            oldItem: PreferenceModel,
            newItem: PreferenceModel,
        ): Boolean {
            return oldItem.type == newItem.type &&
                oldItem.title == newItem.title &&
                oldItem.explanation == newItem.explanation &&
                sameRelevantDefaultValue(oldItem, newItem)
        }

        private fun sameRelevantDefaultValue(
            oldItem: PreferenceModel,
            newItem: PreferenceModel,
        ): Boolean {
            if (oldItem.type != PreferenceType.BOOLEAN || newItem.type != PreferenceType.BOOLEAN) {
                return true
            }
            return (oldItem.defaultValue as? Boolean) == (newItem.defaultValue as? Boolean)
        }

        private fun preferenceIdentity(preference: PreferenceModel): Any {
            return if (preference.key.isNotEmpty()) {
                preference.type to preference.key
            } else {
                preference.type to preference.title
            }
        }
    }
}
